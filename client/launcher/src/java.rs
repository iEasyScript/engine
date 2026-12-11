use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
#[cfg(not(windows))]
use std::sync::OnceLock;
#[cfg(not(windows))]
use std::thread;
#[cfg(not(windows))]
use std::time::{Duration, Instant};

const MINIMUM_FEATURE: u32 = 25;
const HOME_ROOTS: [&str; 4] = [".sdkman/candidates/java", ".jdks", ".gradle/jdks", ".asdf/installs/java"];
#[cfg(target_os = "macos")]
const SYSTEM_ROOTS: [&str; 1] = ["/Library/Java/JavaVirtualMachines"];
#[cfg(not(any(windows, target_os = "macos")))]
const SYSTEM_ROOTS: [&str; 5] = ["/usr/lib/jvm", "/usr/lib64/jvm", "/usr/java", "/opt/java", "/opt/jdk"];
#[cfg(any(windows, test))]
const WINDOWS_BASES: [&str; 3] = ["ProgramFiles", "ProgramW6432", "LOCALAPPDATA"];
#[cfg(any(windows, test))]
const WINDOWS_VENDORS: [&str; 9] = [
    "Java",
    "Eclipse Adoptium",
    "Microsoft",
    "Zulu",
    "Amazon Corretto",
    "BellSoft",
    "SapMachine",
    "Semeru",
    "Programs/Eclipse Adoptium",
];
#[cfg(not(windows))]
const SHELL_PROBE_TIMEOUT: Duration = Duration::from_secs(5);
#[cfg(not(windows))]
const START_MARK: &str = "__PROJECTX_JAVA_HOME_START__";
#[cfg(not(windows))]
const END_MARK: &str = "__PROJECTX_JAVA_HOME_END__";

#[cfg(windows)]
const JAVA_EXE: &str = "java.exe";
#[cfg(not(windows))]
const JAVA_EXE: &str = "java";

pub fn resolve_home() -> Option<PathBuf> {
    let from_env = env::var("JAVA_HOME").ok().map(|v| v.trim().to_string()).filter(|v| !v.is_empty());
    from_env
        .map(PathBuf::from)
        .filter(|home| usable(home))
        .or_else(login_shell_home)
        .or_else(path_home)
        .or_else(newest_installed)
        .map(|home| ordinary_path(&home))
}

pub fn searched_locations() -> String {
    let roots: Vec<String> = install_roots().iter().map(|p| p.display().to_string()).collect();
    format!("JAVA_HOME, the login shell environment, `java` on PATH, and {}", roots.join(", "))
}

fn usable(home: &Path) -> bool {
    match feature_version_of(home) {
        Some(feature) if feature >= MINIMUM_FEATURE => true,
        Some(feature) => {
            log::warn!("Ignoring Java {} at {}: Project X needs Java {} or newer", feature, home.display(), MINIMUM_FEATURE);
            false
        }
        None => false,
    }
}

fn feature_version_of(home: &Path) -> Option<u32> {
    let java = home.join("bin").join(JAVA_EXE);
    if !java.is_file() {
        return None;
    }
    release_version(home).or_else(|| reported_version(&java)).as_deref().and_then(feature_version)
}

fn release_version(home: &Path) -> Option<String> {
    let text = fs::read_to_string(home.join("release")).ok()?;
    text.lines()
        .find_map(|line| line.trim().strip_prefix("JAVA_VERSION="))
        .map(|value| value.trim().trim_matches('"').to_string())
}

fn reported_version(java: &Path) -> Option<String> {
    let mut command = Command::new(java);
    command.arg("-version").stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::piped());
    hide_console(&mut command);
    let output = command.output().ok()?;
    let stderr = String::from_utf8_lossy(&output.stderr);
    let start = stderr.find('"')? + 1;
    let length = stderr[start..].find('"')?;
    Some(stderr[start..start + length].to_string())
}

#[cfg(windows)]
fn hide_console(command: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    command.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(windows))]
fn hide_console(_command: &mut Command) {}

fn feature_version(version: &str) -> Option<u32> {
    let mut numbers = version
        .split(|c: char| !c.is_ascii_digit())
        .filter(|part| !part.is_empty())
        .map(|part| part.parse::<u32>().ok());
    let first = numbers.next()??;
    if first == 1 {
        return numbers.next().flatten();
    }
    version.starts_with(|c: char| c.is_ascii_digit()).then_some(first)
}

#[cfg(windows)]
fn login_shell_home() -> Option<PathBuf> {
    None
}

#[cfg(not(windows))]
fn login_shell_home() -> Option<PathBuf> {
    static PROBED: OnceLock<Option<String>> = OnceLock::new();
    PROBED
        .get_or_init(probe_login_shell)
        .clone()
        .map(PathBuf::from)
        .filter(|home| usable(home))
}

