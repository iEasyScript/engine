mod clients;
mod launch;
mod schedule;
mod startup;
mod store_jobs;
mod update;

use std::collections::HashSet;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::runtime::Handle;
use tokio::sync::mpsc::UnboundedSender;

use crate::auth::types::{Account, Session};
use crate::auth::{oauth, session, user};
use crate::config::{self, Config, Credentials, Paths, SavedSession};
use crate::game::control::ClientStatus;
use crate::plugins::{self, Catalog, LauncherStatus};
use crate::scheduler::{PlanState, ScriptPlan, SessionState};
use crate::store::{InstallState, StoreAccount, StorePrices};
use crate::{apply_log_level, characters, http_client};

pub enum AppCommand {
    OpenLoginWindow,
    CloseWindow,
    SendToWebview(String),
}

#[derive(Debug, Deserialize)]
pub struct ScheduledAccount {
    pub account_id: String,
    pub display_name: String,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum IpcMessage {
    Ready,
    Login,
    Logout { user_id: String },
    Launch { account_id: String, display_name: String },
    SaveConfig { config: Box<Config> },
    ListClients,
    InjectClient { pid: u32 },
    UninjectClient { pid: u32 },
    ReinjectClient { pid: u32 },
    CharacterInfo { account_id: String, display_name: String },
    SchedulerStart {
        accounts: Vec<ScheduledAccount>,
        delay_seconds: u64,
        #[serde(default)]
        repeat: bool,
    },
    SchedulerStop,
    RunPlan { pid: u32, plan: Box<ScriptPlan> },
    StopPlan { pid: u32 },
    SessionAction { pid: u32, log_in: bool },
    ScriptSettings { pid: u32, script: String },
    LauncherStatus,
    OpenUrl { url: String },
    StoreStatus,
    StoreSignIn,
    StoreSignOut,
    StoreScripts,
    StoreInstall { internal_name: String },
    LauncherUpdateInstall,
}

impl IpcMessage {
    fn name(&self) -> &'static str {
        match self {
            IpcMessage::Ready => "ready",
            IpcMessage::Login => "login",
            IpcMessage::Logout { .. } => "logout",
            IpcMessage::Launch { .. } => "launch",
            IpcMessage::SaveConfig { .. } => "save_config",
            IpcMessage::ListClients => "list_clients",
            IpcMessage::InjectClient { .. } => "inject_client",
            IpcMessage::UninjectClient { .. } => "uninject_client",
            IpcMessage::ReinjectClient { .. } => "reinject_client",
            IpcMessage::CharacterInfo { .. } => "character_info",
            IpcMessage::SchedulerStart { .. } => "scheduler_start",
            IpcMessage::SchedulerStop => "scheduler_stop",
            IpcMessage::RunPlan { .. } => "run_plan",
            IpcMessage::StopPlan { .. } => "stop_plan",
            IpcMessage::SessionAction { .. } => "session_action",
            IpcMessage::ScriptSettings { .. } => "script_settings",
            IpcMessage::LauncherStatus => "launcher_status",
            IpcMessage::OpenUrl { .. } => "open_url",
            IpcMessage::StoreStatus => "store_status",
            IpcMessage::StoreSignIn => "store_sign_in",
            IpcMessage::StoreSignOut => "store_sign_out",
            IpcMessage::StoreScripts => "store_scripts",
            IpcMessage::StoreInstall { .. } => "store_install",
            IpcMessage::LauncherUpdateInstall => "launcher_update_install",
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct SessionInfo {
    pub user_id: String,
    pub display_name: String,
    pub accounts: Vec<Account>,
    pub session_id: String,
    pub last_account_id: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ClientRow {
    #[serde(flatten)]
    pub status: ClientStatus,
    pub plan: Option<PlanState>,
    pub session: Option<SessionState>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct StorePairing {
    pub code: String,
    pub url: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct StoreScriptRow {
    pub internal_name: String,
    pub name: String,
    pub version: String,
    pub owned: bool,
    pub expires_at: Option<String>,
    pub trial: bool,
    pub pending: bool,
    pub store_url: Option<String>,
    pub install_state: InstallState,
    pub free: bool,
    pub installable: bool,
    pub prices: Option<StorePrices>,
    pub sale_percent: Option<u32>,
}

#[derive(Debug, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum IpcEvent {
    Init {
        config: Box<Config>,
        sessions: Vec<SessionInfo>,
    },
    SessionsUpdated {
        sessions: Vec<SessionInfo>,
    },
    LoginComplete {
        session: SessionInfo,
    },
    LoginError {
        message: String,
    },
    LogoutComplete {
        user_id: String,
    },
    LaunchStatus {
        message: String,
    },
    LaunchComplete,
    LaunchError {
        message: String,
    },
    ConfigSaved,
    SaveFailed {
        message: String,
    },
    CharacterInfo {
        account_id: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        avatar: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        total: Option<u64>,
        #[serde(skip_serializing_if = "Option::is_none")]
        rank: Option<u64>,
        #[serde(skip_serializing_if = "Option::is_none")]
        xp: Option<u64>,
    },
    ScriptSettings {
        script: String,
        name: Option<String>,
        fields: Option<Value>,
        error: Option<String>,
    },
    SchedulerStatus {
        running: bool,
        message: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        index: Option<usize>,
        #[serde(skip_serializing_if = "Option::is_none")]
        total: Option<usize>,
    },
    ClientsList {
        clients: Vec<ClientRow>,
    },
    ClientControlResult {
        pid: u32,
        ok: bool,
        message: String,
    },
    LauncherStatus {
        status: LauncherStatus,
    },
    LauncherUpdateProgress {
        stage: &'static str,
        message: String,
    },
    StoreScripts {
        scripts: Vec<StoreScriptRow>,
        error: Option<String>,
    },
    StoreResult {
        internal_name: String,
        ok: bool,
        message: String,
    },
    StoreStatus {
        signed_in: bool,
        name: Option<String>,
        store: String,
        pairing: Option<StorePairing>,
        error: Option<String>,
        account: Option<StoreAccount>,
    },
}

#[derive(Default)]
struct StoreState {
    account: Mutex<Option<StoreAccount>>,
    pairing: Mutex<Option<StorePairing>>,
    pairing_busy: AtomicBool,
    installs: Mutex<HashSet<String>>,
}

#[derive(Default)]
struct SchedulerFlags {
    running: AtomicBool,
    stop: AtomicBool,
}

pub struct IpcState {
    pub config: Mutex<Config>,
    pub credentials: Mutex<Credentials>,
    pub paths: Arc<Paths>,
    pub sessions: Mutex<Vec<Session>>,
    pub cmd_tx: UnboundedSender<AppCommand>,
    runtime: Handle,
    consent_cancel: Mutex<Arc<AtomicBool>>,
    started: AtomicBool,
    launching: AtomicBool,
    catalog: Mutex<Option<Catalog>>,
    updating: AtomicBool,
    store: StoreState,
    scheduler: SchedulerFlags,
    endpoints: JagexEndpoints,
    deferred_failures: Mutex<Vec<String>>,
}

#[derive(Clone)]
struct JagexEndpoints {
    revoke: String,
    sessions: String,
    accounts: String,
}

impl Default for JagexEndpoints {
    fn default() -> Self {
        JagexEndpoints {
            revoke: oauth::REVOKE_ENDPOINT.to_string(),
            sessions: session::SESSIONS_ENDPOINT.to_string(),
            accounts: user::ACCOUNTS_ENDPOINT.to_string(),
        }
    }
}

pub(crate) fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

impl IpcState {
    pub fn new(
        config: Config,
        credentials: Credentials,
        paths: Arc<Paths>,
        cmd_tx: UnboundedSender<AppCommand>,
        initial_sessions: Vec<Session>,
        runtime: Handle,
    ) -> IpcState {
        IpcState {
            config: Mutex::new(config),
            credentials: Mutex::new(credentials),
            paths,
            sessions: Mutex::new(initial_sessions),
            cmd_tx,
            runtime,
            consent_cancel: Mutex::new(Arc::new(AtomicBool::new(false))),
            started: AtomicBool::new(false),
            launching: AtomicBool::new(false),
            catalog: Mutex::new(None),
            updating: AtomicBool::new(false),
            store: StoreState::default(),
            scheduler: SchedulerFlags::default(),
            endpoints: JagexEndpoints::default(),
            deferred_failures: Mutex::new(Vec::new()),
        }
    }

    pub fn defer_save_failure(&self, message: String) {
        lock(&self.deferred_failures).push(message);
    }

    pub fn runtime(&self) -> &Handle {
        &self.runtime
    }

    pub fn begin_consent_wait(&self) -> Arc<AtomicBool> {
        let fresh = Arc::new(AtomicBool::new(false));
        *lock(&self.consent_cancel) = fresh.clone();
        fresh
    }

    pub fn cancel_consent_wait(&self) {
        lock(&self.consent_cancel).store(true, Ordering::SeqCst);
    }

    pub fn handle_message(self: &Arc<Self>, json: &str) -> Result<()> {
        let message: IpcMessage = serde_json::from_str(json).context("the page sent a message the launcher does not know")?;
        if matches!(message, IpcMessage::ListClients) {
            log::debug!("Page message: {}", message.name());
        } else {
            log::info!("Page message: {}", message.name());
        }
        self.dispatch(message);
        Ok(())
    }

    fn dispatch(self: &Arc<Self>, message: IpcMessage) {
        match message {
            IpcMessage::Ready => self.on_ready(),
            IpcMessage::Login => self.command(AppCommand::OpenLoginWindow),
            IpcMessage::Logout { user_id } => self.logout(&user_id),
            IpcMessage::Launch { account_id, display_name } => self.start_live_launch(account_id, display_name),
            IpcMessage::SaveConfig { config } => self.save_config(*config),
            IpcMessage::ListClients => self.list_clients(),
            IpcMessage::InjectClient { pid } => self.inject_client(pid),
            IpcMessage::UninjectClient { pid } => self.control_client(pid, "UNINJECT"),
            IpcMessage::ReinjectClient { pid } => self.control_client(pid, "REINJECT"),
            IpcMessage::CharacterInfo { account_id, display_name } => self.character_info(account_id, display_name),
            IpcMessage::SchedulerStart { accounts, delay_seconds, repeat } => self.start_scheduler(accounts, delay_seconds, repeat),
            IpcMessage::SchedulerStop => self.stop_scheduler(),
            IpcMessage::RunPlan { pid, plan } => self.run_plan(pid, *plan),
            IpcMessage::StopPlan { pid } => self.stop_plan(pid),
            IpcMessage::SessionAction { pid, log_in } => self.session_action(pid, log_in),
            IpcMessage::ScriptSettings { pid, script } => self.script_settings(pid, script),
            IpcMessage::LauncherStatus => self.launcher_status(),
            IpcMessage::OpenUrl { url } => open_link(&url),
            IpcMessage::StoreStatus => self.store_status_requested(),
            IpcMessage::StoreSignIn => self.store_sign_in(),
            IpcMessage::StoreSignOut => self.store_sign_out(),
            IpcMessage::StoreScripts => self.refresh_store_list(),
            IpcMessage::StoreInstall { internal_name } => self.store_install(internal_name),
            IpcMessage::LauncherUpdateInstall => self.install_launcher_update(),
        }
    }

    fn command(&self, command: AppCommand) {
        let _ = self.cmd_tx.send(command);
    }

    pub fn send_event(&self, event: &IpcEvent) {
        match serde_json::to_string(event) {
            Ok(json) => self.command(AppCommand::SendToWebview(format!("window.__projectx_callback({json})"))),
            Err(e) => log::error!("Could not encode an event for the page: {e}"),
        }
    }

    fn status(&self, message: impl Into<String>) {
        self.send_event(&IpcEvent::LaunchStatus { message: message.into() });
    }

    fn config_snapshot(&self) -> Config {
        lock(&self.config).clone()
    }

    fn on_ready(self: &Arc<Self>) {
        self.send_event(&IpcEvent::Init { config: Box::new(self.config_snapshot()), sessions: self.build_session_infos() });
        for message in lock(&self.deferred_failures).drain(..).collect::<Vec<_>>() {
            self.send_event(&IpcEvent::SaveFailed { message });
        }
        if !self.started.swap(true, Ordering::SeqCst) {
            self.run_startup_jobs();
        }
        self.store_status_requested();
    }

    pub fn build_session_infos(&self) -> Vec<SessionInfo> {
        let sessions = lock(&self.sessions).clone();
        sessions.iter().map(|session| self.session_info(session)).collect()
    }

    fn session_info(&self, session: &Session) -> SessionInfo {
        let last_account_id = lock(&self.credentials)
            .sessions
            .iter()
            .find(|saved| saved.user_id == session.tokens.sub)
            .and_then(|saved| saved.last_account_id.clone());
        SessionInfo {
            user_id: session.tokens.sub.clone(),
            display_name: session.user.display_name.clone(),
            accounts: session.accounts.clone(),
            session_id: session.session_id.clone(),
            last_account_id,
        }
    }

    pub fn add_session(&self, session: Session) {
        let saved = SavedSession {
            user_id: session.tokens.sub.clone(),
            display_name: session.user.display_name.clone(),
            access_token: session.tokens.access_token.clone(),
            id_token: session.tokens.id_token.clone(),
            refresh_token: session.tokens.refresh_token.clone(),
            expiry: session.tokens.expiry,
            accounts: session.accounts.clone(),
            session_id: Some(session.session_id.clone()),
            consent_id_token: session.consent_id_token.clone(),
            last_account_id: None,
        };
        self.update_credentials(|creds| {
            creds.sessions.retain(|s| s.user_id != saved.user_id);
            creds.sessions.push(saved);
        });
        let mut info = self.session_info(&session);
        info.last_account_id = None;
        {
            let mut sessions = lock(&self.sessions);
            sessions.retain(|s| s.tokens.sub != session.tokens.sub);
            sessions.push(session);
        }
        self.send_event(&IpcEvent::LoginComplete { session: info });
    }

    fn update_credentials(&self, change: impl FnOnce(&mut Credentials)) {
        let saved = {
            let mut creds = lock(&self.credentials);
            change(&mut creds);
            config::save_credentials(&self.paths.creds_file, &creds)
        };
        if let Err(e) = saved {
            log::error!("Could not save creds.json: {e:#}");
            self.send_event(&IpcEvent::SaveFailed {
                message: format!("Your sign-in could not be saved, so you may need to log in again next time: {e:#}"),
            });
        }
    }

    fn remember_last_account(&self, user_id: &str, account_id: &str) {
        self.update_credentials(|creds| {
            if let Some(saved) = creds.sessions.iter_mut().find(|s| s.user_id == user_id) {
                saved.last_account_id = Some(account_id.to_string());
            }
        });
    }

    fn logout(self: &Arc<Self>, user_id: &str) {
        let token = {
            let mut sessions = lock(&self.sessions);
            let token = sessions.iter().find(|s| s.tokens.sub == user_id).map(|s| s.tokens.access_token.clone());
            sessions.retain(|s| s.tokens.sub != user_id);
            token
        };
        let saved_token = lock(&self.credentials).sessions.iter().find(|s| s.user_id == user_id).map(|s| s.access_token.clone());
        self.update_credentials(|creds| creds.sessions.retain(|s| s.user_id != user_id));
        if let Some(token) = token.or(saved_token) {
            let endpoint = self.endpoints.revoke.clone();
            self.runtime.spawn(async move {
                if let Err(e) = oauth::revoke_token_at(&http_client(), &endpoint, &token).await {
                    log::info!("Revoking the sign-in failed: {e:#}");
                }
            });
        }
        self.send_event(&IpcEvent::LogoutComplete { user_id: user_id.to_string() });
    }

    fn save_config(&self, config: Config) {
        apply_log_level(config.debug_logging);
        let saved = config::save_config(&self.paths.config_file, &config);
        *lock(&self.config) = config;
        match saved {
            Ok(()) => self.send_event(&IpcEvent::ConfigSaved),
            Err(e) => {
                log::error!("Could not save config.json: {e:#}");
                self.send_event(&IpcEvent::SaveFailed {
                    message: format!("Settings apply now but could not be saved for next time: {e:#}"),
                });
            }
        }
    }

    fn character_info(self: &Arc<Self>, account_id: String, display_name: String) {
        let this = self.clone();
        self.runtime.spawn(async move {
            let character = characters::load(&http_client(), &this.paths.data_dir, &display_name).await;
            this.send_event(&IpcEvent::CharacterInfo {
                account_id,
                avatar: character.avatar.filter(|a| a.starts_with("data:image/")),
                total: character.total,
                rank: character.rank,
                xp: character.xp,
            });
        });
    }
}

fn open_link(url: &str) {
    if let Err(e) = plugins::open_url(url) {
        log::warn!("Did not open a link from the page: {e:#}");
    }
}

pub(crate) fn set_executable(path: &Path) {
    #[cfg(unix)]
    {
        use std::fs::{set_permissions, Permissions};
        use std::os::unix::fs::PermissionsExt;
        if let Err(e) = set_permissions(path, Permissions::from_mode(0o755)) {
            log::warn!("Could not make {} executable: {}", path.display(), e);
        }
    }
    #[cfg(not(unix))]
    let _ = path;
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::auth::types::{AuthTokens, User};
    use crate::game::process::launcher_binary_name;
    use crate::testing::{closed_port, scratch_dir};
    use std::fs;
    use serde_json::json;
    use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver};

    pub(crate) fn test_paths(label: &str) -> Arc<Paths> {
        let root = scratch_dir(label);
        let data_dir = root.join("data");
        fs::create_dir_all(&data_dir).unwrap();
        Arc::new(Paths {
            config_file: root.join("config").join("config.json"),
            creds_file: data_dir.join("creds.json"),
            lock_file: root.join("lock"),
            rs3_binary: data_dir.join(launcher_binary_name()),
            rs3_hash: data_dir.join("hash"),
            config_dir: root.join("config"),
            runtime_dir: root.join("run"),
            data_dir,
        })
    }

    pub(crate) fn test_state(label: &str) -> (Arc<IpcState>, UnboundedReceiver<AppCommand>) {
        test_state_at(label, &format!("http://127.0.0.1:{}", closed_port()))
    }

    pub(crate) fn test_state_at(label: &str, base: &str) -> (Arc<IpcState>, UnboundedReceiver<AppCommand>) {
        let (tx, rx) = unbounded_channel();
        let mut state = IpcState::new(Config::default(), Credentials::default(), test_paths(label), tx, Vec::new(), Handle::current());
        state.endpoints = JagexEndpoints {
            revoke: format!("{base}/revoke"),
            sessions: format!("{base}/sessions"),
            accounts: format!("{base}/accounts"),
        };
        (Arc::new(state), rx)
    }

    pub(crate) fn drain_events(rx: &mut UnboundedReceiver<AppCommand>) -> Vec<Value> {
        let mut events = Vec::new();
        while let Ok(command) = rx.try_recv() {
            if let AppCommand::SendToWebview(script) = command {
                let json = script.trim_start_matches("window.__projectx_callback(").trim_end_matches(')');
                events.push(serde_json::from_str(json).unwrap());
            }
        }
        events
    }

    pub(crate) fn session(sub: &str, accounts: &[&str]) -> Session {
        Session {
            user: User { id: None, user_id: sub.into(), display_name: format!("{sub}-name"), suffix: String::new() },
            accounts: accounts
                .iter()
                .map(|id| Account { account_id: (*id).into(), display_name: Some(format!("char-{id}")), user_hash: "h".into() })
                .collect(),
            tokens: AuthTokens {
                access_token: "a".into(),
                id_token: "i".into(),
                refresh_token: "r".into(),
                sub: sub.into(),
                expiry: 0,
            },
            session_id: "sid".into(),
            consent_id_token: None,
        }
    }

    #[test]
    fn every_page_message_decodes_and_unknown_ones_do_not() {
        let messages = [
            json!({"type": "ready"}),
            json!({"type": "login"}),
            json!({"type": "logout", "user_id": "u"}),
            json!({"type": "launch", "account_id": "a", "display_name": ""}),
            json!({"type": "save_config", "config": {"close_after_launch": true, "extra": 1}}),
            json!({"type": "list_clients"}),
            json!({"type": "inject_client", "pid": 1}),
            json!({"type": "uninject_client", "pid": 1}),
            json!({"type": "reinject_client", "pid": 1}),
            json!({"type": "character_info", "account_id": "a", "display_name": "n"}),
            json!({"type": "scheduler_start", "accounts": [{"account_id": "a", "display_name": "n"}], "delay_seconds": 5}),
            json!({"type": "scheduler_stop"}),
            json!({"type": "run_plan", "pid": 3, "plan": {"name": "n", "steps": [{"script": "s", "min_minutes": 1, "max_minutes": 2}]}}),
            json!({"type": "stop_plan", "pid": 3}),
            json!({"type": "session_action", "pid": 3, "log_in": true}),
            json!({"type": "script_settings", "pid": 3, "script": "s"}),
            json!({"type": "launcher_status"}),
            json!({"type": "open_url", "url": "https://x"}),
            json!({"type": "store_status"}),
            json!({"type": "store_sign_in"}),
            json!({"type": "store_sign_out"}),
            json!({"type": "store_scripts"}),
            json!({"type": "store_install", "internal_name": "x"}),
            json!({"type": "launcher_update_install"}),
        ];
        for message in messages {
            let decoded: Result<IpcMessage, _> = serde_json::from_value(message.clone());
            let decoded = decoded.unwrap_or_else(|e| panic!("{message}: {e}"));
            assert_eq!(decoded.name(), message["type"]);
        }
        let start: IpcMessage = serde_json::from_value(json!({"type": "scheduler_start", "accounts": [], "delay_seconds": 0})).unwrap();
        assert!(matches!(start, IpcMessage::SchedulerStart { repeat: false, .. }));
        for retired in ["launch_custom", "close", "select_character", "nonsense"] {
            assert!(serde_json::from_value::<IpcMessage>(json!({"type": retired})).is_err(), "{retired}");
        }
        assert!(serde_json::from_value::<IpcMessage>(json!({"type": "logout"})).is_err());
    }

    #[test]
    fn events_carry_their_tags_and_leave_out_what_is_unknown() {
        let info = serde_json::to_value(IpcEvent::CharacterInfo { account_id: "a".into(), avatar: None, total: Some(3), rank: None, xp: None }).unwrap();
        assert_eq!(info, json!({"type": "character_info", "account_id": "a", "total": 3}));
        let status = serde_json::to_value(IpcEvent::SchedulerStatus { running: false, message: "m".into(), index: None, total: None }).unwrap();
        assert_eq!(status, json!({"type": "scheduler_status", "running": false, "message": "m"}));
        assert_eq!(serde_json::to_value(IpcEvent::LaunchComplete).unwrap(), json!({"type": "launch_complete"}));
        let store = serde_json::to_value(IpcEvent::StoreStatus {
            signed_in: false,
            name: None,
            store: "https://s".into(),
            pairing: None,
            error: None,
            account: None,
        })
        .unwrap();
        assert_eq!(store["pairing"], Value::Null);
        assert_eq!(store["type"], "store_status");
        let progress = serde_json::to_value(IpcEvent::LauncherUpdateProgress { stage: "failed", message: "m".into() }).unwrap();
        assert_eq!(progress, json!({"type": "launcher_update_progress", "stage": "failed", "message": "m"}));
    }

    #[test]
    fn client_rows_flatten_the_engine_status() {
        let row = ClientRow {
            status: ClientStatus { pid: 7, state: "active".into(), version: Some("1.8.0".into()), reloads: 2, detail: None },
            plan: None,
            session: None,
        };
        let json = serde_json::to_value(row).unwrap();
        assert_eq!(json, json!({"pid": 7, "state": "active", "version": "1.8.0", "reloads": 2, "detail": null, "plan": null, "session": null}));
    }

    #[tokio::test]
    async fn a_new_sign_in_replaces_the_saved_one_for_the_same_user() {
        let (state, mut rx) = test_state("ipc-add-session");
        state.add_session(session("u1", &["a"]));
        state.add_session(session("u1", &["a", "b"]));
        assert_eq!(lock(&state.sessions).len(), 1);
        assert_eq!(lock(&state.credentials).sessions.len(), 1);
        assert_eq!(config::load_credentials(&state.paths.creds_file).sessions[0].accounts.len(), 2);
        let events = drain_events(&mut rx);
        assert_eq!(events.iter().filter(|e| e["type"] == "login_complete").count(), 2);
        assert_eq!(events.last().unwrap()["session"]["last_account_id"], Value::Null);
    }

    #[tokio::test]
    async fn logging_out_forgets_the_user_even_when_revocation_fails() {
        let (state, mut rx) = test_state("ipc-logout");
        state.add_session(session("u1", &["a"]));
        state.add_session(session("u2", &["b"]));
        drain_events(&mut rx);
        state.logout("u1");
        assert_eq!(lock(&state.sessions).len(), 1);
        assert!(config::load_credentials(&state.paths.creds_file).sessions.iter().all(|s| s.user_id != "u1"));
        let events = drain_events(&mut rx);
        assert_eq!(events, vec![json!({"type": "logout_complete", "user_id": "u1"})]);
    }

    #[tokio::test]
    async fn a_failed_settings_save_is_reported_not_claimed() {
        let (state, mut rx) = test_state("ipc-save-config");
        state.save_config(Config { close_after_launch: true, ..Config::default() });
        assert_eq!(drain_events(&mut rx), vec![json!({"type": "config_saved"})]);
        assert!(lock(&state.config).close_after_launch);

        fs::remove_file(&state.paths.config_file).unwrap();
        fs::create_dir_all(state.paths.config_file.join("in-the-way")).unwrap();
        state.save_config(Config::default());
        let events = drain_events(&mut rx);
        assert_eq!(events[0]["type"], "save_failed");
    }

    #[tokio::test]
    async fn ready_answers_with_init_and_starts_the_jobs_once() {
        let (state, mut rx) = test_state("ipc-ready");
        state.started.store(true, Ordering::SeqCst);
        state.handle_message(r#"{"type":"ready"}"#).unwrap();
        let events = drain_events(&mut rx);
        assert_eq!(events[0]["type"], "init");
        assert!(events[0]["config"].is_object());
        assert!(state.handle_message(r#"{"type":"nope"}"#).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn set_executable_marks_the_file_runnable() {
        use std::os::unix::fs::PermissionsExt;
        let dir = scratch_dir("ipc-exec");
        let file = dir.join("tool");
        fs::write(&file, b"").unwrap();
        set_executable(&file);
        assert_eq!(fs::metadata(&file).unwrap().permissions().mode() & 0o777, 0o755);
        set_executable(&dir.join("missing"));
    }
}
