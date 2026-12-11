use std::collections::HashMap;
use std::env;
use std::fs::{self, File};
use std::io;
use std::iter;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::SystemTime;

use anyhow::{anyhow, bail, Context, Result};
use reqwest::Client;
use sha2::{Digest, Sha256};
use zip::ZipArchive;

use crate::config::{Paths, PluginsConfig};
use crate::download::{self, hex, Fetch, TempFile};
use crate::plugins::{self, Catalog, ReleaseArtifact};

#[cfg(windows)]
pub const BOOTSTRAP_NAME: &str = "projectxbootstrap.dll";
#[cfg(target_os = "macos")]
pub const BOOTSTRAP_NAME: &str = "libprojectxbootstrap.dylib";
#[cfg(not(any(windows, target_os = "macos")))]
pub const BOOTSTRAP_NAME: &str = "libprojectxbootstrap.so";

pub const SUPERVISOR_NAME: &str = "projectx-supervisor.jar";
const SOURCE_TREE_LIBS: [&str; 3] = ["client-plugin-engine", "build", "libs"];
const PXE_MARKER: &str = "projectx/capabilities/script-format-pxe1";
const MEMORY_MARKER: &str = "projectx/capabilities/script-memory-only";
const SUPERSEDED_SUFFIX: &str = ".superseded";
const HOME_ENV: &str = "PROJECTX_HOME_DIR";

struct Layout {
    env_home: Option<PathBuf>,
    source_trees: Vec<PathBuf>,
    installed: PathBuf,
    bundles: Vec<PathBuf>,
}

impl Layout {
    fn discover() -> Result<Layout> {
        Ok(Layout { installed: home_dir()?, ..Layout::discover_without_home() })
    }

    fn discover_without_home() -> Layout {
        Layout {
            env_home: env_home(),
            source_trees: source_trees(),
            installed: home_dir().unwrap_or_default(),
            bundles: bundle_dirs(),
        }
    }

    fn candidates(&self) -> impl Iterator<Item = &PathBuf> {
        self.source_trees.iter().chain(iter::once(&self.installed)).chain(self.bundles.iter())
    }

    fn seeds(&self) -> impl Iterator<Item = &PathBuf> {
        self.bundles.iter().chain(self.source_trees.iter())
    }

    fn ready_made_home(&self) -> Option<PathBuf> {
        self.env_home.clone().or_else(|| self.source_trees.iter().find(|dir| is_complete(dir)).cloned())
    }

    fn bootstrap(&self) -> Option<PathBuf> {
        if let Some(home) = &self.env_home {
            return Some(home.join(BOOTSTRAP_NAME));
        }
        let mut with_bootstrap = self.candidates().filter(|dir| dir.join(BOOTSTRAP_NAME).is_file()).peekable();
        let first = with_bootstrap.peek().map(|dir| (*dir).clone());
        with_bootstrap.find(|dir| installed_engine_jar(dir).is_some()).cloned().or(first).map(|dir| dir.join(BOOTSTRAP_NAME))
    }

    fn seed_named(&self, name: &str) -> Option<PathBuf> {
        self.seeds().map(|dir| dir.join(name)).find(|path| path.is_file())
    }

    fn seed_with_digest(&self, name: &str, sha256: &str) -> Option<PathBuf> {
        self.seeds()
            .map(|dir| dir.join(name))
            .find(|path| file_digest(path).is_some_and(|digest| digest.eq_ignore_ascii_case(sha256.trim())))
    }
}

pub fn home_dir() -> Result<PathBuf> {
    Ok(Paths::new()?.data_dir.join("engine"))
}

fn env_home() -> Option<PathBuf> {
    let home = env::var_os(HOME_ENV).filter(|v| !v.is_empty()).map(PathBuf::from)?;
    home.join(BOOTSTRAP_NAME).is_file().then_some(home)
}

fn libs_under(root: &Path) -> PathBuf {
    SOURCE_TREE_LIBS.iter().fold(root.to_path_buf(), |path, part| path.join(part))
}

fn exe_dir() -> Option<PathBuf> {
    let exe = env::current_exe().ok()?;
    let exe = fs::canonicalize(&exe).unwrap_or(exe);
    exe.parent().map(Path::to_path_buf)
}

