use std::env;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, SystemTime};

use anyhow::{anyhow, bail, Context, Error, Result};
use reqwest::Client;
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use url::Url;

use crate::config::{atomic_write, PluginsConfig};
use crate::download::hex;

const DEFAULT_API_HOST: &str = "https://api.github.com";
const DEFAULT_PROJECT: &str = "iEasyScript/launcher";
const MANIFEST_NAME: &str = "plugins-manifest.json";
const CATALOG_TTL: Duration = Duration::from_secs(10 * 60);
const RETIRED_CHANNELS: [&str; 2] = ["official", "community"];
const LAUNCHER_ASSET_PREFIX: &str = "project-x-launcher-";

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct LauncherDownload {
    pub platform: String,
    pub file: String,
    pub url: String,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub size: u64,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub version: String,
    #[serde(default)]
    pub download: String,
    #[serde(default)]
    pub page: String,
}

impl LauncherDownload {
    pub fn version_label(&self) -> &str {
        if self.version.is_empty() {
            &self.file
        } else {
            &self.version
        }
    }

    pub fn download_url(&self) -> &str {
        if self.download.is_empty() {
            &self.url
        } else {
            &self.download
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct ReleaseArtifact {
    pub file: String,
    #[serde(default)]
    pub version: String,
    pub url: String,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub size: u64,
    #[serde(default)]
    pub platform: String,
}

#[derive(Debug, Clone)]
pub struct Catalog {
    pub release_tag: String,
    pub launcher: Vec<LauncherDownload>,
    pub engine: Option<ReleaseArtifact>,
    pub supervisor: Option<ReleaseArtifact>,
    pub bootstrap: Vec<ReleaseArtifact>,
    pub navpath: Vec<ReleaseArtifact>,
    pub navpath_map: Option<ReleaseArtifact>,
    pub fetched_at: SystemTime,
}

impl Catalog {
    pub fn bootstrap_for(&self, platform: &str) -> Option<&ReleaseArtifact> {
        self.bootstrap.iter().find(|a| a.platform == platform)
    }

    pub fn navpath_for(&self, platform: &str) -> Option<&ReleaseArtifact> {
        self.navpath.iter().find(|a| a.platform == platform)
    }

    pub fn is_stale(&self) -> bool {
        self.fetched_at.elapsed().map_or(true, |age| age > CATALOG_TTL)
    }
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct Manifest {
    version: String,
    launcher: Vec<LauncherDownload>,
    engine: Option<ReleaseArtifact>,
    supervisor: Option<ReleaseArtifact>,
    bootstrap: Vec<ReleaseArtifact>,
    navpath: Vec<ReleaseArtifact>,
    #[serde(rename = "navpathMap")]
    navpath_map: Option<ReleaseArtifact>,
}

#[derive(Debug, Deserialize)]
struct Release {
    tag_name: String,
    #[serde(default)]
    assets: Vec<Asset>,
}

#[derive(Debug, Deserialize)]
struct Asset {
    name: String,
    browser_download_url: String,
}

pub fn platform_tag() -> Option<&'static str> {
    match (env::consts::OS, env::consts::ARCH) {
        ("linux", "x86_64") => Some("linux-x86_64"),
        ("windows", "x86_64") => Some("windows-x86_64"),
        ("macos", _) => Some("macos-universal"),
        _ => None,
    }
}

fn platform_label(platform: &str) -> String {
    match platform {
        "linux-x86_64" => "Linux (x86-64)".into(),
        "windows-x86_64" => "Windows (x86-64)".into(),
        "macos-universal" => "macOS (Universal)".into(),
        other => other.replace('-', " "),
    }
}

struct Source {
    api: String,
    project: String,
}

impl Source {
    fn from(cfg: &PluginsConfig) -> Source {
        let pick = |value: &Option<String>, default: &str| {
            value.as_deref().map(str::trim).filter(|v| !v.is_empty()).unwrap_or(default).to_string()
        };
        Source {
            api: pick(&cfg.api_host, DEFAULT_API_HOST).trim_end_matches('/').to_string(),
            project: pick(&cfg.project_path, DEFAULT_PROJECT).trim_matches('/').to_string(),
        }
    }

    fn uses_web_path(&self) -> bool {
        self.api == DEFAULT_API_HOST
    }
}

pub async fn fetch_catalog(client: &Client, cfg: &PluginsConfig) -> Result<Catalog> {
    let source = Source::from(cfg);
    if source.uses_web_path() {
        let url = format!("https://github.com/{}/releases/latest/download/{MANIFEST_NAME}", source.project);
        match catalog_from_web(client, &url).await {
            Ok(catalog) => return Ok(catalog),
            Err(e) => log::info!("Release manifest not reachable on the web path ({e:#}); asking the API"),
        }
    }
    catalog_from_api(client, &source).await
}

async fn catalog_from_web(client: &Client, url: &str) -> Result<Catalog> {
    let manifest: Manifest = get_json(client, url).await?;
    let version = manifest.version.trim().trim_start_matches('v').to_string();
    if version.is_empty() {
        bail!("{url} names no release version");
    }
    Ok(catalog_from_manifest(format!("v{version}"), manifest))
}

async fn catalog_from_api(client: &Client, source: &Source) -> Result<Catalog> {
    let release = latest_release(client, source).await?;
    match release.assets.iter().find(|a| a.name == MANIFEST_NAME) {
        Some(asset) => {
            let manifest: Manifest = get_json(client, &asset.browser_download_url).await?;
            Ok(catalog_from_manifest(release.tag_name.clone(), manifest))
        }
        None => Ok(catalog_from_asset_names(&release)),
    }
}

async fn latest_release(client: &Client, source: &Source) -> Result<Release> {
    let latest = format!("{}/repos/{}/releases/latest", source.api, source.project);
    match get_json::<Release>(client, &latest).await {
        Ok(release) => Ok(release),
        Err(e) => {
            log::info!("No latest release ({e:#}); listing releases instead");
            let list = format!("{}/repos/{}/releases?per_page=1", source.api, source.project);
            let releases: Vec<Release> = get_json(client, &list).await?;
            releases.into_iter().next().ok_or_else(|| anyhow!("no releases published yet"))
        }
    }
}

async fn get_json<T: DeserializeOwned>(client: &Client, url: &str) -> Result<T> {
    let response = client.get(url).send().await.with_context(|| format!("Could not reach {url}"))?;
    if !response.status().is_success() {
        bail!("{url} answered {}", response.status());
    }
    response.json().await.with_context(|| format!("{url} did not send what was expected"))
}

fn catalog_from_manifest(release_tag: String, manifest: Manifest) -> Catalog {
    Catalog {
        release_tag,
        launcher: manifest.launcher.into_iter().map(labelled).collect(),
        engine: manifest.engine,
        supervisor: manifest.supervisor,
        bootstrap: manifest.bootstrap,
        navpath: manifest.navpath,
        navpath_map: manifest.navpath_map,
        fetched_at: SystemTime::now(),
    }
}

fn catalog_from_asset_names(release: &Release) -> Catalog {
    let version = release.tag_name.trim_start_matches('v').to_string();
    let launcher = release
        .assets
        .iter()
        .filter_map(|asset| {
            let platform = launcher_platform(&asset.name, &version)?;
            Some(labelled(LauncherDownload {
                platform,
                file: asset.name.clone(),
                url: asset.browser_download_url.clone(),
                sha256: String::new(),
                size: 0,
                label: String::new(),
                version: version.clone(),
                download: String::new(),
                page: String::new(),
            }))
        })
        .collect();
    let engine = release.assets.iter().find(|a| a.name == "projectx-engine.jar").map(|asset| ReleaseArtifact {
        file: format!("projectx-engine-{version}.jar"),
        version: version.clone(),
        url: asset.browser_download_url.clone(),
        sha256: String::new(),
        size: 0,
        platform: String::new(),
    });
    Catalog {
        release_tag: release.tag_name.clone(),
        launcher,
        engine,
        supervisor: None,
        bootstrap: Vec::new(),
        navpath: Vec::new(),
        navpath_map: None,
        fetched_at: SystemTime::now(),
    }
}

fn launcher_platform(asset: &str, version: &str) -> Option<String> {
    let rest = asset.strip_prefix(LAUNCHER_ASSET_PREFIX)?;
    let rest = [".tar.gz", ".zip", ".exe"].iter().find_map(|ext| rest.strip_suffix(ext)).unwrap_or(rest);
    let rest = rest.strip_suffix(&format!("-{version}")).unwrap_or(rest);
    (!rest.is_empty()).then(|| rest.to_string())
}

fn labelled(mut download: LauncherDownload) -> LauncherDownload {
    download.label = platform_label(&download.platform);
    download.page = release_page(&download.url);
    download
}

fn release_page(url: &str) -> String {
    match url.split_once("/releases/download/") {
        Some((repo, rest)) => match rest.split('/').next().filter(|tag| !tag.is_empty() && rest.contains('/')) {
            Some(tag) => format!("{repo}/releases/tag/{tag}"),
            None => format!("{repo}/releases"),
        },
        None => url.to_string(),
    }
}

fn plain_release(version: &str) -> Option<(u64, u64, u64)> {
    let version = version.trim();
    let version = version.strip_prefix('v').unwrap_or(version);
    let mut parts = version.split('.');
    let mut number = || parts.next().filter(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()))?.parse().ok();
    let triple = (number()?, number()?, number()?);
    parts.next().is_none().then_some(triple)
}

pub fn launcher_update(catalog: &Catalog) -> Option<&LauncherDownload> {
    update_offered(crate::VERSION, catalog, platform_tag()?)
}

fn update_offered<'a>(running: &str, catalog: &'a Catalog, platform: &str) -> Option<&'a LauncherDownload> {
    let current = plain_release(running)?;
    let published = plain_release(&catalog.release_tag)?;
    if published <= current {
        return None;
    }
    catalog.launcher.iter().find(|d| d.platform == platform)
}

