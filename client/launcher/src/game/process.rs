use std::env;
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::mem;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

use anyhow::{Context, Result};

use crate::config::ServerMode;
use crate::game::renderer::Renderer;

const CLIENT_LOG: &str = "launcher-client.log";
const CLIENT_LOG_LIMIT: u64 = 64 * 1024 * 1024;
const COMMAND_PLACEHOLDER: &str = "%command%";
#[cfg(windows)]
const INJECTOR_NAME: &str = "projectx_injector.exe";
#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct LaunchParams<'a> {
    pub session_id: &'a str,
    pub account_id: &'a str,
    pub display_name: &'a str,
}

#[derive(Default, Clone, Copy)]
pub struct PatchEnv<'a> {
    pub rsa_modulus: Option<&'a str>,
    pub js5_modulus: Option<&'a str>,
    pub http_port: Option<u16>,
}

pub fn host_os_dir() -> &'static str {
    if cfg!(windows) {
        "windows"
    } else if cfg!(target_os = "macos") {
        "macos"
    } else {
        "linux"
    }
}

pub fn host_binary_type(renderer: Renderer) -> u8 {
    if cfg!(windows) {
        match renderer {
            Renderer::Vulkan => 10,
            Renderer::OpenGl => 2,
        }
    } else if cfg!(target_os = "macos") {
        3
    } else {
        4
    }
}

pub fn patcher_crate() -> &'static str {
    if cfg!(target_os = "macos") {
        "patcher-mac"
    } else {
        "patcher"
    }
}

pub fn patcher_lib_name() -> &'static str {
    if cfg!(windows) {
        "projectx_patcher.dll"
    } else if cfg!(target_os = "macos") {
        "libprojectx_patcher.dylib"
    } else {
        "libprojectx_patcher.so"
    }
}

pub fn launcher_binary_name() -> &'static str {
    if cfg!(windows) {
        "rs3windows.exe"
    } else if cfg!(target_os = "macos") {
        "rs3mac"
    } else {
        "rs3linux"
    }
}

#[allow(clippy::too_many_arguments)]
pub fn launch_rs3(
    binary: &Path,
    config_uri: &str,
    params: Option<&LaunchParams>,
    data_dir: &Path,
    deps_dir: &Path,
    custom_command: Option<&str>,
    patch: PatchEnv<'_>,
    working_dir: Option<&Path>,
    server_mode: &ServerMode,
) -> Result<u32> {
    let argv = launch_argv(binary, config_uri, custom_command);
    let patcher = Patcher::locate(binary, &patch);
    let mut command = patcher.command(&argv);
    apply_session(&mut command, params);
    apply_profile(&mut command, server_mode);
    patcher.apply_env(&mut command, &patch);
    apply_platform_env(&mut command, data_dir, deps_dir);
    if let Some(dir) = working_dir {
        command.current_dir(dir);
    }
    command.stdin(Stdio::null());
    attach_client_log(&mut command, data_dir);
    let child = command.spawn().context("Failed to spawn RS3 process")?;
    let pid = child.id();
    patcher.after_spawn(pid);
    Ok(pid)
}

fn launch_argv(binary: &Path, config_uri: &str, custom_command: Option<&str>) -> Vec<OsString> {
    let default: Vec<OsString> = vec![binary.as_os_str().to_owned(), "--configURI".into(), config_uri.into()];
    let Some(custom) = custom_command.filter(|c| !c.trim().is_empty()) else { return default };
    let expanded: Vec<OsString> = split_command_line(custom)
        .into_iter()
        .flat_map(|token| if token == COMMAND_PLACEHOLDER { default.clone() } else { vec![OsString::from(token)] })
        .collect();
    if expanded.is_empty() {
        default
    } else {
        expanded
    }
}

pub fn split_command_line(text: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    let mut started = false;
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '\'' => {
                started = true;
                current.extend(chars.by_ref().take_while(|&q| q != '\''));
            }
            '"' => {
                started = true;
                while let Some(q) = chars.next() {
                    match q {
                        '"' => break,
                        '\\' if matches!(chars.peek(), Some('"') | Some('\\')) => current.extend(chars.next()),
                        other => current.push(other),
                    }
                }
            }
            c if c.is_whitespace() => {
                if started {
                    tokens.push(mem::take(&mut current));
                    started = false;
                }
            }
            other => {
                started = true;
                current.push(other);
            }
        }
    }
    if started {
        tokens.push(current);
    }
    tokens
}