fn source_trees() -> Vec<PathBuf> {
    let mut roots: Vec<PathBuf> = env::current_dir().into_iter().collect();
    if let Some(dir) = exe_dir() {
        roots.extend(dir.ancestors().map(Path::to_path_buf));
    }
    let mut trees: Vec<PathBuf> = Vec::new();
    for tree in roots.iter().map(|root| libs_under(root)) {
        if !trees.contains(&tree) {
            trees.push(tree);
        }
    }
    trees
}

fn bundle_dirs() -> Vec<PathBuf> {
    exe_dir().map(|dir| vec![dir.join("engine"), dir]).unwrap_or_default()
}

fn is_complete(dir: &Path) -> bool {
    dir.join(BOOTSTRAP_NAME).is_file() && installed_engine_jar(dir).is_some()
}

pub fn find_bootstrap() -> Option<PathBuf> {
    Layout::discover_without_home().bootstrap()
}

pub fn resolved_home() -> Option<PathBuf> {
    find_bootstrap()?.parent().map(Path::to_path_buf)
}

pub async fn ensure(
    client: &Client,
    cfg: &PluginsConfig,
    progress: &(dyn Fn(String) + Sync),
) -> Result<PathBuf> {
    let layout = Layout::discover()?;
    if let Some(home) = layout.ready_made_home() {
        log::info!("Using the engine in {}", home.display());
        return Ok(home);
    }
    let catalog = match plugins::fetch_catalog(client, cfg).await {
        Ok(catalog) => Some(catalog),
        Err(e) => {
            log::warn!("Could not check the engine release ({e:#}); using what is installed");
            None
        }
    };
    provision(client, catalog.as_ref(), &layout, progress).await?;
    Ok(layout.installed)
}

async fn provision(
    client: &Client,
    catalog: Option<&Catalog>,
    layout: &Layout,
    progress: &(dyn Fn(String) + Sync),
) -> Result<()> {
    fs::create_dir_all(&layout.installed).with_context(|| format!("Failed to create {}", layout.installed.display()))?;
    sweep_superseded(&layout.installed);
    let bootstrap = catalog.zip(plugins::platform_tag()).and_then(|(c, platform)| c.bootstrap_for(platform));
    install_fixed(client, bootstrap, BOOTSTRAP_NAME, layout, progress).await?;
    let supervisor = catalog.and_then(|c| c.supervisor.as_ref());
    install_fixed(client, supervisor, SUPERVISOR_NAME, layout, progress).await?;
    install_engine_jar(client, catalog, &layout.installed, progress).await
}

async fn install_fixed(
    client: &Client,
    entry: Option<&ReleaseArtifact>,
    name: &str,
    layout: &Layout,
    progress: &(dyn Fn(String) + Sync),
) -> Result<()> {
    let target = layout.installed.join(name);
    let Some(entry) = entry.filter(|e| !e.sha256.trim().is_empty()) else {
        return install_from_seed(name, layout);
    };
    if file_digest(&target).is_some_and(|digest| digest.eq_ignore_ascii_case(entry.sha256.trim())) {
        return Ok(());
    }
    if let Some(seed) = layout.seed_with_digest(name, &entry.sha256) {
        return copy_into_place(&seed, &target);
    }
    progress(format!("Updating {name}..."));
    match fetch_fixed(client, entry, name, &layout.installed, progress).await {
        Ok(()) => Ok(()),
        Err(e) if target.is_file() => {
            log::warn!("Could not update {name} ({e:#}); keeping the installed copy");
            Ok(())
        }
        Err(e) => {
            log::warn!("Could not download {name} ({e:#}); looking for a copy beside the launcher");
            install_from_seed(name, layout)
        }
    }
}

async fn fetch_fixed(
    client: &Client,
    entry: &ReleaseArtifact,
    name: &str,
    home: &Path,
    progress: &(dyn Fn(String) + Sync),
) -> Result<()> {
    let fetch = Fetch { url: &entry.url, file: name, sha256: &entry.sha256, label: name, size_hint: entry.size };
    let temp = download::to_temp(client, &fetch, home, progress).await?;
    replace_with(temp.path(), &home.join(name))
}