#[derive(Serialize, Deserialize, Debug, Clone)]
pub struct InstalledPlugin {
    pub id: String,
    pub version: String,
    pub file: String,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub installed_at: u64,
}

#[derive(Serialize, Deserialize, Debug, Clone, Default)]
pub struct InstalledPlugins {
    #[serde(default)]
    pub entries: Vec<InstalledPlugin>,
}

pub fn scripts_dir() -> Result<PathBuf> {
    let dir = home_dir()?.join(".projectx").join("scripts");
    fs::create_dir_all(&dir).with_context(|| format!("Failed to create {}", dir.display()))?;
    Ok(dir)
}

pub(crate) fn home_dir() -> Result<PathBuf> {
    #[cfg(test)]
    if let Some(home) = tests::HOME_OVERRIDE.lock().unwrap_or_else(|e| e.into_inner()).clone() {
        fs::create_dir_all(&home)?;
        return Ok(home);
    }
    account_home().ok_or_else(|| anyhow!("Could not find this account's home folder"))
}

#[cfg(unix)]
fn account_home() -> Option<PathBuf> {
    use std::ffi::{CStr, OsStr};
    use std::{mem, ptr};
    use std::os::unix::ffi::OsStrExt;

    let mut buffer = vec![0 as libc::c_char; 16 * 1024];
    let mut entry: libc::passwd = unsafe { mem::zeroed() };
    let mut found: *mut libc::passwd = ptr::null_mut();
    let status = unsafe { libc::getpwuid_r(libc::getuid(), &mut entry, buffer.as_mut_ptr(), buffer.len(), &mut found) };
    let from_passwd = (status == 0 && !found.is_null() && !entry.pw_dir.is_null()).then(|| {
        let dir = unsafe { CStr::from_ptr(entry.pw_dir) };
        PathBuf::from(OsStr::from_bytes(dir.to_bytes()))
    });
    from_passwd
        .filter(|p| !p.as_os_str().is_empty())
        .or_else(|| directories::BaseDirs::new().map(|d| d.home_dir().to_path_buf()))
}

