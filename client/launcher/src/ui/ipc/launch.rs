use std::env;
use std::fs::{self, OpenOptions};
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering;
use std::sync::Arc;

use anyhow::{Context, Result};
use reqwest::Client;
use url::Url;

use super::{lock, set_executable, AppCommand, IpcEvent, IpcState};
use crate::auth::session::create_session_at;
use crate::auth::types::Session;
use crate::config::{Config, PluginsConfig, ServerMode};
use crate::game::deb::write_executable;
use crate::game::process::{self, host_os_dir, launcher_binary_name, patcher_crate, patcher_lib_name, LaunchParams, PatchEnv};
use crate::game::renderer::{self, Renderer, RendererPref};
use crate::game::{inject, rs3};
use crate::scheduler::ScriptPlan;
use crate::{download, engine, http_client, navpath};

const CUSTOM_CONFIG_PORT: u16 = 8829;
const PREFERENCES_FILE: &str = "preferences.cfg";

type Progress<'a> = &'a (dyn Fn(String) + Sync);

pub(super) struct LaunchSlot(Arc<IpcState>);

impl Drop for LaunchSlot {
    fn drop(&mut self) {
        self.0.launching.store(false, Ordering::SeqCst);
    }
}

struct LiveSettings {
    close_after: bool,
    plan: Option<ScriptPlan>,
    inject: bool,
    base_uri: String,
    custom_command: Option<String>,
    renderer: RendererPref,
    plugins: PluginsConfig,
}

struct LiveSpawn<'a> {
    session_id: String,
    account_id: &'a str,
    display_name: &'a str,
    custom_command: Option<&'a str>,
}

fn filled(value: &Option<String>) -> Option<String> {
    value.as_deref().map(str::trim).filter(|v| !v.is_empty()).map(str::to_string)
}

fn has_steps(plan: &ScriptPlan) -> bool {
    !plan.steps.is_empty() || !plan.timed.is_empty()
}

impl IpcState {
    pub(super) fn launch_in_progress(&self) -> bool {
        self.launching.load(Ordering::SeqCst)
    }