#[cfg(not(windows))]
fn probe_login_shell() -> Option<String> {
    let shell = env::var("SHELL").ok().filter(|s| !s.is_empty()).unwrap_or_else(|| "/bin/sh".into());
    let script = format!("printf '%s%s%s' '{START_MARK}' \"$JAVA_HOME\" '{END_MARK}'");
    [vec!["-l", "-i", "-c"], vec!["-l", "-c"]]
        .iter()
        .find_map(|flags| run_with_deadline(&shell, flags, &script).and_then(|out| between_marks(&out)))
}

#[cfg(not(windows))]
fn run_with_deadline(shell: &str, flags: &[&str], script: &str) -> Option<String> {
    use std::io::Read;
    let mut child = Command::new(shell)
        .args(flags)
        .arg(script)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    let deadline = Instant::now() + SHELL_PROBE_TIMEOUT;
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(50)),
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                log::warn!("The login shell {shell} did not answer within {} s", SHELL_PROBE_TIMEOUT.as_secs());
                return None;
            }
        }
    }
    let mut output = String::new();
    child.stdout.take()?.read_to_string(&mut output).ok()?;
    Some(output)
}

#[cfg(not(windows))]
fn between_marks(output: &str) -> Option<String> {
    let start = output.find(START_MARK)? + START_MARK.len();
    let length = output[start..].find(END_MARK)?;
    Some(output[start..start + length].trim().to_string()).filter(|v| !v.is_empty())
}

fn path_home() -> Option<PathBuf> {
    let path = env::var_os("PATH")?;
    env::split_paths(&path)
        .map(|dir| dir.join(JAVA_EXE))
        .find(|java| java.is_file())
        .and_then(|java| fs::canonicalize(&java).ok())
        .and_then(|real| real.parent()?.parent().map(Path::to_path_buf))
        .filter(|home| usable(home))
}

fn newest_installed() -> Option<PathBuf> {
    newest_in(&install_roots())
}

fn newest_in(roots: &[PathBuf]) -> Option<PathBuf> {
    roots
        .iter()
        .filter_map(|root| fs::read_dir(root).ok())
        .flat_map(|entries| entries.flatten().map(|e| e.path()))
        .flat_map(|entry| [entry.join("Contents").join("Home"), entry])
        .filter_map(|home| feature_version_of(&home).filter(|f| *f >= MINIMUM_FEATURE).map(|f| (f, home)))
        .max_by_key(|(feature, _)| *feature)
        .map(|(_, home)| home)
}

fn user_home() -> Option<PathBuf> {
    let variable = if cfg!(windows) { "USERPROFILE" } else { "HOME" };
    env::var_os(variable).map(PathBuf::from).filter(|home| home.is_dir())
}

fn install_roots() -> Vec<PathBuf> {
    let mut roots: Vec<PathBuf> = Vec::new();
    if let Some(home) = user_home() {
        roots.extend(HOME_ROOTS.iter().map(|relative| join_relative(&home, relative)));
    }
    roots.extend(platform_roots());
    let mut unique = Vec::new();
    for root in roots {
        if !unique.contains(&root) {
            unique.push(root);
        }
    }
    unique
}

fn join_relative(base: &Path, relative: &str) -> PathBuf {
    relative.split('/').fold(base.to_path_buf(), |path, part| path.join(part))
}

#[cfg(windows)]
fn platform_roots() -> Vec<PathBuf> {
    WINDOWS_BASES
        .iter()
        .filter_map(|variable| env::var_os(variable).map(PathBuf::from))
        .flat_map(|base| WINDOWS_VENDORS.iter().map(move |vendor| join_relative(&base, vendor)))
        .collect()
}

#[cfg(target_os = "macos")]
fn platform_roots() -> Vec<PathBuf> {
    let mut roots: Vec<PathBuf> = user_home().map(|home| home.join("Library/Java/JavaVirtualMachines")).into_iter().collect();
    roots.extend(SYSTEM_ROOTS.iter().map(PathBuf::from));
    roots
}

#[cfg(not(any(windows, target_os = "macos")))]
fn platform_roots() -> Vec<PathBuf> {
    SYSTEM_ROOTS.iter().map(PathBuf::from).collect()
}

