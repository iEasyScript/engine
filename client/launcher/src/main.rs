#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod auth;
mod characters;
mod config;
mod download;
mod engine;
mod game;
#[cfg(windows)]
mod helpers;
mod java;
#[cfg(any(test, all(windows, not(debug_assertions))))]
mod logfiles;
mod migrate;
mod navpath;
mod plugins;
mod scheduler;
mod self_update;
mod sessions;
mod store;
#[cfg(test)]
mod testing;
mod ui;

use std::env;
use std::ffi::OsStr;
use std::fs::{File, OpenOptions};
use std::process::ExitCode;
use std::sync::{Arc, OnceLock};
use std::thread;
use std::time::Duration;

use anyhow::{Context, Result};
use fs2::FileExt;
use log::LevelFilter;
use reqwest::Client;
use tao::dpi::LogicalSize;
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoop, EventLoopBuilder, EventLoopProxy, EventLoopWindowTarget};
use tao::window::{Window, WindowBuilder, WindowId};
use tokio::runtime::Runtime;
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver};
use wry::WebView;

use auth::oauth;
use config::{Config, Credentials, Paths};
use ui::ipc::{AppCommand, IpcEvent, IpcState};
use ui::webview::{create_auth_webview, create_main_webview, fit_to_window, UserEvent};

pub const VERSION: &str = env!("PROJECTX_LAUNCHER_VERSION");
pub const HTTP_DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(300);

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
const HEADLESS_FLAG: &str = "--headless";
const MAIN_TITLE: &str = "Project X Launcher";
const LOGIN_TITLE: &str = "Login - Jagex Account";
const LOG_FILTER_VARIABLE: &str = "RUST_LOG";
const QUIET_CRATES: [&str; 6] = ["hyper", "hyper_util", "reqwest", "rustls", "tao", "wry"];

pub fn http_client() -> Client {
    static CLIENT: OnceLock<Client> = OnceLock::new();
    CLIENT.get_or_init(build_http_client).clone()
}

fn build_http_client() -> Client {
    Client::builder()
        .user_agent(format!("project-x-launcher/{VERSION}"))
        .connect_timeout(CONNECT_TIMEOUT)
        .timeout(REQUEST_TIMEOUT)
        .build()
        .unwrap_or_else(|e| {
            log::error!("Could not build the HTTP client, using defaults: {e}");
            Client::new()
        })
}

fn level_for(debug_logging: bool) -> LevelFilter {
    if debug_logging {
        LevelFilter::Debug
    } else {
        LevelFilter::Info
    }
}

fn log_filter_overridden() -> bool {
    env::var_os(LOG_FILTER_VARIABLE).is_some()
}

fn ceiling(filter_overridden: bool, debug_logging: bool) -> Option<LevelFilter> {
    (!filter_overridden).then(|| level_for(debug_logging))
}

pub fn apply_log_level(debug_logging: bool) {
    if let Some(level) = ceiling(log_filter_overridden(), debug_logging) {
        log::set_max_level(level);
    }
}

fn init_logging() {
    let mut builder = env_logger::Builder::new();
    match env::var(LOG_FILTER_VARIABLE) {
        Ok(filter) => {
            builder.parse_filters(&filter);
        }
        Err(_) => {
            builder.filter_level(LevelFilter::Debug);
            for name in QUIET_CRATES {
                builder.filter_module(name, LevelFilter::Info);
            }
        }
    }
    #[cfg(all(windows, not(debug_assertions)))]
    if let Some(file) = open_log_file() {
        builder.target(env_logger::Target::Pipe(Box::new(file)));
    }
    if builder.try_init().is_ok() && !log_filter_overridden() {
        log::set_max_level(LevelFilter::Info);
    }
}

#[cfg(all(windows, not(debug_assertions)))]
fn open_log_file() -> Option<File> {
    let logs = config::project_dirs()?.data_dir().join("logs");
    File::create(logfiles::rotate(&logs).ok()?).ok()
}

fn set_default_env(name: &str, value: impl AsRef<OsStr>) {
    if env::var_os(name).is_none() {
        env::set_var(name, value);
    }
}