    pub(super) fn take_launch_slot(self: &Arc<Self>) -> Option<LaunchSlot> {
        self.launching.compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst).ok().map(|_| LaunchSlot(self.clone()))
    }

    fn launch_error(&self, message: impl Into<String>) {
        self.send_event(&IpcEvent::LaunchError { message: message.into() });
    }

    pub(super) fn start_live_launch(self: &Arc<Self>, account_id: String, display_name: String) {
        let this = self.clone();
        self.runtime.spawn(async move {
            this.live_launch(&account_id, &display_name).await;
        });
    }

    pub(super) async fn live_launch(self: &Arc<Self>, account_id: &str, display_name: &str) -> Option<u32> {
        let Some(session) = self.session_owning(account_id) else {
            self.launch_error("No active session found for this account");
            return None;
        };
        self.remember_last_account(&session.tokens.sub, account_id);
        let Some(_slot) = self.take_launch_slot() else {
            self.launch_error("A launch is already in progress.");
            return None;
        };
        let settings = self.live_settings(account_id);
        match self.run_live_launch(&session, account_id, display_name, &settings).await {
            Ok(pid) => {
                self.finish_launch(pid, settings.inject, settings.plan, settings.close_after);
                Some(pid)
            }
            Err(message) => {
                self.launch_error(message);
                None
            }
        }
    }

    pub(super) fn session_owning(&self, account_id: &str) -> Option<Session> {
        lock(&self.sessions).iter().find(|s| s.accounts.iter().any(|a| a.account_id == account_id)).cloned()
    }

    fn live_settings(&self, account_id: &str) -> LiveSettings {
        let config = self.config_snapshot();
        let scheduled = self.scheduler.running.load(Ordering::SeqCst);
        let plan = config.character_plans.get(account_id).filter(|p| has_steps(p)).cloned();
        LiveSettings {
            close_after: config.close_after_launch && !scheduled,
            inject: config.auto_inject_projectx || scheduled || plan.is_some(),
            plan,
            base_uri: filled(&config.custom_config_uri).unwrap_or_else(|| rs3::DEFAULT_CONFIG_URI.to_string()),
            custom_command: filled(&config.custom_launch_command),
            renderer: config.renderer,
            plugins: config.plugins,
        }
    }

    async fn run_live_launch(&self, session: &Session, account_id: &str, display_name: &str, settings: &LiveSettings) -> Result<u32, String> {
        let client = http_client();
        self.status("Preparing game session...");
        let session_id = self.fresh_game_session(&client, session).await;
        self.status("Checking for updates...");
        self.prepare_live_client(&client).await?;
        if settings.inject {
            self.provision_engine(&client, &settings.plugins).await;
        }
        let chosen = renderer::resolve_for(settings.renderer, engine::resolved_home().as_deref(), settings.inject, &self.paths.data_dir);
        let uri = rs3::with_host_binary_type(&settings.base_uri, chosen);
        let fallback = (chosen == Renderer::Vulkan && settings.renderer == RendererPref::Auto)
            .then(|| rs3::with_host_binary_type(&settings.base_uri, Renderer::OpenGl));
        self.status("Launching game...");
        let spawn = LiveSpawn { session_id, account_id, display_name, custom_command: settings.custom_command.as_deref() };
        self.spawn_live(&spawn, uri, fallback).await.map_err(|e| format!("Failed to launch: {e:#}"))
    }

    async fn fresh_game_session(&self, client: &Client, session: &Session) -> String {
        let Some(consent) = &session.consent_id_token else { return session.session_id.clone() };
        match create_session_at(client, &self.endpoints.sessions, consent).await {
            Ok(id) => id,
            Err(e) => {
                log::warn!("Could not renew the game session, so the saved one is used: {e:#}");
                session.session_id.clone()
            }
        }
    }

    async fn prepare_live_client(&self, client: &Client) -> Result<(), String> {
        match self.update_live_client(client).await {
            Ok(()) => Ok(()),
            Err(e) if self.paths.rs3_binary.exists() => {
                log::warn!("Could not update the game client: {e:#}");
                self.status("Launching existing client...");
                Ok(())
            }
            Err(e) => Err(format!("Failed to prepare the game client: {e:#}")),
        }
    }

    #[cfg(target_os = "linux")]
    async fn update_live_client(&self, client: &Client) -> Result<()> {
        use crate::game::{deb, nativedeps};
        use anyhow::bail;
        use tokio::task::spawn_blocking;
        self.status("Checking runtime libraries...");
        if let Err(e) = nativedeps::ensure(client, &self.paths.data_dir).await {
            log::warn!("Could not provide the client's runtime libraries: {e:#}");
        }
        let info = rs3::fetch_package_info(client).await?;
        if rs3::is_up_to_date(&self.paths.rs3_hash, &info.sha256) {
            self.status("Client is up-to-date");
            return Ok(());
        }
        self.status("Downloading client...");
        let bytes = rs3::download_deb(client, &info.filename).await?;
        if !rs3::verify_hash(&bytes, &info.sha256) {
            bail!("Hash verification failed");
        }
        self.status("Extracting client...");
        let target = self.paths.rs3_binary.clone();
        spawn_blocking(move || deb::extract_rs3_binary(bytes, &target)).await.context("the extraction stopped unexpectedly")??;
        if let Err(e) = rs3::save_hash(&self.paths.rs3_hash, &info.sha256) {
            log::warn!("Could not save the client's hash: {e:#}");
        }
        self.status("Client updated successfully");
        Ok(())
    }

    #[cfg(not(target_os = "linux"))]
    async fn update_live_client(&self, client: &Client) -> Result<()> {
        let status = |line: String| self.status(line);
        install_host_launcher(client, &self.paths.rs3_binary, &self.paths.data_dir, &status).await
    }

    async fn provision_engine(&self, client: &Client, plugins: &PluginsConfig) {
        self.status("Checking the engine...");
        let progress = |line: String| self.status(line);
        if let Err(e) = engine::ensure(client, plugins, &progress).await {
            self.status(format!("Continuing without the engine: {e:#}"));
        }
        if let Err(e) = navpath::ensure(client, plugins, &progress).await {
            log::error!("The route planner could not be prepared: {e:#}");
            self.status(format!("Continuing without the route planner, so walking will not work: {e:#}"));
        }
    }

    async fn spawn_live(&self, spawn: &LiveSpawn<'_>, uri: String, fallback: Option<String>) -> Result<u32> {
        #[cfg(windows)]
        if spawn.custom_command.is_none() {
            return self.spawn_with_retries(spawn, uri, fallback).await;
        }
        let _ = fallback;
        self.spawn_once(spawn, &uri)
    }

    fn spawn_once(&self, spawn: &LiveSpawn<'_>, uri: &str) -> Result<u32> {
        let params = LaunchParams { session_id: &spawn.session_id, account_id: spawn.account_id, display_name: spawn.display_name };
        let data_dir = &self.paths.data_dir;
        process::launch_rs3(
            &self.paths.rs3_binary,
            uri,
            Some(&params),
            data_dir,
            data_dir,
            spawn.custom_command,
            PatchEnv::default(),
            None,
            &ServerMode::Live,
        )
    }

    #[cfg(windows)]
    async fn spawn_with_retries(&self, spawn: &LiveSpawn<'_>, mut uri: String, mut fallback: Option<String>) -> Result<u32> {
        use crate::game::inject::windows::{watch_launcher_start, LauncherStart};
        use std::time::Duration;
        use tokio::task::spawn_blocking;
        const ATTEMPTS: usize = 3;
        const START_TIMEOUT: Duration = Duration::from_secs(180);
        let mut attempt = 1;
        loop {
            let pid = self.spawn_once(spawn, &uri)?;
            if attempt == ATTEMPTS {
                return Ok(pid);
            }
            let start = spawn_blocking(move || watch_launcher_start(pid, START_TIMEOUT)).await;
            let Ok(LauncherStart::Crashed(code)) = start else { return Ok(pid) };
            log::warn!("The RuneScape launcher (pid {pid}) exited with 0x{code:08X} before starting the client");
            match fallback.take() {
                Some(opengl) => {
                    renderer::note_vulkan_launch_crash(&self.paths.data_dir);
                    uri = opengl;
                    self.status("The RuneScape launcher crashed starting the Vulkan client; trying OpenGL...");
                }
                None => self.status("The RuneScape launcher crashed while updating the client; trying again..."),
            }
            attempt += 1;
        }
    }

    fn finish_launch(&self, pid: u32, inject: bool, plan: Option<ScriptPlan>, close_after: bool) {
        navpath::note_client_launch();
        self.send_event(&IpcEvent::LaunchComplete);
        if inject {
            inject::maybe_inject_projectx(pid, plan);
        }
        if close_after {
            self.command(AppCommand::CloseWindow);
        }
    }

    pub(crate) async fn launch_custom(self: &Arc<Self>) -> Option<u32> {
        let Some(_slot) = self.take_launch_slot() else {
            self.launch_error("A launch is already in progress.");
            return None;
        };
        let config = self.config_snapshot();
        match self.run_custom_launch(&config).await {
            Ok(pid) => {
                self.finish_launch(pid, config.auto_inject_projectx, None, config.close_after_launch);
                Some(pid)
            }
            Err(message) => {
                self.launch_error(message);
                None
            }
        }
    }

    async fn run_custom_launch(&self, config: &Config) -> Result<u32, String> {
        let client = http_client();
        let status = |line: String| self.status(line);
        let inject = config.auto_inject_projectx;
        let chosen = renderer::resolve_for(config.renderer, engine::resolved_home().as_deref(), inject, &self.paths.data_dir);
        let config_uri = rs3::with_host_binary_type(&custom_config_uri(config), chosen);
        let custom_dir = self.paths.data_dir_for_mode(&ServerMode::Custom);
        fs::create_dir_all(&custom_dir).map_err(|e| format!("Failed to create {}: {e}", custom_dir.display()))?;
        self.check_custom_runtime(&client).await;
        let binary = custom_dir.join(launcher_binary_name());
        install_host_launcher(&client, &binary, &self.paths.data_dir, &status).await.map_err(|e| format!("{e:#}"))?;
        self.refresh_patcher(&client, &config_uri, &custom_dir).await;
        seed_preferences(&custom_dir);
        self.status("Fetching config from server...");
        let params = rs3::fetch_jav_config_params(&client, &config_uri).await.map_err(|e| format!("Failed to fetch jav_config.ws: {e:#}"))?;
        let rsa_modulus = filled(&config.custom_rsa_modulus).or_else(|| rs3::extract_modulus(&params, rs3::LOGIN_RSA_PARAM));
        let js5_modulus = rs3::extract_modulus(&params, rs3::JS5_RSA_PARAM);
        let http_port = Url::parse(&config_uri).ok().and_then(|u| u.port());
        check_custom_requirements(&binary, rsa_modulus.as_deref())?;
        if inject {
            self.provision_engine(&client, &config.plugins).await;
        }
        self.status(format!("Launching {} (Custom server)...", launcher_binary_name()));
        let patch = PatchEnv { rsa_modulus: rsa_modulus.as_deref(), js5_modulus: js5_modulus.as_deref(), http_port };
        process::launch_rs3(
            &binary,
            &config_uri,
            None,
            &custom_dir,
            &self.paths.data_dir,
            filled(&config.custom_launch_command).as_deref(),
            patch,
            Some(&custom_dir),
            &ServerMode::Custom,
        )
        .map_err(|e| format!("Failed to launch: {e:#}"))
    }

    #[cfg(target_os = "linux")]
    async fn check_custom_runtime(&self, client: &Client) {
        self.status("Checking runtime libraries...");
        use crate::game::nativedeps;
        if let Err(e) = nativedeps::ensure(client, &self.paths.data_dir).await {
            log::warn!("Could not provide the client's runtime libraries: {e:#}");
        }
    }

    #[cfg(not(target_os = "linux"))]
    async fn check_custom_runtime(&self, _client: &Client) {}

    async fn refresh_patcher(&self, client: &Client, config_uri: &str, target_dir: &Path) {
        let name = patcher_lib_name();
        let target = target_dir.join(name);
        let url = format!("{}{name}", config_server_base(config_uri));
        let fetched = match download::to_memory(client, &url, name).await {
            Ok(bytes) => bytes,
            Err(e) => {
                log::info!("Could not fetch the patcher from the config server: {e:#}");
                match local_patcher().map(fs::read) {
                    Some(Ok(bytes)) => bytes,
                    Some(Err(e)) => return log::warn!("Could not read the local patcher: {e}"),
                    None => return log::info!("No local {name} to fall back on"),
                }
            }
        };
        match write_if_changed(&target, &fetched) {
            Ok(true) => self.status(format!("Fetched patcher from {url} ({} bytes)", fetched.len())),
            Ok(false) => {}
            Err(e) => log::warn!("Could not write {}: {e:#}", target.display()),
        }
        set_executable(&target);
    }
}