fn ordinary_path(path: &Path) -> PathBuf {
    let text = path.to_string_lossy();
    if let Some(rest) = text.strip_prefix(r"\\?\UNC\") {
        return PathBuf::from(format!(r"\\{rest}"));
    }
    match text.strip_prefix(r"\\?\") {
        Some(rest) => PathBuf::from(rest),
        None => path.to_path_buf(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;

    fn fake_jdk(root: &Path, name: &str, version: Option<&str>) -> PathBuf {
        let home = root.join(name);
        fs::create_dir_all(home.join("bin")).unwrap();
        fs::write(home.join("bin").join(JAVA_EXE), b"").unwrap();
        if let Some(version) = version {
            fs::write(home.join("release"), format!("IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"{version}\"\n")).unwrap();
        }
        home
    }

    #[test]
    fn modern_and_legacy_versions_parse() {
        assert_eq!(feature_version("25"), Some(25));
        assert_eq!(feature_version("25.0.2"), Some(25));
        assert_eq!(feature_version("21.0.5+11"), Some(21));
        assert_eq!(feature_version("17-ea"), Some(17));
        assert_eq!(feature_version("1.8.0_402"), Some(8));
        assert_eq!(feature_version(""), None);
        assert_eq!(feature_version("abc"), None);
    }

    #[test]
    fn release_files_decide_which_jdks_qualify() {
        let root = scratch_dir("java-release");
        for (name, version) in [("a", "25.0.4"), ("b", "26.0.1"), ("c", "27.0.1"), ("d", "27-ea")] {
            assert!(usable(&fake_jdk(&root, name, Some(version))), "{version}");
        }
        assert_eq!(feature_version_of(&fake_jdk(&root, "old", Some("1.8.0_402"))), Some(8));
        assert!(!usable(&root.join("old")));
        fs::create_dir_all(root.join("nobin")).unwrap();
        assert!(!usable(&root.join("nobin")));
    }

    #[test]
    fn scanning_picks_the_newest_qualifying_jdk_including_mac_bundles() {
        let root = scratch_dir("java-scan");
        fake_jdk(&root, "jdk-25", Some("25.0.1"));
        fake_jdk(&root, "jdk-21", Some("21.0.3"));
        let bundle = root.join("jdk-27.jdk");
        fake_jdk(&bundle.join("Contents"), "Home", Some("27.0.1"));
        assert_eq!(newest_in(&[root.clone()]), Some(bundle.join("Contents").join("Home")));
        fs::remove_dir_all(&bundle).unwrap();
        assert_eq!(newest_in(&[root.clone()]), Some(root.join("jdk-25")));
        fs::remove_dir_all(root.join("jdk-25")).unwrap();
        assert_eq!(newest_in(&[root]), None);
    }

    #[test]
    fn verbatim_windows_paths_become_ordinary() {
        assert_eq!(ordinary_path(Path::new(r"\\?\C:\Java\jdk-25")), PathBuf::from(r"C:\Java\jdk-25"));
        assert_eq!(ordinary_path(Path::new(r"\\?\UNC\server\share\jdk")), PathBuf::from(r"\\server\share\jdk"));
        assert_eq!(ordinary_path(Path::new("/usr/lib/jvm/jdk-25")), PathBuf::from("/usr/lib/jvm/jdk-25"));
    }

    #[test]
    fn the_install_roots_match_the_bootstraps_own_search() {
        let posix = include_str!("../../../client-plugin-engine/native-bootstrap/platform/posix.cpp");
        let win32 = include_str!("../../../client-plugin-engine/native-bootstrap/platform/win32.cpp");
        let listed = |source: &str, root: &str| {
            let escaped = root.replace('/', "\\\\");
            source.contains(&format!("\"{root}\"")) || source.contains(&format!("\"{escaped}\""))
        };
        let linux = ["/usr/lib/jvm", "/usr/lib64/jvm", "/usr/java", "/opt/java", "/opt/jdk"];
        for root in HOME_ROOTS.iter().chain(linux.iter()) {
            assert!(listed(posix, root), "posix.cpp does not search {root}");
        }
        for root in HOME_ROOTS.iter().chain(WINDOWS_VENDORS.iter()).chain(WINDOWS_BASES.iter()).chain(["USERPROFILE"].iter()) {
            assert!(listed(win32, root), "win32.cpp does not search {root}");
        }
    }

    #[cfg(unix)]
    #[test]
    fn a_jdk_without_a_release_file_is_asked_its_version() {
        use std::os::unix::fs::PermissionsExt;
        let root = scratch_dir("java-ask");
        let home = fake_jdk(&root, "jdk", None);
        let java = home.join("bin").join(JAVA_EXE);
        fs::write(&java, "#!/bin/sh\necho 'openjdk version \"26.0.1\" 2026-01-20' >&2\n").unwrap();
        fs::set_permissions(&java, fs::Permissions::from_mode(0o755)).unwrap();
        assert_eq!(feature_version_of(&home), Some(26));
    }

    #[cfg(unix)]
    #[test]
    fn a_hanging_shell_is_abandoned() {
        let started = Instant::now();
        assert_eq!(run_with_deadline("/bin/sh", &["-c"], "sleep 30"), None);
        assert!(started.elapsed() < Duration::from_secs(10));
        assert_eq!(between_marks(&format!("noise{START_MARK}/opt/jdk{END_MARK}more")).as_deref(), Some("/opt/jdk"));
    }

    #[test]
    #[ignore]
    fn resolves_a_jdk_on_this_machine() {
        println!("{:?}", resolve_home());
        println!("{}", searched_locations());
    }
}