fn prepare_environment(paths: &Paths) {
    #[cfg(windows)]
    {
        helpers::unpack();
        set_default_env("WEBVIEW2_USER_DATA_FOLDER", paths.data_dir.join("webview2"));
    }
    #[cfg(not(windows))]
    let _ = paths;
    set_default_env("WEBKIT_DISABLE_DMABUF_RENDERER", "1");
}

fn take_instance_lock(paths: &Paths, replaced: bool) -> Option<File> {
    let file = match OpenOptions::new().create(true).truncate(false).write(true).open(&paths.lock_file) {
        Ok(file) => file,
        Err(e) => {
            log::error!("Could not open {}: {e}", paths.lock_file.display());
            return None;
        }
    };
    let try_lock = || FileExt::try_lock_exclusive(&file).is_ok();
    let locked = if replaced { self_update::retry_lock(self_update::REPLACED_LOCK_WAIT, try_lock) } else { try_lock() };
    locked.then_some(file)
}

#[cfg(windows)]
fn show_already_running() {
    use std::ptr::null_mut;
    use windows_sys::Win32::UI::WindowsAndMessaging::{MessageBoxW, MB_ICONINFORMATION, MB_OK};
    let wide = |text: &str| text.encode_utf16().chain([0]).collect::<Vec<u16>>();
    let title = wide(MAIN_TITLE);
    let text = wide("Project X Launcher is already running. Look for it on the taskbar.");
    unsafe {
        MessageBoxW(null_mut(), text.as_ptr(), title.as_ptr(), MB_OK | MB_ICONINFORMATION);
    }
}

#[cfg(not(windows))]
fn show_already_running() {}

struct Startup {
    paths: Arc<Paths>,
    config: Config,
    credentials: Credentials,
    _lock: File,
}

fn start_up(args: &[String]) -> Result<Option<Startup>> {
    migrate::migrate_data_folder();
    let paths = Paths::new()?;
    paths.ensure_dirs()?;
    prepare_environment(&paths);
    let replaced = args.iter().any(|a| a == self_update::REPLACED_FLAG);
    let Some(lock) = take_instance_lock(&paths, replaced) else {
        log::warn!("another instance is already running");
        show_already_running();
        return Ok(None);
    };
    self_update::sweep_previous();
    let config = config::load_config(&paths.config_file);
    apply_log_level(config.debug_logging);
    let credentials = config::load_credentials(&paths.creds_file);
    Ok(Some(Startup { paths: Arc::new(paths), config, credentials, _lock: lock }))
}

fn refreshed_sessions(runtime: &Runtime, paths: &Paths, credentials: &mut Credentials) -> Option<String> {
    runtime.block_on(sessions::refresh_expiring(&http_client(), oauth::TOKEN_ENDPOINT, credentials, oauth::unix_millis()));
    config::save_credentials(&paths.creds_file, credentials).err().map(|e| {
        log::error!("Could not save creds.json: {e:#}");
        format!("Your sign-ins could not be saved, so you may need to log in again next time: {e:#}")
    })
}

fn build_state(runtime: &Runtime, startup: Startup) -> (Arc<IpcState>, UnboundedReceiver<AppCommand>, File) {
    let Startup { paths, config, mut credentials, _lock: lock } = startup;
    let save_failure = refreshed_sessions(runtime, &paths, &mut credentials);
    let restored = sessions::restore(&credentials);
    let (tx, rx) = unbounded_channel();
    let state = IpcState::new(config, credentials, paths, tx, restored, runtime.handle().clone());
    if let Some(message) = save_failure {
        state.defer_save_failure(message);
    }
    (Arc::new(state), rx, lock)
}

fn headless_event(script: &str) -> &str {
    if script.contains("\"session_id\"") {
        "(a sign-in event, not logged)"
    } else {
        script
    }
}

fn run_headless(startup: Startup) -> Result<()> {
    let runtime = Runtime::new().context("Could not start the async runtime")?;
    let (state, mut rx, _lock) = build_state(&runtime, startup);
    runtime.block_on(async {
        let launch = state.clone();
        tokio::spawn(async move { launch.launch_custom().await });
        drop(state);
        while let Some(command) = rx.recv().await {
            match command {
                AppCommand::SendToWebview(script) => log::info!("[page] {}", headless_event(&script)),
                AppCommand::CloseWindow => break,
                AppCommand::OpenLoginWindow => log::info!("Sign-in is not available in headless mode"),
            }
        }
    });
    navpath::on_launcher_exit();
    Ok(())
}