fn install_from_seed(name: &str, layout: &Layout) -> Result<()> {
    let target = layout.installed.join(name);
    match layout.seed_named(name) {
        Some(seed) if same_bytes(&seed, &target) => Ok(()),
        Some(seed) => copy_into_place(&seed, &target),
        None if target.is_file() => Ok(()),
        None => bail!(
            "{name} was not found beside the launcher or in {}. Install the launcher from a release bundle, \
             or build the engine with ./gradlew :client-plugin-engine:buildNativeBootstrap",
            layout.installed.display()
        ),
    }
}

fn same_bytes(a: &Path, b: &Path) -> bool {
    matches!((fs::read(a), fs::read(b)), (Ok(x), Ok(y)) if x == y)
}

fn copy_into_place(source: &Path, target: &Path) -> Result<()> {
    let dir = target.parent().ok_or_else(|| anyhow!("{} has no folder", target.display()))?;
    let name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let temp = TempFile::beside(dir, &name);
    fs::copy(source, temp.path()).with_context(|| format!("Could not copy {}", source.display()))?;
    replace_with(temp.path(), target)?;
    log::info!("Installed {} from {}", name, source.display());
    Ok(())
}

fn superseded_path(target: &Path) -> PathBuf {
    let name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    target.with_file_name(format!("{name}{SUPERSEDED_SUFFIX}"))
}

fn replace_with(staged: &Path, target: &Path) -> Result<()> {
    let refused = match fs::rename(staged, target) {
        Ok(()) => return Ok(()),
        Err(e) => e,
    };
    if !target.exists() {
        return Err(anyhow!(refused)).with_context(|| format!("Could not put {} in place", target.display()));
    }
    let displaced = superseded_path(target);
    let _ = fs::remove_file(&displaced);
    fs::rename(target, &displaced).map_err(|e| in_use(target, e))?;
    if let Err(e) = fs::rename(staged, target) {
        let _ = fs::rename(&displaced, target);
        return Err(in_use(target, e));
    }
    Ok(())
}

fn in_use(target: &Path, error: io::Error) -> anyhow::Error {
    anyhow!(
        "{} could not be replaced because a running game client is using it. Close the game client and try again ({error})",
        target.display()
    )
}

fn sweep_superseded(dir: &Path) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    for path in entries.flatten().map(|e| e.path()) {
        if path.file_name().is_some_and(|n| n.to_string_lossy().ends_with(SUPERSEDED_SUFFIX)) {
            match fs::remove_file(&path) {
                Ok(()) => log::info!("Removed {}", path.display()),
                Err(e) => log::debug!("{} is still in use: {}", path.display(), e),
            }
        }
    }
}

async fn install_engine_jar(
    client: &Client,
    catalog: Option<&Catalog>,
    home: &Path,
    progress: &(dyn Fn(String) + Sync),
) -> Result<()> {
    let installed = installed_engine_jar(home);
    let Some(catalog) = catalog else {
        return installed.map(|_| ()).ok_or_else(|| anyhow!("Could not reach the release that publishes the engine jar"));
    };
    let Some(entry) = &catalog.engine else {
        if installed.is_some() {
            log::warn!("Release {} publishes no engine jar; keeping the installed one", catalog.release_tag);
            return Ok(());
        }
        bail!("Release {} publishes no engine jar", catalog.release_tag);
    };
    if installed.as_deref().and_then(Path::file_name).is_some_and(|name| name.to_string_lossy() == entry.file) {
        return Ok(());
    }
    if entry.sha256.trim().is_empty() {
        log::warn!("{} has no published checksum; installing it unverified", entry.file);
    }
    download_to(client, entry, home, "engine", progress).await?;
    remove_other_engine_jars(home, &entry.file);
    Ok(())
}

fn remove_other_engine_jars(home: &Path, keep: &str) {
    for name in engine_jar_names(home).into_iter().filter(|name| name != keep) {
        if let Err(e) = fs::remove_file(home.join(&name)) {
            log::warn!("Could not remove the old engine {name}: {e}");
        }
    }
}

fn is_engine_jar(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.ends_with(".jar") && !lower.starts_with("projectx-supervisor")
}