fn custom_config_uri(config: &Config) -> String {
    filled(&config.custom_config_uri).unwrap_or_else(|| {
        let host = filled(&config.custom_server_host).unwrap_or_else(|| "localhost".to_string());
        format!("http://{host}:{CUSTOM_CONFIG_PORT}/jav_config.ws")
    })
}

pub(super) fn config_server_base(config_uri: &str) -> String {
    let without_query = config_uri.split(['?', '#']).next().unwrap_or(config_uri);
    match without_query.rfind('/') {
        Some(end) => without_query[..=end].to_string(),
        None => format!("{without_query}/"),
    }
}

fn exe_dir() -> Option<PathBuf> {
    env::current_exe().ok()?.parent().map(Path::to_path_buf)
}

fn local_patcher() -> Option<PathBuf> {
    let name = patcher_lib_name();
    let mut candidates = vec![PathBuf::from("data").join("client").join(host_os_dir()).join(name)];
    if let Some(dir) = exe_dir() {
        candidates.push(dir.join(name));
        candidates.push(dir.join("..").join("..").join("..").join(patcher_crate()).join("target").join("release").join(name));
    }
    candidates.into_iter().find(|c| c.is_file())
}

pub(super) fn write_if_changed(target: &Path, bytes: &[u8]) -> Result<bool> {
    if fs::read(target).is_ok_and(|current| current == bytes) {
        return Ok(false);
    }
    write_executable(target, bytes)?;
    Ok(true)
}