fn relay_commands(mut rx: UnboundedReceiver<AppCommand>, proxy: EventLoopProxy<UserEvent>) {
    let relay = move || {
        while let Some(command) = rx.blocking_recv() {
            let event = match command {
                AppCommand::OpenLoginWindow => UserEvent::OpenLogin,
                AppCommand::CloseWindow => UserEvent::CloseApp,
                AppCommand::SendToWebview(script) => UserEvent::EvalScript(script),
            };
            if proxy.send_event(event).is_err() {
                break;
            }
        }
    };
    if let Err(e) = thread::Builder::new().name("ipc-relay".into()).spawn(relay) {
        log::error!("Could not start the page relay: {e}");
    }
}

#[cfg(windows)]
fn with_icons(builder: WindowBuilder) -> WindowBuilder {
    use tao::dpi::PhysicalSize;
    use tao::platform::windows::{IconExtWindows, WindowBuilderExtWindows};
    use tao::window::Icon;
    let small = Icon::from_resource(1, None);
    let large = Icon::from_resource(1, Some(PhysicalSize::new(256, 256)));
    match (small, large) {
        (Ok(small), Ok(large)) => builder.with_window_icon(Some(small)).with_taskbar_icon(Some(large)),
        (small, large) => {
            if let Some(e) = small.err().or(large.err()) {
                log::warn!("Could not load the launcher icon: {e}");
            }
            builder
        }
    }
}

#[cfg(not(windows))]
fn with_icons(builder: WindowBuilder) -> WindowBuilder {
    use tao::window::Icon;
    const ICON_SIDE: u32 = 64;
    match Icon::from_rgba(include_bytes!("../assets/projectx-64.rgba").to_vec(), ICON_SIDE, ICON_SIDE) {
        Ok(icon) => builder.with_window_icon(Some(icon)),
        Err(e) => {
            log::warn!("Could not load the launcher icon: {e}");
            builder
        }
    }
}

struct AuthWindow {
    window: Window,
    webview: WebView,
}

impl AuthWindow {
    fn open(target: &EventLoopWindowTarget<UserEvent>, state: &Arc<IpcState>, proxy: &EventLoopProxy<UserEvent>) -> Result<AuthWindow> {
        let pkce = oauth::generate_pkce();
        let login_url = oauth::build_login_url(&pkce);
        let window = with_icons(WindowBuilder::new().with_title(LOGIN_TITLE).with_inner_size(LogicalSize::new(480.0, 720.0)))
            .build(target)
            .context("Could not open the sign-in window")?;
        let webview = create_auth_webview(&window, &login_url, state.clone(), proxy.clone(), pkce)?;
        Ok(AuthWindow { window, webview })
    }
}

struct App {
    state: Arc<IpcState>,
    proxy: EventLoopProxy<UserEvent>,
    window: Window,
    webview: WebView,
    auth: Option<AuthWindow>,
}

impl App {
    fn open_login(&mut self, target: &EventLoopWindowTarget<UserEvent>) {
        if let Some(auth) = &self.auth {
            auth.window.set_focus();
            return;
        }
        match AuthWindow::open(target, &self.state, &self.proxy) {
            Ok(auth) => self.auth = Some(auth),
            Err(e) => {
                log::error!("{e:#}");
                self.state.send_event(&IpcEvent::LoginError { message: format!("{e:#}") });
            }
        }
    }

    fn close_login(&mut self) {
        self.auth = None;
        self.state.cancel_consent_wait();
    }

    fn navigate_login(&self, url: &str) {
        let Some(auth) = &self.auth else { return };
        if let Err(e) = auth.webview.load_url(url) {
            log::warn!("Could not open the next sign-in page: {e}");
        }
    }

    fn on_user_event(&mut self, event: UserEvent, target: &EventLoopWindowTarget<UserEvent>, flow: &mut ControlFlow) {
        match event {
            UserEvent::EvalScript(script) => {
                let _ = self.webview.evaluate_script(&script);
            }
            UserEvent::CloseApp => *flow = ControlFlow::Exit,
            UserEvent::OpenLogin => self.open_login(target),
            UserEvent::AuthNavigate(url) => self.navigate_login(&url),
            UserEvent::AuthClose => self.auth = None,
        }
    }