fn apply_session(command: &mut Command, params: Option<&LaunchParams>) {
    if let Some(params) = params {
        command.env("JX_SESSION_ID", params.session_id);
        command.env("JX_CHARACTER_ID", params.account_id);
        command.env("JX_DISPLAY_NAME", params.display_name);
    }
}

fn apply_profile(command: &mut Command, server_mode: &ServerMode) {
    let profile = match server_mode {
        ServerMode::Live => "live",
        ServerMode::Custom => "local",
    };
    command.env("PROJECTX_SERVER_PROFILE", profile);
}

fn apply_patch_vars(command: &mut Command, patch: &PatchEnv<'_>) {
    if let Some(rsa) = patch.rsa_modulus {
        command.env("PROJECTX_RSA_MODULUS", rsa);
    }
    if let Some(js5) = patch.js5_modulus {
        command.env("PROJECTX_JS5_RSA_MODULUS", js5);
    }
    if let Some(port) = patch.http_port {
        command.env("PROJECTX_HTTP_PORT", port.to_string());
    }
}

fn base_command(argv: &[OsString]) -> Command {
    let mut command = Command::new(&argv[0]);
    command.args(&argv[1..]);
    command
}

#[cfg(unix)]
struct Patcher {
    library: Option<PathBuf>,
}

#[cfg(unix)]
impl Patcher {
    fn locate(binary: &Path, patch: &PatchEnv<'_>) -> Patcher {
        if patch.rsa_modulus.is_none() {
            return Patcher { library: None };
        }
        let library = find_patcher_library(binary);
        if library.is_none() {
            log::warn!(
                "{} was not found, so the client starts unpatched. Build it with: cd client/launcher/{} && cargo build --release",
                patcher_lib_name(),
                patcher_crate()
            );
        }
        Patcher { library }
    }

    fn command(&self, argv: &[OsString]) -> Command {
        base_command(argv)
    }

    fn apply_env(&self, command: &mut Command, patch: &PatchEnv<'_>) {
        let Some(library) = &self.library else { return };
        apply_patch_vars(command, patch);
        if cfg!(target_os = "macos") {
            command.env("DYLD_INSERT_LIBRARIES", library);
            command.env("DYLD_FORCE_FLAT_NAMESPACE", "1");
        } else {
            command.env("LD_PRELOAD", library);
        }
    }

    fn after_spawn(&self, _pid: u32) {}
}

#[cfg(windows)]
struct Patcher {
    injector: Option<PathBuf>,
}

#[cfg(windows)]
impl Patcher {
    fn locate(_binary: &Path, patch: &PatchEnv<'_>) -> Patcher {
        if patch.rsa_modulus.is_none() {
            return Patcher { injector: None };
        }
        let injector = find_deploy_artifact(INJECTOR_NAME);
        match &injector {
            Some(path) => {
                let dll = find_deploy_artifact(patcher_lib_name());
                log::info!(
                    "Patching through {}; {}",
                    path.display(),
                    dll.map_or_else(|| format!("{} is not visible to the launcher", patcher_lib_name()), |d| format!("patcher at {}", d.display()))
                );
            }
            None => {
                for slot in deploy_slots(INJECTOR_NAME) {
                    log::info!("Looked for the injector at {}", slot.display());
                }
                log::warn!("{} The client starts unpatched.", missing_artifact_message(INJECTOR_NAME));
            }
        }
        Patcher { injector }
    }

    fn command(&self, argv: &[OsString]) -> Command {
        use std::os::windows::process::CommandExt;
        match &self.injector {
            Some(injector) => {
                let mut command = Command::new(injector);
                command.args(argv).creation_flags(CREATE_NO_WINDOW);
                command
            }
            None => base_command(argv),
        }
    }