fn engine_jar_names(dir: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(dir) else { return Vec::new() };
    entries
        .flatten()
        .filter(|e| e.file_type().is_ok_and(|t| t.is_file()))
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|name| is_engine_jar(name))
        .collect()
}

fn jar_version(name: &str) -> Option<Vec<u64>> {
    let stem = &name[..name.len().checked_sub(4)?];
    let (_, version) = stem.rsplit_once('-')?;
    version.split('.').map(|part| part.parse::<u64>().ok()).collect()
}

pub fn installed_engine_jar(dir: &Path) -> Option<PathBuf> {
    engine_jar_names(dir)
        .into_iter()
        .max_by(|a, b| jar_version(a).cmp(&jar_version(b)).then_with(|| a.cmp(b)))
        .map(|name| dir.join(name))
}

pub fn engine_reads_encrypted_scripts() -> bool {
    current_engine_lists(PXE_MARKER)
}

pub fn engine_keeps_scripts_in_memory() -> bool {
    current_engine_lists(MEMORY_MARKER)
}

fn current_engine_lists(marker: &'static str) -> bool {
    match resolved_home().and_then(|home| installed_engine_jar(&home)) {
        Some(jar) => jar_lists_cached(&jar, marker),
        None => true,
    }
}

type ProbeKey = (PathBuf, &'static str);
type ProbeStamp = (u64, Option<SystemTime>);

fn jar_lists_cached(jar: &Path, marker: &'static str) -> bool {
    static PROBES: Mutex<Option<HashMap<ProbeKey, (ProbeStamp, bool)>>> = Mutex::new(None);
    let stamp = fs::metadata(jar).map(|m| (m.len(), m.modified().ok())).unwrap_or((0, None));
    let key = (jar.to_path_buf(), marker);
    let mut probes = PROBES.lock().unwrap_or_else(|e| e.into_inner());
    let probes = probes.get_or_insert_with(HashMap::new);
    if let Some((cached_stamp, answer)) = probes.get(&key) {
        if *cached_stamp == stamp {
            return *answer;
        }
    }
    let answer = jar_lists(jar, marker);
    probes.insert(key, (stamp, answer));
    answer
}

fn jar_lists(jar: &Path, marker: &str) -> bool {
    let archive = File::open(jar).ok().and_then(|file| ZipArchive::new(file).ok());
    match archive {
        Some(archive) => archive.file_names().any(|name| name.is_ok_and(|name| name == marker)),
        None => fs::read(jar).is_ok_and(|bytes| bytes.windows(marker.len()).any(|w| w == marker.as_bytes())),
    }
}

fn file_digest(path: &Path) -> Option<String> {
    fs::read(path).ok().map(|bytes| hex(&Sha256::digest(&bytes)))
}

pub(crate) async fn download_to(
    client: &Client,
    artifact: &ReleaseArtifact,
    dir: &Path,
    label: &str,
    progress: &(dyn Fn(String) + Sync),
) -> Result<PathBuf> {
    if artifact.file.is_empty() || artifact.file.contains(['/', '\\']) || artifact.file.starts_with('.') {
        bail!("refusing to download {:?}: it is not a plain file name", artifact.file);
    }
    fs::create_dir_all(dir).with_context(|| format!("Failed to create {}", dir.display()))?;
    let target = dir.join(&artifact.file);
    let fetch = Fetch {
        url: &artifact.url,
        file: &artifact.file,
        sha256: &artifact.sha256,
        label,
        size_hint: artifact.size,
    };
    let temp = download::to_temp(client, &fetch, dir, progress).await?;
    temp.persist(&target).with_context(|| format!("Could not put {} in place", target.display()))?;
    Ok(target)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{closed_port, scratch_dir, serve, Reply};
    use std::io::Write;
    use std::thread;
    use std::time::Duration;
    use zip::write::SimpleFileOptions;
    use zip::{CompressionMethod, ZipWriter};

    fn jar_with(path: &Path, entries: &[(&str, &[u8])], large: bool) {
        let mut zip = ZipWriter::new(fs::File::create(path).unwrap());
        let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored).large_file(large);
        for (name, data) in entries {
            zip.start_file(*name, options).unwrap();
            zip.write_all(data).unwrap();
        }
        zip.finish().unwrap();
    }

    fn layout(root: &Path) -> Layout {
        Layout {
            env_home: None,
            source_trees: vec![root.join("tree")],
            installed: root.join("home"),
            bundles: vec![root.join("bundle")],
        }
    }

    fn put(dir: &Path, name: &str, bytes: &[u8]) {
        fs::create_dir_all(dir).unwrap();
        fs::write(dir.join(name), bytes).unwrap();
    }

    fn artifact(url: String, file: &str, bytes: &[u8]) -> ReleaseArtifact {
        ReleaseArtifact {
            file: file.into(),
            version: String::new(),
            url,
            sha256: plugins::hex_digest(bytes),
            size: bytes.len() as u64,
            platform: plugins::platform_tag().unwrap_or("any").into(),
        }
    }

    fn catalog(engine: Option<ReleaseArtifact>, bootstrap: Option<ReleaseArtifact>, supervisor: Option<ReleaseArtifact>) -> Catalog {
        Catalog {
            release_tag: "v9.0.0".into(),
            launcher: Vec::new(),
            engine,
            supervisor,
            bootstrap: bootstrap.into_iter().collect(),
            navpath: Vec::new(),
            navpath_map: None,
            fetched_at: SystemTime::now(),
        }
    }

    #[test]
    fn markers_count_only_in_the_central_directory() {
        let dir = scratch_dir("engine-markers");
        for large in [false, true] {
            let listed = dir.join(format!("listed-{large}.jar"));
            jar_with(&listed, &[(PXE_MARKER, b""), ("a.class", b"x")], large);
            assert!(jar_lists(&listed, PXE_MARKER), "zip64 {large}");
            assert!(!jar_lists(&listed, MEMORY_MARKER));
        }
        let content_only = dir.join("content.jar");
        jar_with(&content_only, &[("notes.txt", PXE_MARKER.as_bytes())], false);
        assert!(!jar_lists(&content_only, PXE_MARKER));
        assert!(!PXE_MARKER.contains(MEMORY_MARKER));
    }

    #[test]
    fn the_probe_cache_follows_the_jar_on_disk() {
        let dir = scratch_dir("engine-probe-cache");
        let jar = dir.join("projectx-engine-1.0.0.jar");
        jar_with(&jar, &[("a.class", b"x")], false);
        assert!(!jar_lists_cached(&jar, PXE_MARKER));
        thread::sleep(Duration::from_millis(20));
        jar_with(&jar, &[(PXE_MARKER, b""), ("a.class", b"xy")], false);
        assert!(jar_lists_cached(&jar, PXE_MARKER));
    }

    #[test]
    fn the_engine_jar_is_the_newest_published_version() {
        let dir = scratch_dir("engine-pick");
        put(&dir, SUPERVISOR_NAME, b"s");
        put(&dir, BOOTSTRAP_NAME, b"b");
        assert_eq!(installed_engine_jar(&dir), None);
        put(&dir, "projectx-engine-1.0.9.jar", &vec![0u8; 4096]);
        put(&dir, "projectx-engine-1.0.34.jar", b"small");
        put(&dir, "engine.jar", &vec![0u8; 8192]);
        put(&dir, ".projectx-engine-2.0.0.jar.1.0.part", b"partial");
        put(&dir, "projectx-engine-3.0.0.jar.superseded", b"old");
        assert_eq!(installed_engine_jar(&dir).unwrap().file_name().unwrap(), "projectx-engine-1.0.34.jar");
    }

    #[test]
    fn a_complete_folder_beats_a_bootstrap_only_one_and_a_tree_beats_the_home() {
        let root = scratch_dir("engine-find");
        let layout = layout(&root);
        assert_eq!(layout.bootstrap(), None);
        put(&root.join("tree"), BOOTSTRAP_NAME, b"b");
        put(&root.join("home"), BOOTSTRAP_NAME, b"b");
        put(&root.join("home"), "projectx-engine-1.0.0.jar", b"j");
        assert_eq!(layout.bootstrap(), Some(root.join("home").join(BOOTSTRAP_NAME)));
        put(&root.join("tree"), "projectx-engine-0.1.0.jar", b"j");
        assert_eq!(layout.bootstrap(), Some(root.join("tree").join(BOOTSTRAP_NAME)));
        assert_eq!(layout.ready_made_home(), Some(root.join("tree")));

        let env = Layout { env_home: Some(root.join("env")), ..super::tests::layout(&root) };
        assert_eq!(env.bootstrap(), Some(root.join("env").join(BOOTSTRAP_NAME)));
        assert_eq!(env.ready_made_home(), Some(root.join("env")));
    }

    #[test]
    fn a_bootstrap_only_folder_is_used_when_nothing_is_complete() {
        let root = scratch_dir("engine-find-partial");
        put(&root.join("bundle"), BOOTSTRAP_NAME, b"b");
        assert_eq!(layout(&root).bootstrap(), Some(root.join("bundle").join(BOOTSTRAP_NAME)));
        assert_eq!(layout(&root).ready_made_home(), None);
    }

    #[test]
    fn replacing_a_file_writes_the_new_bytes_and_sweeps_leftovers() {
        let dir = scratch_dir("engine-replace");
        put(&dir, BOOTSTRAP_NAME, b"old");
        put(&dir, "staged", b"new");
        replace_with(&dir.join("staged"), &dir.join(BOOTSTRAP_NAME)).unwrap();
        assert_eq!(fs::read(dir.join(BOOTSTRAP_NAME)).unwrap(), b"new");
        put(&dir, "projectx-engine-5.0.0.jar.superseded", b"displaced");
        assert_eq!(installed_engine_jar(&dir), None);
        sweep_superseded(&dir);
        assert!(!dir.join("projectx-engine-5.0.0.jar.superseded").exists());
        assert!(dir.join(BOOTSTRAP_NAME).exists());
    }

    #[tokio::test]
    async fn matching_installed_bytes_need_nothing_and_stale_bytes_survive_an_outage() {
        let root = scratch_dir("engine-fixed-offline");
        let layout = layout(&root);
        put(&layout.installed, SUPERVISOR_NAME, b"current");
        let unreachable = format!("http://127.0.0.1:{}/s", closed_port());
        let entry = artifact(unreachable.clone(), SUPERVISOR_NAME, b"current");
        install_fixed(&Client::new(), Some(&entry), SUPERVISOR_NAME, &layout, &|_| {}).await.unwrap();
        let newer = artifact(unreachable, SUPERVISOR_NAME, b"newer");
        install_fixed(&Client::new(), Some(&newer), SUPERVISOR_NAME, &layout, &|_| {}).await.unwrap();
        assert_eq!(fs::read(layout.installed.join(SUPERVISOR_NAME)).unwrap(), b"current");
    }

    #[tokio::test]
    async fn a_matching_bundled_copy_installs_without_the_network() {
        let root = scratch_dir("engine-fixed-seed");
        let layout = layout(&root);
        fs::create_dir_all(&layout.installed).unwrap();
        put(&root.join("bundle"), BOOTSTRAP_NAME, b"bundled");
        let server = serve(|_| Reply::status(500, ""));
        let entry = artifact(server.url("/b"), BOOTSTRAP_NAME, b"bundled");
        install_fixed(&Client::new(), Some(&entry), BOOTSTRAP_NAME, &layout, &|_| {}).await.unwrap();
        assert_eq!(fs::read(layout.installed.join(BOOTSTRAP_NAME)).unwrap(), b"bundled");
        assert!(server.hits().is_empty());
    }

    #[tokio::test]
    async fn a_failed_download_falls_back_to_the_bundle_and_nothing_anywhere_explains_itself() {
        let root = scratch_dir("engine-fixed-fallback");
        let layout = layout(&root);
        fs::create_dir_all(&layout.installed).unwrap();
        put(&root.join("bundle"), BOOTSTRAP_NAME, b"older bundle");
        let unreachable = format!("http://127.0.0.1:{}/b", closed_port());
        let entry = artifact(unreachable, BOOTSTRAP_NAME, b"release");
        install_fixed(&Client::new(), Some(&entry), BOOTSTRAP_NAME, &layout, &|_| {}).await.unwrap();
        assert_eq!(fs::read(layout.installed.join(BOOTSTRAP_NAME)).unwrap(), b"older bundle");

        let error = install_fixed(&Client::new(), None, SUPERVISOR_NAME, &layout, &|_| {}).await.unwrap_err();
        assert!(error.to_string().contains("buildNativeBootstrap"), "{error}");
    }

    #[tokio::test]
    async fn a_released_fixed_file_is_downloaded_verified_and_installed() {
        let root = scratch_dir("engine-fixed-download");
        let layout = layout(&root);
        put(&layout.installed, SUPERVISOR_NAME, b"stale");
        let server = serve(|_| Reply::ok(b"fresh supervisor".to_vec()));
        let entry = artifact(server.url("/s"), SUPERVISOR_NAME, b"fresh supervisor");
        let lines = Mutex::new(Vec::new());
        install_fixed(&Client::new(), Some(&entry), SUPERVISOR_NAME, &layout, &|l| lines.lock().unwrap().push(l))
            .await
            .unwrap();
        assert_eq!(fs::read(layout.installed.join(SUPERVISOR_NAME)).unwrap(), b"fresh supervisor");
        assert_eq!(lines.lock().unwrap()[0], format!("Updating {SUPERVISOR_NAME}..."));
        let names: Vec<_> = fs::read_dir(&layout.installed).unwrap().map(|e| e.unwrap().file_name()).collect();
        assert_eq!(names.len(), 1);
    }

    #[tokio::test]
    async fn the_engine_jar_downloads_only_when_its_name_changes() {
        let root = scratch_dir("engine-jar");
        let home = root.join("home");
        put(&home, "projectx-engine-1.0.0.jar", b"old");
        let unreachable = format!("http://127.0.0.1:{}/e", closed_port());
        let same = catalog(Some(artifact(unreachable, "projectx-engine-1.0.0.jar", b"x")), None, None);
        install_engine_jar(&Client::new(), Some(&same), &home, &|_| {}).await.unwrap();

        let server = serve(|_| Reply::ok(b"new engine".to_vec()));
        let newer = catalog(Some(artifact(server.url("/e"), "projectx-engine-0.9.0.jar", b"new engine")), None, None);
        install_engine_jar(&Client::new(), Some(&newer), &home, &|_| {}).await.unwrap();
        assert_eq!(engine_jar_names(&home), vec!["projectx-engine-0.9.0.jar"]);

        let tampered = catalog(Some(artifact(server.url("/e"), "projectx-engine-2.0.0.jar", b"other bytes")), None, None);
        assert!(install_engine_jar(&Client::new(), Some(&tampered), &home, &|_| {}).await.is_err());
        assert!(!home.join("projectx-engine-2.0.0.jar").exists());
        assert_eq!(fs::read_dir(&home).unwrap().count(), 1);
    }

    #[tokio::test]
    async fn without_a_release_the_engine_jar_must_already_be_installed() {
        let root = scratch_dir("engine-jar-offline");
        let home = root.join("home");
        fs::create_dir_all(&home).unwrap();
        let error = install_engine_jar(&Client::new(), None, &home, &|_| {}).await.unwrap_err();
        assert!(error.to_string().contains("Could not reach the release"));
        let empty = catalog(None, None, None);
        assert!(install_engine_jar(&Client::new(), Some(&empty), &home, &|_| {}).await.is_err());
        put(&home, "projectx-engine-1.0.0.jar", b"j");
        install_engine_jar(&Client::new(), None, &home, &|_| {}).await.unwrap();
        install_engine_jar(&Client::new(), Some(&empty), &home, &|_| {}).await.unwrap();
    }

    #[tokio::test]
    async fn download_to_refuses_names_that_leave_the_folder() {
        let dir = scratch_dir("engine-download-name");
        let bad = ReleaseArtifact {
            file: "../evil.jar".into(),
            version: String::new(),
            url: "http://127.0.0.1:1/x".into(),
            sha256: String::new(),
            size: 0,
            platform: String::new(),
        };
        assert!(download_to(&Client::new(), &bad, &dir, "x", &|_| {}).await.is_err());
    }

    #[test]
    fn versions_compare_numerically() {
        assert!(jar_version("projectx-engine-1.0.34.jar") > jar_version("projectx-engine-1.0.9.jar"));
        assert_eq!(jar_version("engine.jar"), None);
        assert!(jar_version("projectx-engine-0.0.1.jar") > jar_version("engine.jar"));
    }
}