#[cfg(not(unix))]
fn account_home() -> Option<PathBuf> {
    directories::BaseDirs::new().map(|d| d.home_dir().to_path_buf())
}

pub fn state_file(config_dir: &Path) -> PathBuf {
    config_dir.join("plugins.json")
}

pub fn load_state(config_dir: &Path) -> InstalledPlugins {
    let path = state_file(config_dir);
    match fs::read(&path) {
        Ok(bytes) => serde_json::from_slice(&bytes).unwrap_or_else(|e| {
            log::warn!("{} is unreadable ({e}); treating it as empty", path.display());
            InstalledPlugins::default()
        }),
        Err(_) => InstalledPlugins::default(),
    }
}

pub fn retire_script_channels(config_dir: &Path) -> Vec<Result<String>> {
    let mut state = load_state(config_dir);
    if !state.entries.iter().any(is_retired) {
        return Vec::new();
    }
    let dir = match scripts_dir() {
        Ok(dir) => dir,
        Err(e) => return vec![Err(e)],
    };
    let mut outcomes = Vec::new();
    state.entries.retain(|entry| {
        if !is_retired(entry) {
            return true;
        }
        let outcome = remove_recorded_jar(&dir, &entry.file);
        let keep = outcome.is_err();
        outcomes.push(outcome);
        keep
    });
    let saved = serde_json::to_vec_pretty(&state)
        .map_err(Error::from)
        .and_then(|json| atomic_write(&state_file(config_dir), &json));
    if let Err(e) = saved {
        outcomes.push(Err(e.context("Could not save the script channel state")));
    }
    outcomes
}