    fn apply_env(&self, command: &mut Command, patch: &PatchEnv<'_>) {
        if self.injector.is_some() {
            apply_patch_vars(command, patch);
        }
    }

    fn after_spawn(&self, pid: u32) {
        use crate::game::inject::windows::patch_client;
        if self.injector.is_some() {
            patch_client(pid);
        }
    }
}

#[cfg(target_os = "linux")]
fn apply_platform_env(command: &mut Command, data_dir: &Path, deps_dir: &Path) {
    use crate::game::{gpu, nativedeps};
    apply_unix_env(command, data_dir);
    if let Some(prefix) = nativedeps::provisioned_prefix(deps_dir) {
        command.env("LD_LIBRARY_PATH", prepend_library_path(&prefix, env::var_os("LD_LIBRARY_PATH")));
    }
    gpu::apply_launch_env(command);
}

#[cfg(target_os = "macos")]
fn apply_platform_env(command: &mut Command, data_dir: &Path, _deps_dir: &Path) {
    apply_unix_env(command, data_dir);
}

#[cfg(windows)]
fn apply_platform_env(_command: &mut Command, _data_dir: &Path, _deps_dir: &Path) {}

#[cfg(unix)]
fn apply_unix_env(command: &mut Command, data_dir: &Path) {
    use crate::config::cache_dir;
    command.env("HOME", data_dir);
    command.env("RS_CACHE_DIR", cache_dir(data_dir));
    command.env("SDL_VIDEODRIVER", "x11");
    command.env("SDL_VIDEO_X11_WMCLASS", "RuneScape");
    command.env(
        "PULSE_PROP_OVERRIDE",
        "application.name='RuneScape' application.icon_name='runescape' media.role='game'",
    );
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn prepend_library_path(prefix: &Path, existing: Option<OsString>) -> OsString {
    let mut value = prefix.as_os_str().to_owned();
    if let Some(existing) = existing.filter(|e| !e.is_empty()) {
        value.push(":");
        value.push(existing);
    }
    value
}

fn attach_client_log(command: &mut Command, data_dir: &Path) {
    match open_client_log(data_dir) {
        Some(log) => {
            if let Ok(copy) = log.try_clone() {
                command.stderr(copy);
            }
            command.stdout(log);
        }
        None => log::warn!("Could not open the client log; the client writes to the launcher's own output"),
    }
}

fn open_client_log(data_dir: &Path) -> Option<File> {
    let path = data_dir.join(CLIENT_LOG);
    let oversized = fs::metadata(&path).is_ok_and(|m| m.len() >= CLIENT_LOG_LIMIT);
    let mut options = OpenOptions::new();
    options.create(true).append(true);
    if oversized && fs::rename(&path, data_dir.join(format!("{CLIENT_LOG}.1"))).is_err() {
        options.append(false).write(true).truncate(true);
    }
    options.open(&path).ok()
}

fn exe_dir() -> Option<PathBuf> {
    env::current_exe().ok()?.parent().map(Path::to_path_buf)
}

#[cfg(unix)]
pub fn find_patcher_library(client_binary: &Path) -> Option<PathBuf> {
    let lib = patcher_lib_name();
    let mut slots = Vec::new();
    if let Ok(cwd) = env::current_dir() {
        slots.push(cwd.join("data").join("client").join(host_os_dir()).join(lib));
    }
    let exe = exe_dir();
    if let Some(dir) = &exe {
        slots.push(dir.join(lib));
    }
    if let Some(dir) = client_binary.parent() {
        slots.push(dir.join(lib));
    }
    if let Some(home) = env::var_os("HOME") {
        slots.push(PathBuf::from(home).join("projectx-3").join(lib));
    }
    if let Some(dir) = &exe {
        slots.push(dir.join("..").join("..").join("..").join(patcher_crate()).join("target").join("release").join(lib));
    }
    slots.into_iter().find(|slot| slot.is_file()).and_then(|slot| fs::canonicalize(slot).ok())
}

#[cfg(windows)]
fn dev_mode() -> bool {
    cfg!(debug_assertions) || env::var_os("PROJECTX_DEV").is_some()
}

#[cfg(windows)]
fn deploy_slots(name: &str) -> Vec<PathBuf> {
    use crate::{config, helpers};
    let mut slots = Vec::new();
    if let Ok(cwd) = env::current_dir() {
        slots.push(cwd.join("data").join("client").join("windows").join(name));
    }
    let exe = exe_dir();
    if let Some(dir) = &exe {
        slots.push(dir.join(name));
    }
    if let Some(dir) = helpers::dir() {
        slots.push(dir.join(name));
    }
    if let Some(dirs) = config::project_dirs() {
        let data = dirs.data_dir();
        slots.push(data.join(name));
        slots.push(data.join("Jagex").join("launcher").join(name));
        slots.push(data.join("custom").join(name));
    }
    for variable in ["APPDATA", "LOCALAPPDATA"] {
        if let Some(base) = env::var_os(variable) {
            slots.push(PathBuf::from(base).join("ProjectX").join(name));
        }
    }
    if dev_mode() {
        if let Some(dir) = &exe {
            slots.push(dir.join("..").join("..").join("patcher-win").join("target").join("release").join(name));
        }
    }
    slots
}

#[cfg(windows)]
pub(crate) fn find_deploy_artifact(name: &str) -> Option<PathBuf> {
    deploy_slots(name).into_iter().find(|slot| slot.is_file())
}

#[cfg(windows)]
pub(crate) fn missing_artifact_message(name: &str) -> String {
    use crate::helpers;
    let folder = helpers::dir()
        .map(|dir| dir.display().to_string())
        .unwrap_or_else(|| "the launcher's data folder".to_string());
    let mut message = format!(
        "{name} is missing from {folder}. Antivirus software often removes it because it loads Project X into the game \
         client. Restore it from quarantine (Windows Security > Virus & threat protection > Protection history), or \
         restart the launcher to unpack it again, then add {folder} as an antivirus exclusion."
    );
    if dev_mode() {
        message.push_str(" Developers can build it with: cd client/launcher/patcher-win && cargo build --release");
    }
    message
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;
    use std::ffi::OsStr;

    fn argv(custom: Option<&str>) -> Vec<String> {
        launch_argv(Path::new("rs3"), "http://c/jav_config.ws", custom)
            .into_iter()
            .map(|a| a.to_string_lossy().into_owned())
            .collect()
    }

    #[test]
    fn the_placeholder_expands_to_the_default_command() {
        let default = vec!["rs3", "--configURI", "http://c/jav_config.ws"];
        assert_eq!(argv(None), default);
        assert_eq!(argv(Some("   ")), default);
        assert_eq!(argv(Some("%command%")), default);
        assert_eq!(argv(Some("gamemoderun %command% --fast")), [vec!["gamemoderun"], default.clone(), vec!["--fast"]].concat());
        assert_eq!(argv(Some("%command% %command%")).len(), 6);
    }

    #[test]
    fn quoted_arguments_keep_their_spaces() {
        assert_eq!(
            split_command_line(r#""C:\Program Files\Wrap\wrap.exe" --flag %command%"#),
            vec![r"C:\Program Files\Wrap\wrap.exe", "--flag", "%command%"]
        );
        assert_eq!(split_command_line("env 'A=b c' run"), vec!["env", "A=b c", "run"]);
        assert_eq!(split_command_line(r#"say "a \"quoted\" word""#), vec!["say", r#"a "quoted" word"#]);
        assert_eq!(split_command_line(r#"x """#), vec!["x", ""]);
        assert_eq!(split_command_line(r"C:\tools\wrap.exe  %command%"), vec![r"C:\tools\wrap.exe", "%command%"]);
        assert_eq!(split_command_line("  a\tb  "), vec!["a", "b"]);
        assert_eq!(split_command_line("open \"unterminated arg"), vec!["open", "unterminated arg"]);
    }

    fn env_of<'a>(command: &'a Command, name: &str) -> Option<&'a OsStr> {
        command.get_envs().find(|(k, _)| *k == OsStr::new(name)).and_then(|(_, v)| v)
    }

    #[test]
    fn both_server_modes_declare_their_profile() {
        for (mode, expected) in [(ServerMode::Live, "live"), (ServerMode::Custom, "local")] {
            let mut command = Command::new("x");
            apply_profile(&mut command, &mode);
            assert_eq!(env_of(&command, "PROJECTX_SERVER_PROFILE"), Some(OsStr::new(expected)));
        }
    }

    #[test]
    fn the_session_hand_off_appears_only_with_a_character() {
        let mut bare = Command::new("x");
        apply_session(&mut bare, None);
        assert!(env_of(&bare, "JX_SESSION_ID").is_none());
        let mut signed_in = Command::new("x");
        apply_session(&mut signed_in, Some(&LaunchParams { session_id: "s", account_id: "a", display_name: "d" }));
        assert_eq!(env_of(&signed_in, "JX_CHARACTER_ID"), Some(OsStr::new("a")));
        assert_eq!(env_of(&signed_in, "JX_DISPLAY_NAME"), Some(OsStr::new("d")));
    }

    #[test]
    fn patch_variables_need_a_located_patcher() {
        let patch = PatchEnv { rsa_modulus: Some("abc"), js5_modulus: Some("def"), http_port: Some(8829) };
        let unpatched = Patcher::locate(Path::new("missing-client-binary"), &PatchEnv::default());
        let mut command = Command::new("x");
        unpatched.apply_env(&mut command, &patch);
        assert!(env_of(&command, "PROJECTX_RSA_MODULUS").is_none());
        let mut forced = Command::new("x");
        apply_patch_vars(&mut forced, &patch);
        assert_eq!(env_of(&forced, "PROJECTX_HTTP_PORT"), Some(OsStr::new("8829")));
        assert_eq!(env_of(&forced, "PROJECTX_JS5_RSA_MODULUS"), Some(OsStr::new("def")));
    }

    #[test]
    fn the_library_path_puts_the_prefix_first() {
        let joined = prepend_library_path(Path::new("/deps"), Some("/usr/lib".into()));
        assert_eq!(joined, OsString::from("/deps:/usr/lib"));
        assert_eq!(prepend_library_path(Path::new("/deps"), Some("".into())), OsString::from("/deps"));
        assert_eq!(prepend_library_path(Path::new("/deps"), None), OsString::from("/deps"));
    }

    #[test]
    fn an_oversized_client_log_is_rotated() {
        let dir = scratch_dir("client-log");
        let log = dir.join(CLIENT_LOG);
        fs::write(dir.join(format!("{CLIENT_LOG}.1")), b"older").unwrap();
        File::create(&log).unwrap().set_len(CLIENT_LOG_LIMIT).unwrap();
        drop(open_client_log(&dir).unwrap());
        assert_eq!(fs::metadata(&log).unwrap().len(), 0);
        assert_eq!(fs::metadata(dir.join(format!("{CLIENT_LOG}.1"))).unwrap().len(), CLIENT_LOG_LIMIT);

        fs::write(&log, b"small").unwrap();
        drop(open_client_log(&dir).unwrap());
        assert_eq!(fs::read(&log).unwrap(), b"small");
    }

    #[test]
    fn per_host_names_agree() {
        if cfg!(windows) {
            assert_eq!((host_os_dir(), launcher_binary_name(), patcher_lib_name()), ("windows", "rs3windows.exe", "projectx_patcher.dll"));
            assert_eq!(host_binary_type(Renderer::Vulkan), 10);
            assert_eq!(host_binary_type(Renderer::OpenGl), 2);
        } else if cfg!(target_os = "linux") {
            assert_eq!((host_os_dir(), launcher_binary_name(), patcher_lib_name()), ("linux", "rs3linux", "libprojectx_patcher.so"));
            assert_eq!(host_binary_type(Renderer::Vulkan), 4);
        }
    }

    #[cfg(windows)]
    #[test]
    fn the_missing_helper_message_names_the_file_and_folder() {
        let message = missing_artifact_message("projectx_injector.exe");
        assert!(message.contains("projectx_injector.exe"));
        assert!(message.contains("quarantine"));
        assert_eq!(message.contains("cargo build"), dev_mode());
    }
}