pub(super) fn seed_preferences(dir: &Path) {
    let path = dir.join(PREFERENCES_FILE);
    let folder = dir.display();
    let contents = format!("cache_folder={folder}\nLanguage=0\nuser_folder={folder}\n");
    match OpenOptions::new().write(true).create_new(true).open(&path) {
        Ok(mut file) => {
            if let Err(e) = file.write_all(contents.as_bytes()) {
                log::warn!("Could not write {}: {e}", path.display());
            }
        }
        Err(e) if e.kind() == ErrorKind::AlreadyExists => {}
        Err(e) => log::warn!("Could not create {}: {e}", path.display()),
    }
}

#[cfg(all(unix, not(target_os = "macos")))]
fn check_custom_requirements(binary: &Path, rsa_modulus: Option<&str>) -> Result<(), String> {
    if process::find_patcher_library(binary).is_none() {
        return Err(format!(
            "The custom server needs {}, and it was not found. Run client/launcher/patcher/build.sh, then launch again.",
            patcher_lib_name()
        ));
    }
    if rsa_modulus.is_none() {
        return Err("No login RSA key: set custom_rsa_modulus in config.json, or have the server's jav_config.ws include param 99.".to_string());
    }
    Ok(())
}

#[cfg(not(all(unix, not(target_os = "macos"))))]
fn check_custom_requirements(_binary: &Path, _rsa_modulus: Option<&str>) -> Result<(), String> {
    Ok(())
}