    fn is_login_window(&self, id: WindowId) -> bool {
        self.auth.as_ref().is_some_and(|auth| auth.window.id() == id)
    }

    fn on_window_event(&mut self, id: WindowId, event: WindowEvent, flow: &mut ControlFlow) {
        match event {
            WindowEvent::CloseRequested if self.is_login_window(id) => self.close_login(),
            WindowEvent::CloseRequested if id == self.window.id() => *flow = ControlFlow::Exit,
            WindowEvent::Resized(_) | WindowEvent::ScaleFactorChanged { .. } if id == self.window.id() => {
                fit_to_window(&self.webview, &self.window);
            }
            _ => {}
        }
    }
}

fn open_main_window(event_loop: &EventLoop<UserEvent>, state: &Arc<IpcState>) -> Result<(Window, WebView)> {
    let window = with_icons(
        WindowBuilder::new()
            .with_title(MAIN_TITLE)
            .with_inner_size(LogicalSize::new(1270.0, 740.0))
            .with_min_inner_size(LogicalSize::new(940.0, 600.0)),
    )
    .build(event_loop)
    .context("Could not open the launcher window")?;
    let webview = create_main_webview(&window, state.clone(), event_loop.create_proxy())?;
    Ok((window, webview))
}

fn run_windowed(startup: Startup) -> Result<()> {
    let event_loop: EventLoop<UserEvent> = EventLoopBuilder::with_user_event().build();
    let runtime = Runtime::new().context("Could not start the async runtime")?;
    let _entered = runtime.enter();
    let (state, rx, lock) = build_state(&runtime, startup);
    let (window, webview) = open_main_window(&event_loop, &state)?;
    let proxy = event_loop.create_proxy();
    relay_commands(rx, proxy.clone());
    let mut app = App { state, proxy, window, webview, auth: None };
    event_loop.run(move |event, target, flow| {
        *flow = ControlFlow::Wait;
        let _held = &lock;
        match event {
            Event::UserEvent(event) => app.on_user_event(event, target, flow),
            Event::WindowEvent { window_id, event, .. } => app.on_window_event(window_id, event, flow),
            Event::LoopDestroyed => navpath::on_launcher_exit(),
            _ => {}
        }
    })
}

fn main() -> ExitCode {
    init_logging();
    let args: Vec<String> = env::args().skip(1).collect();
    log::info!("Project X Launcher {VERSION}");
    let startup = match start_up(&args) {
        Ok(Some(startup)) => startup,
        Ok(None) => return ExitCode::from(1),
        Err(e) => {
            log::error!("{e:#}");
            return ExitCode::FAILURE;
        }
    };
    let outcome = if args.iter().any(|a| a == HEADLESS_FLAG) { run_headless(startup) } else { run_windowed(startup) };
    match outcome {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            log::error!("{e:#}");
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_debug_toggle_picks_the_level() {
        assert_eq!(level_for(true), LevelFilter::Debug);
        assert_eq!(level_for(false), LevelFilter::Info);
    }

    #[test]
    fn an_explicit_log_filter_is_left_alone() {
        assert_eq!(ceiling(true, true), None);
        assert_eq!(ceiling(true, false), None);
        assert_eq!(ceiling(false, true), Some(LevelFilter::Debug));
    }

    #[test]
    fn headless_logs_never_carry_sign_in_events() {
        assert_eq!(headless_event(r#"window.__projectx_callback({"type":"launch_status"})"#), r#"window.__projectx_callback({"type":"launch_status"})"#);
        assert!(!headless_event(r#"{"session":{"session_id":"secret"}}"#).contains("secret"));
    }

    #[test]
    fn the_window_icon_is_a_square_of_rgba_pixels() {
        assert_eq!(include_bytes!("../assets/projectx-64.rgba").len(), 64 * 64 * 4);
    }

    #[test]
    fn the_shared_client_is_reused() {
        let _ = http_client();
        let _ = http_client();
    }
}
