use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::process;
use std::sync::atomic::{AtomicU64, Ordering};

use anyhow::{anyhow, Context, Result};
use directories::ProjectDirs;
use serde::de::DeserializeOwned;
use serde::{Deserialize, Deserializer, Serialize};

use crate::auth::types::Account;
use crate::game::process::launcher_binary_name;
use crate::game::renderer::RendererPref;
use crate::scheduler::ScriptPlan;

pub const APP_NAME: &str = "project-x-launcher";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize)]
pub enum ServerMode {
    #[default]
    Live,
    Custom,
}

impl<'de> Deserialize<'de> for ServerMode {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let name = String::deserialize(deserializer)?;
        Ok(match name.as_str() {
            "Custom" => ServerMode::Custom,
            "Live" => ServerMode::Live,
            other => {
                log::warn!("Unknown server mode {other:?} in config.json; using Live");
                ServerMode::Live
            }
        })
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct PluginsConfig {
    #[serde(alias = "gitlab_host")]
    pub api_host: Option<String>,
    pub project_path: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    pub close_after_launch: bool,
    pub custom_launch_command: Option<String>,
    pub server_mode: ServerMode,
    pub custom_server_host: Option<String>,
    pub custom_server_port: Option<u16>,
    pub custom_config_uri: Option<String>,
    pub custom_rsa_modulus: Option<String>,
    pub auto_inject_projectx: bool,
    pub debug_logging: bool,
    pub renderer: RendererPref,
    pub plugins: PluginsConfig,
    pub character_plans: HashMap<String, ScriptPlan>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Credentials {
    #[serde(default)]
    pub sessions: Vec<SavedSession>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SavedSession {
    pub user_id: String,
    pub display_name: String,
    pub access_token: String,
    pub id_token: String,
    pub refresh_token: String,
    pub expiry: u64,
    #[serde(default)]
    pub accounts: Vec<Account>,
    #[serde(default)]
    pub session_id: Option<String>,
    #[serde(default)]
    pub consent_id_token: Option<String>,
    #[serde(default)]
    pub last_account_id: Option<String>,
}

#[derive(Debug, Clone)]
pub struct Paths {
    pub config_dir: PathBuf,
    pub data_dir: PathBuf,
    pub runtime_dir: PathBuf,
    pub config_file: PathBuf,
    pub creds_file: PathBuf,
    pub lock_file: PathBuf,
    pub rs3_binary: PathBuf,
    #[cfg_attr(not(target_os = "linux"), allow(dead_code))]
    pub rs3_hash: PathBuf,
}

impl Paths {
    pub fn new() -> Result<Paths> {
        let dirs = project_dirs().ok_or_else(|| anyhow!("Could not find this account's application folders"))?;
        let data_dir = dirs.data_dir().to_path_buf();
        let runtime_dir = dirs.runtime_dir().map(Path::to_path_buf).unwrap_or_else(|| data_dir.join("run"));
        Ok(Paths::rooted(dirs.config_dir().to_path_buf(), data_dir, runtime_dir))
    }

    fn rooted(config_dir: PathBuf, data_dir: PathBuf, runtime_dir: PathBuf) -> Paths {
        let binary = launcher_binary_name();
        Paths {
            config_file: config_dir.join("config.json"),
            creds_file: data_dir.join("creds.json"),
            lock_file: runtime_dir.join("lock"),
            rs3_binary: data_dir.join(binary),
            rs3_hash: data_dir.join(format!("{binary}.sha256")),
            config_dir,
            data_dir,
            runtime_dir,
        }
    }

    pub fn ensure_dirs(&self) -> Result<()> {
        for dir in [&self.config_dir, &self.data_dir, &self.runtime_dir] {
            fs::create_dir_all(dir).with_context(|| format!("Failed to create {}", dir.display()))?;
        }
        for dir in [&self.config_dir, &self.data_dir] {
            if let Err(e) = restrict_dir(dir) {
                log::warn!("Could not restrict {} to this account: {}", dir.display(), e);
            }
        }
        Ok(())
    }

    pub fn data_dir_for_mode(&self, mode: &ServerMode) -> PathBuf {
        match mode {
            ServerMode::Live => self.data_dir.clone(),
            ServerMode::Custom => self.data_dir.join("custom"),
        }
    }
}

pub fn project_dirs() -> Option<ProjectDirs> {
    ProjectDirs::from("", "", APP_NAME)
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn cache_dir(data_dir: &Path) -> PathBuf {
    data_dir.join("Jagex").join("RuneScape")
}

pub fn load_config(path: &Path) -> Config {
    load_json(path)
}

pub fn save_config(path: &Path, config: &Config) -> Result<()> {
    save_json(path, config)
}

pub fn load_credentials(path: &Path) -> Credentials {
    load_json(path)
}

pub fn save_credentials(path: &Path, creds: &Credentials) -> Result<()> {
    save_json(path, creds)
}

fn load_json<T: DeserializeOwned + Default>(path: &Path) -> T {
    let bytes = match fs::read(path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return T::default(),
        Err(e) => {
            log::error!("Could not read {}: {}; using defaults and leaving the file alone", path.display(), e);
            return T::default();
        }
    };
    match serde_json::from_slice(&bytes) {
        Ok(value) => value,
        Err(e) => {
            log::error!("{} is not valid: {}; using defaults", path.display(), e);
            set_aside(path);
            T::default()
        }
    }
}

fn set_aside(path: &Path) {
    let backup = free_backup_name(path);
    match fs::rename(path, &backup) {
        Ok(()) => log::warn!("Kept the unreadable file as {}", backup.display()),
        Err(e) => log::error!("Could not move {} aside: {}", path.display(), e),
    }
}

fn free_backup_name(path: &Path) -> PathBuf {
    let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let first = path.with_file_name(format!("{name}.bak"));
    if !first.exists() {
        return first;
    }
    (1..)
        .map(|n| path.with_file_name(format!("{name}.bak.{n}")))
        .find(|candidate| !candidate.exists())
        .unwrap_or(first)
}

fn save_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    let json = serde_json::to_vec_pretty(value)?;
    atomic_write(path, &json)
}

pub(crate) fn atomic_write(path: &Path, contents: &[u8]) -> Result<()> {
    let parent = path.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or(Path::new("."));
    fs::create_dir_all(parent).with_context(|| format!("Failed to create {}", parent.display()))?;
    if let Err(e) = restrict_dir(parent) {
        log::debug!("Could not restrict {}: {}", parent.display(), e);
    }
    let temp = temp_sibling(path);
    let written = write_synced(&temp, contents).and_then(|_| fs::rename(&temp, path));
    if let Err(e) = written {
        let _ = fs::remove_file(&temp);
        return Err(anyhow!(e)).with_context(|| format!("Failed to write {}", path.display()));
    }
    Ok(())
}

fn temp_sibling(path: &Path) -> PathBuf {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let serial = NEXT.fetch_add(1, Ordering::Relaxed);
    path.with_file_name(format!(".{name}.{}.{serial}.tmp", process::id()))
}

fn write_synced(path: &Path, contents: &[u8]) -> io::Result<()> {
    let mut file = owner_only_file(path)?;
    file.write_all(contents)?;
    file.sync_all()
}

#[cfg(unix)]
fn owner_only_file(path: &Path) -> io::Result<File> {
    use std::os::unix::fs::OpenOptionsExt;
    OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(path)
}

#[cfg(not(unix))]
fn owner_only_file(path: &Path) -> io::Result<File> {
    OpenOptions::new().write(true).create(true).truncate(true).open(path)
}

#[cfg(unix)]
fn restrict_dir(dir: &Path) -> io::Result<()> {
    use std::os::unix::fs::PermissionsExt;
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700))
}

#[cfg(not(unix))]
fn restrict_dir(_dir: &Path) -> io::Result<()> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;
    use std::ffi::OsString;