fn launcher_seeds(live_data_dir: &Path) -> Vec<PathBuf> {
    let name = launcher_binary_name();
    let client_dir = |base: &Path| base.join("data").join("client").join(host_os_dir()).join(name);
    let mut seeds = vec![live_data_dir.join(name)];
    let exe = exe_dir();
    if let Some(dir) = &exe {
        seeds.push(dir.join(name));
        seeds.push(client_dir(dir));
    }
    seeds.push(client_dir(Path::new("")));
    if let Some(tree) = exe.as_deref().and_then(|dir| dir.ancestors().nth(4)) {
        seeds.push(client_dir(tree));
    }
    seeds
}

async fn install_host_launcher(client: &Client, target: &Path, live_data_dir: &Path, status: Progress<'_>) -> Result<()> {
    if target.is_file() {
        return Ok(());
    }
    let name = launcher_binary_name();
    match launcher_seeds(live_data_dir).into_iter().find(|seed| seed.is_file() && seed != target) {
        Some(seed) => {
            status("Installing launcher binary...".to_string());
            let bytes = fs::read(&seed).with_context(|| format!("Could not read {}", seed.display()))?;
            write_executable(target, &bytes)?;
        }
        None => {
            status("Downloading Jagex launcher...".to_string());
            rs3::acquire_host_launcher(client, target).await.with_context(|| format!("Could not obtain {name}"))?;
        }
    }
    set_executable(target);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::scheduler::PlanStep;
    use crate::testing::scratch_dir;
    use crate::ui::ipc::tests::{drain_events, session, test_state};
    use serde_json::json;
    use std::sync::Mutex;

    #[test]
    fn the_config_server_base_keeps_the_path_and_drops_the_query() {
        assert_eq!(config_server_base("http://h:8829/jav_config.ws"), "http://h:8829/");
        assert_eq!(config_server_base("http://h/k=5/l=0/jav_config.ws?x=1"), "http://h/k=5/l=0/");
        assert_eq!(config_server_base("jav_config.ws"), "jav_config.ws/");
    }

    #[test]
    fn the_custom_config_uri_falls_back_to_the_host() {
        let mut config = Config::default();
        assert_eq!(custom_config_uri(&config), "http://localhost:8829/jav_config.ws");
        config.custom_server_host = Some("10.0.0.2".into());
        assert_eq!(custom_config_uri(&config), "http://10.0.0.2:8829/jav_config.ws");
        config.custom_config_uri = Some(" http://x/jav_config.ws ".into());
        assert_eq!(custom_config_uri(&config), "http://x/jav_config.ws");
    }

    #[test]
    fn the_patcher_is_rewritten_only_when_its_bytes_change() {
        let dir = scratch_dir("launch-patcher");
        let target = dir.join("patcher.bin");
        assert!(write_if_changed(&target, b"one").unwrap());
        assert!(!write_if_changed(&target, b"one").unwrap());
        assert!(write_if_changed(&target, b"two").unwrap());
        assert_eq!(fs::read(&target).unwrap(), b"two");
    }

    #[test]
    fn preferences_are_seeded_once_and_never_overwritten() {
        let dir = scratch_dir("launch-prefs");
        seed_preferences(&dir);
        let written = fs::read_to_string(dir.join(PREFERENCES_FILE)).unwrap();
        assert_eq!(written, format!("cache_folder={0}\nLanguage=0\nuser_folder={0}\n", dir.display()));
        fs::write(dir.join(PREFERENCES_FILE), "mine").unwrap();
        seed_preferences(&dir);
        assert_eq!(fs::read_to_string(dir.join(PREFERENCES_FILE)).unwrap(), "mine");
    }

    #[test]
    fn a_plan_counts_only_with_something_to_run() {
        let mut plan: ScriptPlan = serde_json::from_value(json!({"name": "p"})).unwrap();
        assert!(!has_steps(&plan));
        plan.steps.push(PlanStep {
            script: "s".into(),
            min_minutes: 1,
            max_minutes: 2,
            settings: Default::default(),
            preset: None,
            daily_limit_minutes: None,
        });
        assert!(has_steps(&plan));
    }

    #[tokio::test]
    async fn an_unknown_account_is_refused() {
        let (state, mut rx) = test_state("launch-unknown");
        assert_eq!(state.live_launch("nobody", "").await, None);
        assert_eq!(drain_events(&mut rx), vec![json!({"type": "launch_error", "message": "No active session found for this account"})]);
        assert!(!state.launch_in_progress());
    }

    #[tokio::test]
    async fn a_second_launch_is_refused_and_the_slot_frees_afterwards() {
        let (state, mut rx) = test_state("launch-slot");
        lock(&state.sessions).push(session("u1", &["a1"]));
        let held = state.take_launch_slot().unwrap();
        assert_eq!(state.live_launch("a1", "n").await, None);
        assert!(state.launch_custom().await.is_none());
        let events = drain_events(&mut rx);
        assert!(events.iter().all(|e| e["message"] == "A launch is already in progress."));
        assert_eq!(events.len(), 2);
        drop(held);
        assert!(!state.launch_in_progress());
        assert!(state.take_launch_slot().is_some());
        assert!(!state.launch_in_progress());
    }

    #[test]
    fn launcher_seeds_start_with_the_live_data_dir() {
        let dir = scratch_dir("launch-seeds");
        let seeds = launcher_seeds(&dir);
        assert_eq!(seeds[0], dir.join(launcher_binary_name()));
        assert!(seeds.len() >= 2);
    }

    #[tokio::test]
    async fn a_seeded_launcher_is_copied_without_downloading() {
        let live = scratch_dir("launch-seed-live");
        let custom = live.join("custom");
        fs::create_dir_all(&custom).unwrap();
        fs::write(live.join(launcher_binary_name()), b"launcher").unwrap();
        let target = custom.join(launcher_binary_name());
        let lines = Mutex::new(Vec::new());
        let status = |line: String| lines.lock().unwrap().push(line);
        install_host_launcher(&http_client(), &target, &live, &status).await.unwrap();
        assert_eq!(fs::read(&target).unwrap(), b"launcher");
        assert_eq!(*lines.lock().unwrap(), vec!["Installing launcher binary...".to_string()]);
    }
}
