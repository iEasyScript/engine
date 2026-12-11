use std::sync::Arc;

use anyhow::{anyhow, Result};
use reqwest::Client;

use super::{lock, IpcEvent, IpcState};
use crate::auth::session::create_session_at;
use crate::auth::types::Account;
use crate::auth::user::get_accounts_at;
use crate::config::SavedSession;
use crate::{http_client, navpath, plugins};

struct Refreshed {
    user_id: String,
    accounts: Vec<Account>,
    renewed_session: Option<String>,
}

impl IpcState {
    pub(super) fn run_startup_jobs(self: &Arc<Self>) {
        let this = self.clone();
        self.runtime.spawn(async move { this.refresh_saved_accounts().await });
        let this = self.clone();
        self.runtime.spawn(async move {
            this.retire_old_channels();
            this.check_release().await;
            this.sync_store(&http_client()).await;
            this.prepare_route_planner().await;
        });
    }

    pub(super) async fn refresh_saved_accounts(&self) {
        let saved = lock(&self.credentials).sessions.clone();
        let client = http_client();
        let mut refreshed = Vec::new();
        for session in &saved {
            match self.fetch_accounts(&client, session).await {
                Ok(fresh) => refreshed.push(fresh),
                Err(e) => log::warn!("Kept the cached characters for {}: {e:#}", session.display_name),
            }
        }
        if refreshed.is_empty() {
            return;
        }
        self.apply_refreshed(&refreshed);
        self.send_event(&IpcEvent::SessionsUpdated { sessions: self.build_session_infos() });
    }

    async fn fetch_accounts(&self, client: &Client, saved: &SavedSession) -> Result<Refreshed> {
        let refreshed = |accounts, renewed_session| Refreshed { user_id: saved.user_id.clone(), accounts, renewed_session };
        let stored_failure = match &saved.session_id {
            Some(id) => match get_accounts_at(client, &self.endpoints.accounts, id).await {
                Ok(accounts) => return Ok(refreshed(accounts, None)),
                Err(e) => e,
            },
            None => anyhow!("no game session is saved"),
        };
        let Some(consent) = &saved.consent_id_token else { return Err(stored_failure) };
        log::info!("The saved game session for {} failed ({stored_failure:#}); creating a new one", saved.display_name);
        let id = create_session_at(client, &self.endpoints.sessions, consent).await?;
        let accounts = get_accounts_at(client, &self.endpoints.accounts, &id).await?;
        Ok(refreshed(accounts, Some(id)))
    }

    fn apply_refreshed(&self, refreshed: &[Refreshed]) {
        self.update_credentials(|creds| {
            for fresh in refreshed {
                if let Some(saved) = creds.sessions.iter_mut().find(|s| s.user_id == fresh.user_id) {
                    saved.accounts = fresh.accounts.clone();
                    if let Some(id) = &fresh.renewed_session {
                        saved.session_id = Some(id.clone());
                    }
                }
            }
        });
        let mut live = lock(&self.sessions);
        for fresh in refreshed {
            if let Some(session) = live.iter_mut().find(|s| s.tokens.sub == fresh.user_id) {
                session.accounts = fresh.accounts.clone();
                if let Some(id) = &fresh.renewed_session {
                    session.session_id = id.clone();
                }
            }
        }
    }

    fn retire_old_channels(&self) {
        for outcome in plugins::retire_script_channels(&self.paths.config_dir) {
            match outcome {
                Ok(file) => log::info!("Removed the retired script channel file {file}"),
                Err(e) => log::warn!("Could not remove a retired script channel file: {e:#}"),
            }
        }
    }

    async fn prepare_route_planner(&self) {
        let config = self.config_snapshot();
        if !config.auto_inject_projectx {
            return navpath::adopt().await;
        }
        let progress = |line: String| log::info!("{line}");
        if let Err(e) = navpath::ensure(&http_client(), &config.plugins, &progress).await {
            log::warn!("The route planner could not be prepared: {e:#}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config;
    use crate::testing::{serve, Reply};
    use crate::ui::ipc::tests::{drain_events, session, test_state_at};

    fn saved(user: &str, session_id: &str, consent: Option<&str>) -> SavedSession {
        SavedSession {
            user_id: user.into(),
            display_name: format!("{user}-name"),
            access_token: "a".into(),
            id_token: "i".into(),
            refresh_token: "r".into(),
            expiry: 0,
            accounts: Vec::new(),
            session_id: Some(session_id.into()),
            consent_id_token: consent.map(str::to_string),
            last_account_id: None,
        }
    }

    #[tokio::test]
    async fn a_failed_session_is_renewed_with_the_consent_token() {
        let server = serve(|request| match (request.path.as_str(), request.header("authorization")) {
            ("/sessions", _) => Reply::ok(r#"{"sessionId":"new"}"#),
            ("/accounts", Some("Bearer new")) => Reply::ok(r#"[{"accountId":"c1","displayName":"Zezima","userHash":"h"}]"#),
            _ => Reply::status(401, ""),
        });
        let (state, mut rx) = test_state_at("startup-renew", &server.url(""));
        lock(&state.credentials).sessions = vec![saved("u1", "old", Some("consent")), saved("u2", "dead", None)];
        lock(&state.sessions).extend([session("u1", &[]), session("u2", &["kept"])]);
        state.refresh_saved_accounts().await;

        let creds = config::load_credentials(&state.paths.creds_file);
        let renewed = creds.sessions.iter().find(|s| s.user_id == "u1").unwrap();
        assert_eq!(renewed.session_id.as_deref(), Some("new"));
        assert_eq!(renewed.accounts[0].account_id, "c1");
        let live = lock(&state.sessions).clone();
        assert_eq!(live[0].session_id, "new");
        assert_eq!(live[1].accounts[0].account_id, "kept");
        let events = drain_events(&mut rx);
        assert_eq!(events.len(), 1);
        assert_eq!(events[0]["type"], "sessions_updated");
    }

    #[tokio::test]
    async fn nothing_is_pushed_when_every_refresh_fails() {
        let server = serve(|_| Reply::status(500, ""));
        let (state, mut rx) = test_state_at("startup-fail", &server.url(""));
        lock(&state.credentials).sessions = vec![saved("u1", "old", Some("consent"))];
        state.refresh_saved_accounts().await;
        assert!(drain_events(&mut rx).is_empty());
        assert!(!state.paths.creds_file.exists());
    }
}