    #[test]
    fn a_config_from_before_the_script_channels_were_retired_still_loads() {
        let dir = scratch_dir("config-legacy");
        let path = dir.join("config.json");
        fs::write(
            &path,
            r#"{
                "close_after_launch": true,
                "plugins": {
                    "official_auto_update": true,
                    "community_auto_update": false,
                    "official_repo": "a/b",
                    "community_repo": "c/d",
                    "api_host": "https://forge.example",
                    "project_path": "team/launcher"
                }
            }"#,
        )
        .unwrap();
        let config = load_config(&path);
        assert!(config.close_after_launch);
        assert_eq!(config.plugins.api_host.as_deref(), Some("https://forge.example"));
        assert_eq!(config.plugins.project_path.as_deref(), Some("team/launcher"));
    }

    #[test]
    fn server_mode_is_lenient_and_custom_round_trips() {
        for (text, expected) in [("Proxy", ServerMode::Live), ("Banana", ServerMode::Live), ("Custom", ServerMode::Custom)] {
            let config: Config = serde_json::from_str(&format!(r#"{{"server_mode":"{text}"}}"#)).unwrap();
            assert_eq!(config.server_mode, expected, "{text}");
        }
        let json = serde_json::to_string(&Config { server_mode: ServerMode::Custom, ..Config::default() }).unwrap();
        let back: Config = serde_json::from_str(&json).unwrap();
        assert_eq!(back.server_mode, ServerMode::Custom);
    }

    #[test]
    fn the_legacy_host_key_is_read_and_saved_under_its_new_name() {
        let config: Config = serde_json::from_str(r#"{"plugins":{"gitlab_host":"https://old.example"}}"#).unwrap();
        assert_eq!(config.plugins.api_host.as_deref(), Some("https://old.example"));
        let saved = serde_json::to_string(&config).unwrap();
        assert!(saved.contains("\"api_host\""));
        assert!(!saved.contains("gitlab_host"));
    }

    #[test]
    fn a_config_round_trips_through_its_file() {
        let dir = scratch_dir("config-round-trip");
        let path = dir.join("nested").join("config.json");
        let config = Config {
            close_after_launch: true,
            custom_launch_command: Some("\"C:\\Program Files\\wrap.exe\" %command%".into()),
            custom_server_host: Some("10.0.0.2".into()),
            custom_server_port: Some(43594),
            auto_inject_projectx: true,
            debug_logging: true,
            renderer: RendererPref::OpenGl,
            ..Config::default()
        };
        save_config(&path, &config).unwrap();
        let back = load_config(&path);
        assert_eq!(serde_json::to_value(&back).unwrap(), serde_json::to_value(&config).unwrap());
    }

    #[test]
    fn a_corrupt_file_is_kept_aside_and_defaults_come_back() {
        let dir = scratch_dir("config-corrupt");
        let path = dir.join("config.json");
        fs::write(&path, "{ not json").unwrap();
        assert!(!load_config(&path).close_after_launch);
        assert!(dir.join("config.json.bak").exists());
        assert!(!path.exists());

        fs::write(&path, "[1, 2").unwrap();
        load_config(&path);
        assert!(dir.join("config.json.bak.1").exists());
    }

    #[test]
    fn a_missing_file_gives_defaults_without_creating_anything() {
        let dir = scratch_dir("config-missing");
        let creds = load_credentials(&dir.join("creds.json"));
        assert!(creds.sessions.is_empty());
        assert!(fs::read_dir(&dir).unwrap().next().is_none());
    }

    #[test]
    fn atomic_write_leaves_no_temporary_file_behind() {
        let dir = scratch_dir("atomic-write");
        let path = dir.join("state.json");
        atomic_write(&path, b"first").unwrap();
        atomic_write(&path, b"second").unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"second");
        let names: Vec<_> = fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name()).collect();
        assert_eq!(names, vec![OsString::from("state.json")]);

        let blocked = dir.join("a-folder");
        fs::create_dir_all(blocked.join("inside")).unwrap();
        assert!(atomic_write(&blocked, b"x").is_err());
        let leftovers = fs::read_dir(&dir).unwrap().filter(|e| e.as_ref().unwrap().file_name().to_string_lossy().ends_with(".tmp")).count();
        assert_eq!(leftovers, 0);
    }

    #[cfg(unix)]
    #[test]
    fn atomic_write_is_owner_only() {
        use std::os::unix::fs::PermissionsExt;
        let dir = scratch_dir("atomic-write-mode").join("private");
        let path = dir.join("creds.json");
        atomic_write(&path, b"{}").unwrap();
        assert_eq!(fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        assert_eq!(fs::metadata(&dir).unwrap().permissions().mode() & 0o777, 0o700);
    }

    #[test]
    fn mode_folders_and_the_cache_folder_are_where_the_client_expects() {
        let paths = Paths::rooted("c".into(), "d".into(), "r".into());
        assert!(paths.data_dir_for_mode(&ServerMode::Custom).ends_with("custom"));
        assert_eq!(paths.data_dir_for_mode(&ServerMode::Live), PathBuf::from("d"));
        assert!(cache_dir(Path::new("d")).ends_with(Path::new("Jagex").join("RuneScape")));
        assert!(paths.rs3_hash.to_string_lossy().ends_with(".sha256"));
        assert_eq!(paths.lock_file, PathBuf::from("r").join("lock"));
    }

    #[test]
    fn credentials_from_before_accounts_were_saved_still_load() {
        let creds: Credentials = serde_json::from_str(
            r#"{"sessions":[{"user_id":"u","display_name":"D","access_token":"a","id_token":"i","refresh_token":"r","expiry":1}]}"#,
        )
        .unwrap();
        let session = &creds.sessions[0];
        assert!(session.accounts.is_empty());
        assert!(session.session_id.is_none() && session.consent_id_token.is_none() && session.last_account_id.is_none());
    }
}