fn is_retired(entry: &InstalledPlugin) -> bool {
    RETIRED_CHANNELS.contains(&entry.id.as_str())
}

fn remove_recorded_jar(dir: &Path, file: &str) -> Result<String> {
    if !is_plain_file_name(file) {
        bail!("refusing to delete {file:?}: it is not a plain file name");
    }
    match fs::remove_file(dir.join(file)) {
        Ok(()) => Ok(file.to_string()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(file.to_string()),
        Err(e) => Err(anyhow!("Could not delete {file}: {e}")),
    }
}

fn is_plain_file_name(name: &str) -> bool {
    !name.is_empty() && name != "." && name != ".." && !name.contains(['/', '\\']) && !name.contains(':')
}

#[derive(Serialize, Debug, Clone)]
pub struct LauncherStatus {
    pub launcher_version: String,
    pub release_tag: Option<String>,
    pub launcher_update: Option<LauncherDownload>,
}

pub fn launcher_status(catalog: Option<&Catalog>) -> LauncherStatus {
    LauncherStatus {
        launcher_version: crate::VERSION.to_string(),
        release_tag: catalog.map(|c| c.release_tag.clone()),
        launcher_update: catalog.and_then(launcher_update).cloned(),
    }
}

pub fn hex_digest(bytes: &[u8]) -> String {
    hex(&Sha256::digest(bytes))
}

pub fn open_url(url: &str) -> Result<()> {
    let parsed = Url::parse(url).with_context(|| format!("{url:?} is not a web address"))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        bail!("refusing to open {:?}: only http and https links open", parsed.scheme());
    }
    open_in_browser(parsed.as_str())
}

#[cfg(windows)]
fn open_in_browser(url: &str) -> Result<()> {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr;
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;

    let wide = |text: &str| OsStr::new(text).encode_wide().chain(Some(0)).collect::<Vec<u16>>();
    let verb = wide("open");
    let target = wide(url);
    let result = unsafe {
        ShellExecuteW(
            ptr::null_mut(),
            verb.as_ptr(),
            target.as_ptr(),
            ptr::null(),
            ptr::null(),
            SW_SHOWNORMAL,
        )
    };
    let code = result as isize;
    if code <= 32 {
        bail!("the system could not open the link (code {code})");
    }
    Ok(())
}

#[cfg(target_os = "macos")]
fn open_in_browser(url: &str) -> Result<()> {
    spawn_opener("open", &[url])
}

#[cfg(not(any(windows, target_os = "macos")))]
fn open_in_browser(url: &str) -> Result<()> {
    spawn_opener("xdg-open", &[url]).or_else(|first| spawn_opener("gio", &["open", url]).map_err(|_| first))
}

#[cfg(not(windows))]
fn spawn_opener(program: &str, args: &[&str]) -> Result<()> {
    use std::thread;
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .with_context(|| format!("could not run {program}"))?;
    thread::spawn(move || {
        let _ = child.wait();
    });
    Ok(())
}

#[cfg(windows)]
#[allow(dead_code)]
fn spawn_opener(program: &str, args: &[&str]) -> Result<()> {
    Command::new(program).args(args).stdin(Stdio::null()).spawn().map(|_| ()).with_context(|| format!("could not run {program}"))
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::testing::{closed_port, scratch_dir, serve, Reply};
    use crate::testing::Server;
    use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

    pub(crate) static HOME_REDIRECT: Mutex<()> = Mutex::new(());
    pub(crate) static HOME_OVERRIDE: Mutex<Option<PathBuf>> = Mutex::new(None);

    fn redirected_home(label: &str) -> (MutexGuard<'static, ()>, PathBuf) {
        let guard = HOME_REDIRECT.lock().unwrap_or_else(|e| e.into_inner());
        let home = scratch_dir(label);
        *HOME_OVERRIDE.lock().unwrap_or_else(|e| e.into_inner()) = Some(home.clone());
        (guard, home)
    }

    fn download(platform: &str) -> LauncherDownload {
        LauncherDownload {
            platform: platform.into(),
            file: format!("project-x-launcher-{platform}-3.3.0.exe"),
            url: "https://github.com/o/r/releases/tag/v3.3.0".into(),
            sha256: String::new(),
            size: 1,
            label: String::new(),
            version: "3.3.0".into(),
            download: String::new(),
            page: String::new(),
        }
    }

    fn catalog(tag: &str, launcher: Vec<LauncherDownload>) -> Catalog {
        Catalog {
            release_tag: tag.into(),
            launcher,
            engine: None,
            supervisor: None,
            bootstrap: Vec::new(),
            navpath: Vec::new(),
            navpath_map: None,
            fetched_at: SystemTime::now(),
        }
    }

    #[test]
    fn launcher_entries_of_both_manifest_generations_give_the_file_link() {
        let current: Manifest = serde_json::from_str(
            r#"{"schema":1,"version":"1.30.0","plugins":[],"launcher":[{"platform":"windows-x86_64","file":"l.exe",
            "version":"1.30.0","sha256":"ab","size":5,"url":"https://github.com/o/r/releases/tag/v1.30.0",
            "download":"https://github.com/o/r/releases/download/v1.30.0/l.exe"}]}"#,
        )
        .unwrap();
        let catalog = catalog_from_manifest("v1.30.0".into(), current);
        let entry = &catalog.launcher[0];
        assert_eq!(entry.download_url(), "https://github.com/o/r/releases/download/v1.30.0/l.exe");
        assert_eq!(entry.page, "https://github.com/o/r/releases/tag/v1.30.0");
        assert_eq!(entry.label, "Windows (x86-64)");

        let older: Manifest = serde_json::from_str(
            r#"{"version":"1.28.0","launcher":[{"platform":"linux-x86_64","file":"l.tar.gz",
            "url":"https://github.com/o/r/releases/download/v1.28.0/l.tar.gz"}]}"#,
        )
        .unwrap();
        let catalog = catalog_from_manifest("v1.28.0".into(), older);
        let entry = &catalog.launcher[0];
        assert_eq!(entry.download_url(), "https://github.com/o/r/releases/download/v1.28.0/l.tar.gz");
        assert_eq!(entry.page, "https://github.com/o/r/releases/tag/v1.28.0");
        assert_eq!(entry.version_label(), "l.tar.gz");
    }

    #[test]
    fn release_pages_follow_github_asset_links_only() {
        assert_eq!(release_page("https://github.com/o/r/releases/download/v1/f.exe"), "https://github.com/o/r/releases/tag/v1");
        assert_eq!(release_page("https://github.com/o/r/releases/download//f.exe"), "https://github.com/o/r/releases");
        assert_eq!(release_page("https://example.com/f.exe"), "https://example.com/f.exe");
    }

    #[test]
    fn a_minimal_manifest_parses_with_empty_engine_home_fields() {
        let manifest: Manifest = serde_json::from_str(r#"{"schema":1,"version":"1.0.0","plugins":[]}"#).unwrap();
        let catalog = catalog_from_manifest("v1.0.0".into(), manifest);
        assert!(catalog.engine.is_none() && catalog.supervisor.is_none() && catalog.navpath_map.is_none());
        assert!(catalog.bootstrap.is_empty() && catalog.navpath.is_empty());
    }

    #[test]
    fn bootstraps_navpath_archives_and_the_map_are_found_per_platform() {
        let manifest: Manifest = serde_json::from_str(
            r#"{"version":"2.0.0",
            "supervisor":{"file":"projectx-supervisor-2.0.0.jar","url":"u","sha256":"s"},
            "bootstrap":[{"file":"libprojectxbootstrap-2.0.0.so","url":"u1","platform":"linux-x86_64"},
                         {"file":"projectxbootstrap-2.0.0.dll","url":"u2","platform":"windows-x86_64"}],
            "navpath":[{"file":"navpath-2.0.0-linux-x86_64.tar.gz","url":"n1","platform":"linux-x86_64"},
                       {"file":"navpath-2.0.0-windows-x86_64.zip","url":"n2","platform":"windows-x86_64"}],
            "navpathMap":{"file":"navpath-map-2.0.0.db","url":"m","platform":"any"}}"#,
        )
        .unwrap();
        let catalog = catalog_from_manifest("v2.0.0".into(), manifest);
        assert!(catalog.supervisor.is_some());
        assert_eq!(catalog.bootstrap_for("linux-x86_64").unwrap().url, "u1");
        assert_eq!(catalog.bootstrap_for("windows-x86_64").unwrap().url, "u2");
        assert!(catalog.bootstrap_for("macos-universal").is_none());
        assert_eq!(catalog.navpath_for("windows-x86_64").unwrap().url, "n2");
        assert_eq!(catalog.navpath_map.unwrap().platform, "any");
    }

    #[test]
    fn only_the_default_api_host_uses_the_web_path() {
        assert!(Source::from(&PluginsConfig::default()).uses_web_path());
        let blank = PluginsConfig { api_host: Some("  ".into()), project_path: Some(" /a/b/ ".into()) };
        let source = Source::from(&blank);
        assert!(source.uses_web_path());
        assert_eq!(source.project, "a/b");
        let custom = PluginsConfig { api_host: Some("http://forge.local/".into()), project_path: None };
        let source = Source::from(&custom);
        assert!(!source.uses_web_path());
        assert_eq!(source.api, "http://forge.local");
    }

    #[test]
    fn plain_versions_are_parsed_and_ordered_numerically() {
        assert_eq!(plain_release("3.2.0"), Some((3, 2, 0)));
        assert_eq!(plain_release("v3.2.0"), Some((3, 2, 0)));
        assert_eq!(plain_release(" 3.2.0 "), Some((3, 2, 0)));
        for bad in ["3.2", "3.2.0.1", "three", "0.1.0-dev", "0.0.0-dev.4.abcdef12", "3.2.0+meta", ""] {
            assert_eq!(plain_release(bad), None, "{bad}");
        }
        assert!(plain_release("3.10.0") > plain_release("3.9.0"));
    }

    #[test]
    fn updates_are_offered_only_to_older_plain_releases_with_a_build() {
        let published = catalog("v3.3.0", vec![download("windows-x86_64")]);
        assert!(update_offered("3.2.9", &published, "windows-x86_64").is_some());
        assert!(update_offered("0.1.0-dev", &published, "windows-x86_64").is_none());
        assert!(update_offered("3.3.0", &published, "windows-x86_64").is_none());
        assert!(update_offered("3.4.0", &published, "windows-x86_64").is_none());
        assert!(update_offered("3.2.0", &published, "linux-x86_64").is_none());
        let prerelease = catalog("v3.4.0-rc.1", vec![download("windows-x86_64")]);
        assert!(update_offered("3.2.0", &prerelease, "windows-x86_64").is_none());
    }

    #[test]
    fn staleness_starts_after_ten_minutes_or_with_a_future_clock() {
        let mut aged = catalog("v1.0.0", Vec::new());
        assert!(!aged.is_stale());
        aged.fetched_at = SystemTime::now() - Duration::from_secs(10 * 60 + 1);
        assert!(aged.is_stale());
        aged.fetched_at = SystemTime::now() + Duration::from_secs(60);
        assert!(aged.is_stale());
    }

    #[test]
    fn launcher_status_uses_the_keys_the_page_reads() {
        let status = launcher_status(None);
        let json = serde_json::to_value(&status).unwrap();
        let keys: Vec<&String> = json.as_object().unwrap().keys().collect();
        assert_eq!(keys, vec!["launcher_update", "launcher_version", "release_tag"]);
        assert_eq!(json["launcher_version"], crate::VERSION);
    }

    #[test]
    fn asset_names_alone_give_launchers_and_an_engine() {
        let release: Release = serde_json::from_str(
            r#"{"tag_name":"v1.2.0","assets":[
            {"name":"project-x-launcher-windows-x86_64-1.2.0.exe","browser_download_url":"https://github.com/o/r/releases/download/v1.2.0/a.exe"},
            {"name":"project-x-launcher-linux-x86_64.tar.gz","browser_download_url":"https://github.com/o/r/releases/download/v1.2.0/b.tar.gz"},
            {"name":"projectx-engine.jar","browser_download_url":"https://github.com/o/r/releases/download/v1.2.0/e.jar"}]}"#,
        )
        .unwrap();
        let catalog = catalog_from_asset_names(&release);
        let platforms: Vec<&str> = catalog.launcher.iter().map(|l| l.platform.as_str()).collect();
        assert_eq!(platforms, vec!["windows-x86_64", "linux-x86_64"]);
        assert!(catalog.launcher.iter().all(|l| l.sha256.is_empty()));
        let engine = catalog.engine.unwrap();
        assert_eq!(engine.file, "projectx-engine-1.2.0.jar");
        assert!(engine.sha256.is_empty());
        assert!(catalog.supervisor.is_none() && catalog.bootstrap.is_empty());
    }

    fn forge(release_template: &'static str, latest_status: u16) -> Server {
        let port = Arc::new(OnceLock::<u16>::new());
        let known = port.clone();
        let server = serve(move |request| {
            let release = release_template.replace("{base}", &format!("http://127.0.0.1:{}", known.get().copied().unwrap_or(0)));
            match request.path.as_str() {
                "/repos/team/launcher/releases/latest" if latest_status == 200 => Reply::ok(release),
                "/repos/team/launcher/releases/latest" => Reply::status(latest_status, "{}"),
                "/repos/team/launcher/releases?per_page=1" => Reply::ok(format!("[{release}]")),
                "/manifest" => Reply::ok(
                    r#"{"version":"9.9.9","plugins":[{"id":"stray"}],
                    "engine":{"file":"projectx-engine-2.0.0.jar","url":"http://e","sha256":"ff"}}"#,
                ),
                _ => Reply::status(404, ""),
            }
        });
        let _ = port.set(server.port);
        server
    }

    fn forge_config(port: u16) -> PluginsConfig {
        PluginsConfig { api_host: Some(format!("http://127.0.0.1:{port}")), project_path: Some("team/launcher".into()) }
    }

    #[tokio::test]
    async fn a_custom_forge_serves_the_manifest_asset() {
        let server = forge(
            r#"{"tag_name":"v2.0.0","assets":[{"name":"plugins-manifest.json","browser_download_url":"{base}/manifest"}]}"#,
            200,
        );
        let catalog = fetch_catalog(&Client::new(), &forge_config(server.port)).await.unwrap();
        assert_eq!(catalog.release_tag, "v2.0.0");
        assert_eq!(catalog.engine.unwrap().file, "projectx-engine-2.0.0.jar");
    }

    #[tokio::test]
    async fn a_missing_latest_release_falls_back_to_the_list() {
        let server = forge(r#"{"tag_name":"v0.9.0","assets":[]}"#, 404);
        let catalog = fetch_catalog(&Client::new(), &forge_config(server.port)).await.unwrap();
        assert_eq!(catalog.release_tag, "v0.9.0");
        let paths: Vec<String> = server.hits().into_iter().map(|r| r.path).collect();
        assert_eq!(paths, vec!["/repos/team/launcher/releases/latest", "/repos/team/launcher/releases?per_page=1"]);
    }

    #[tokio::test]
    async fn an_empty_release_list_is_an_error() {
        let server = serve(|request| {
            if request.path.ends_with("/latest") {
                Reply::status(404, "{}")
            } else {
                Reply::ok("[]")
            }
        });
        let error = fetch_catalog(&Client::new(), &forge_config(server.port)).await.unwrap_err();
        assert!(error.to_string().contains("no releases published yet"));
    }

    #[tokio::test]
    async fn an_unreachable_forge_is_an_error_naming_the_address() {
        let port = closed_port();
        let error = fetch_catalog(&Client::new(), &forge_config(port)).await.unwrap_err();
        assert!(format!("{error:#}").contains(&port.to_string()));
    }

    fn write_state(config_dir: &Path, json: &str) {
        fs::write(state_file(config_dir), json).unwrap();
    }

    #[test]
    fn retiring_removes_only_the_recorded_channel_jars() {
        let (_guard, home) = redirected_home("retire");
        let config_dir = home.join("config");
        fs::create_dir_all(&config_dir).unwrap();
        let scripts = scripts_dir().unwrap();
        for jar in ["official.jar", "community.jar", "hand-built-community.jar", "store.jar"] {
            fs::write(scripts.join(jar), b"jar").unwrap();
        }
        write_state(
            &config_dir,
            r#"{"entries":[{"id":"official","version":"1","file":"official.jar"},
            {"id":"community","version":"1","file":"community.jar"},
            {"id":"community","version":"1","file":"gone.jar"},
            {"id":"other","version":"1","file":"other.jar"}]}"#,
        );
        let outcomes: Vec<String> = retire_script_channels(&config_dir).into_iter().map(|o| o.unwrap()).collect();
        assert_eq!(outcomes, vec!["official.jar", "community.jar", "gone.jar"]);
        assert!(scripts.join("hand-built-community.jar").exists() && scripts.join("store.jar").exists());
        assert!(!scripts.join("official.jar").exists());
        let left = load_state(&config_dir);
        assert_eq!(left.entries.len(), 1);
        assert_eq!(left.entries[0].id, "other");
        assert!(retire_script_channels(&config_dir).is_empty());
    }

    #[test]
    fn a_recorded_name_with_a_path_is_never_deleted() {
        let (_guard, home) = redirected_home("retire-unsafe");
        let config_dir = home.join("config");
        fs::create_dir_all(&config_dir).unwrap();
        fs::write(home.join("precious.txt"), b"keep").unwrap();
        write_state(&config_dir, r#"{"entries":[{"id":"official","version":"1","file":"../../precious.txt"}]}"#);
        let outcomes = retire_script_channels(&config_dir);
        assert!(outcomes[0].is_err());
        assert!(home.join("precious.txt").exists());
        assert_eq!(load_state(&config_dir).entries.len(), 1);
    }

    #[test]
    fn open_url_refuses_anything_but_web_links() {
        for url in ["file:///etc/passwd", "javascript:alert(1)", "/usr/bin/xterm", "C:\\Windows\\notepad.exe", "::garbage::"] {
            assert!(open_url(url).is_err(), "{url}");
        }
    }

    #[test]
    fn platform_tags_cover_the_released_builds() {
        let tag = platform_tag();
        if cfg!(all(windows, target_arch = "x86_64")) {
            assert_eq!(tag, Some("windows-x86_64"));
        }
        if cfg!(target_os = "macos") {
            assert_eq!(tag, Some("macos-universal"));
        }
    }
}
