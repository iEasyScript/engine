use std::fmt::Write as _;
use std::io;
use std::path::Path;
use std::process::{Command, Output, Stdio};
use std::{env, fs};

use anyhow::{anyhow, bail, Error, Result};

const RTLD_NOW: u32 = 0x2;
const RTLD_DEEPBIND: u32 = 0x8;
const RTLD_GLOBAL: u32 = 0x100;
const RTLD_NODELETE: u32 = 0x1000;
const DLOPEN_FLAGS: u32 = RTLD_NOW | RTLD_DEEPBIND | RTLD_GLOBAL | RTLD_NODELETE;
const PTRACE_SCOPE: &str = "/proc/sys/kernel/yama/ptrace_scope";
const TAIL_LINES: usize = 15;
const NO_DLERROR: &str = "dlopen returned nothing and dlerror gave no reason";
const NO_CALL_REASON: &str = "gdb gave no reason";
const MISSING_GDB: &str = "gdb is needed to load Project X into the game client, but it is not installed. Install it \
    (Debian/Ubuntu: sudo apt install gdb, Fedora: sudo dnf install gdb, Arch: sudo pacman -S gdb), then inject again.";
const ATTACH_ADVICE: &str = "To fix this, install a PolicyKit agent so the password prompt can appear, add a sudoers \
    rule that lets you run gdb without a password (NOPASSWD), or set /proc/sys/kernel/yama/ptrace_scope to 0.";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Rung {
    Direct,
    Pkexec,
    Sudo,
}

impl Rung {
    fn label(self) -> &'static str {
        match self {
            Rung::Direct => "gdb",
            Rung::Pkexec => "pkexec gdb",
            Rung::Sudo => "sudo -n gdb",
        }
    }

    fn command(self) -> Command {
        match self {
            Rung::Direct => Command::new("gdb"),
            Rung::Pkexec => {
                let mut command = Command::new("pkexec");
                command.arg("gdb");
                command
            }
            Rung::Sudo => {
                let mut command = Command::new("sudo");
                command.args(["-n", "gdb"]);
                command
            }
        }
    }
}

#[derive(Debug, PartialEq, Eq)]
pub(super) enum Outcome {
    Loaded,
    LoadFailed(String),
    NotAttached(Option<String>),
}

pub(super) fn inject(pid: u32, library: &Path, java_home: &Path) -> Result<()> {
    if !on_path("gdb") {
        bail!(MISSING_GDB);
    }
    let engine_home = library.parent().unwrap_or(library);
    let script = commands(text(java_home)?, text(engine_home)?, text(library)?);
    let mut refusals = Vec::new();
    for rung in rungs(direct_attach_allowed()) {
        let output = match run(rung, pid, &script) {
            Ok(output) => output,
            Err(e) => {
                refusals.push(spawn_refusal(rung, &e));
                continue;
            }
        };
        let printed = combined(&output);
        match judge(&printed) {
            Outcome::Loaded => return Ok(()),
            Outcome::LoadFailed(reason) => {
                log_tail(rung, &printed);
                bail!("Attached to the game client, but it could not load the engine: {reason}");
            }
            Outcome::NotAttached(reason) => {
                log_tail(rung, &printed);
                refusals.push(refusal(rung, output.status.code(), reason.as_deref()));
            }
        }
    }
    Err(attach_error(&refusals))
}

pub(super) fn rungs(direct_allowed: bool) -> Vec<Rung> {
    let mut rungs = Vec::with_capacity(3);
    if direct_allowed {
        rungs.push(Rung::Direct);
    }
    rungs.extend([Rung::Pkexec, Rung::Sudo]);
    rungs
}

pub(super) fn commands(java_home: &str, engine_home: &str, library: &str) -> Vec<String> {
    vec![
        format!("call (int) setenv({}, {}, 1)", c_string("JAVA_HOME"), c_string(java_home)),
        format!("call (int) setenv({}, {}, 1)", c_string("PROJECTX_HOME_DIR"), c_string(engine_home)),
        format!("call (void *) dlopen({}, {DLOPEN_FLAGS})", c_string(library)),
        "call (char *) dlerror()".to_string(),
        "detach".to_string(),
        "quit".to_string(),
    ]
}

pub(super) fn c_string(value: &str) -> String {
    let mut quoted = String::with_capacity(value.len() + 2);
    quoted.push('"');
    for ch in value.chars() {
        match ch {
            '\\' => quoted.push_str("\\\\"),
            '"' => quoted.push_str("\\\""),
            c if c.is_ascii_control() => {
                let _ = write!(quoted, "\\{:03o}", u32::from(c));
            }
            c => quoted.push(c),
        }
    }
    quoted.push('"');
    quoted
}

pub(super) fn judge(output: &str) -> Outcome {
    let lines: Vec<&str> = non_empty_lines(output).collect();
    let values: Vec<&str> = lines.iter().filter_map(|line| value_of(line)).collect();
    if values.is_empty() {
        return Outcome::NotAttached(attach_failure(&lines));
    }
    match values.iter().position(|value| value.starts_with("(void *)")) {
        Some(at) if !is_null(values[at]) => Outcome::Loaded,
        Some(at) => Outcome::LoadFailed(
            values.get(at + 1).and_then(|value| quoted_text(value)).unwrap_or_else(|| NO_DLERROR.to_string()),
        ),
        None => Outcome::LoadFailed(call_failure(&lines)),
    }
}

pub(super) fn refusal(rung: Rung, exit_code: Option<i32>, reason: Option<&str>) -> String {
    match (rung, exit_code, reason) {
        (Rung::Pkexec, Some(126), _) => "pkexec gdb: the password prompt was dismissed".to_string(),
        (Rung::Pkexec, Some(127), _) => {
            "pkexec gdb: pkexec refused (no PolicyKit agent is running, or the password was wrong)".to_string()
        }
        (_, _, Some(reason)) => format!("{} failed: {reason}", rung.label()),
        (_, _, None) => format!("{} failed with no output", rung.label()),
    }
}

pub(super) fn spawn_refusal(rung: Rung, error: &io::Error) -> String {
    format!("{} could not be run ({error})", rung.label())
}

pub(super) fn attach_error(refusals: &[String]) -> Error {
    anyhow!("Could not attach to the game client: {}. {ATTACH_ADVICE}", refusals.join("; "))
}

fn non_empty_lines(text: &str) -> impl Iterator<Item = &str> {
    text.lines().map(str::trim).filter(|line| !line.is_empty())
}

fn value_of(line: &str) -> Option<&str> {
    let (index, value) = line.strip_prefix('$')?.split_once(" = ")?;
    let numbered = !index.is_empty() && index.bytes().all(|b| b.is_ascii_digit());
    numbered.then_some(value.trim())
}

fn is_null(void_value: &str) -> bool {
    let pointer = void_value.trim_start_matches("(void *)").trim();
    matches!(pointer, "0x0" | "0" | "(nil)")
}

fn quoted_text(value: &str) -> Option<String> {
    let (_, rest) = value.split_once('"')?;
    let mut text = String::new();
    let mut chars = rest.chars();
    while let Some(ch) = chars.next() {
        match ch {
            '"' => return Some(text),
            '\\' => match chars.next()? {
                'n' => text.push('\n'),
                't' => text.push('\t'),
                other => text.push(other),
            },
            other => text.push(other),
        }
    }
    Some(text)
}

fn call_failure(lines: &[&str]) -> String {
    lines
        .iter()
        .rev()
        .find(|line| value_of(line).is_none() && !line.starts_with('['))
        .map_or_else(|| NO_CALL_REASON.to_string(), |line| line.to_string())
}

fn attach_failure(lines: &[&str]) -> Option<String> {
    lines
        .iter()
        .find(|line| line.starts_with("ptrace:"))
        .or_else(|| lines.iter().find(|line| line.contains("Could not attach")))
        .or_else(|| lines.last())
        .map(|line| line.to_string())
}

fn text(path: &Path) -> Result<&str> {
    path.to_str().ok_or_else(|| anyhow!("the path {} contains characters gdb cannot be given", path.display()))
}

fn on_path(program: &str) -> bool {
    env::var_os("PATH").is_some_and(|paths| env::split_paths(&paths).any(|dir| dir.join(program).is_file()))
}

fn direct_attach_allowed() -> bool {
    match fs::read_to_string(PTRACE_SCOPE) {
        Ok(scope) => scope.trim() == "0",
        Err(e) => e.kind() == io::ErrorKind::NotFound,
    }
}

fn run(rung: Rung, pid: u32, script: &[String]) -> io::Result<Output> {
    let mut command = rung.command();
    command.args(["-batch", "-nx", "-p"]).arg(pid.to_string());
    for line in script {
        command.arg("-ex").arg(line);
    }
    command.stdin(Stdio::null()).output()
}

fn combined(output: &Output) -> String {
    let mut printed = String::from_utf8_lossy(&output.stdout).into_owned();
    printed.push('\n');
    printed.push_str(&String::from_utf8_lossy(&output.stderr));
    printed
}

fn log_tail(rung: Rung, printed: &str) {
    let lines: Vec<&str> = non_empty_lines(printed).collect();
    let tail = &lines[lines.len().saturating_sub(TAIL_LINES)..];
    log::warn!("{} output (last {} lines):\n{}", rung.label(), tail.len(), tail.join("\n"));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dlopen_flags_match_the_bootstrap_contract() {
        assert_eq!(DLOPEN_FLAGS, 4362);
    }

    #[test]
    fn a_non_null_handle_is_a_load() {
        let output = "[Thread debugging using libthread_db enabled]\n$1 = 0\n$2 = 0\n$3 = (void *) 0x5581d2a0c2b0\n$4 = 0x0\n[Inferior 1 (process 4242) detached]";
        assert_eq!(judge(output), Outcome::Loaded);
    }

    #[test]
    fn a_null_handle_carries_the_dlerror_text() {
        let output = "$1 = 0\n$2 = 0\n$3 = (void *) 0x0\n$4 = 0x7f00aa \"libSDL2-2.0.so.0: cannot open shared object file: No such file or directory\"";
        assert_eq!(
            judge(output),
            Outcome::LoadFailed("libSDL2-2.0.so.0: cannot open shared object file: No such file or directory".into())
        );
    }

    #[test]
    fn a_null_handle_without_dlerror_has_a_fixed_reason() {
        assert_eq!(judge("$1 = 0\n$2 = 0\n$3 = (void *) 0x0\n$4 = 0x0"), Outcome::LoadFailed(NO_DLERROR.into()));
    }

    #[test]
    fn a_quoted_dlerror_keeps_embedded_quotes() {
        let output = "$3 = (void *) 0x0\n$4 = 0x1 \"bad \\\"name\\\" in C:\\\\x\"";
        assert_eq!(judge(output), Outcome::LoadFailed("bad \"name\" in C:\\x".into()));
    }

    #[test]
    fn a_refused_attach_names_the_ptrace_line() {
        let output = "Attaching to process 4242\nCould not attach to process.  If your uid matches the uid of the target\nptrace: Operation not permitted.\n/tmp/4242: No such file or directory.";
        assert_eq!(judge(output), Outcome::NotAttached(Some("ptrace: Operation not permitted.".into())));
    }

    #[test]
    fn a_refused_attach_falls_back_to_could_not_attach_then_the_last_line() {
        assert_eq!(
            judge("noise\nCould not attach to process.\nmore"),
            Outcome::NotAttached(Some("Could not attach to process.".into()))
        );
        assert_eq!(
            judge("sudo: a password is required\n"),
            Outcome::NotAttached(Some("sudo: a password is required".into()))
        );
    }

    #[test]
    fn empty_output_is_not_attached_without_a_reason() {
        assert_eq!(judge(""), Outcome::NotAttached(None));
        assert_eq!(judge("\n  \n"), Outcome::NotAttached(None));
    }

    #[test]
    fn values_without_a_handle_are_a_failed_call() {
        let output = "$1 = 0\n$2 = 0\nNo symbol \"dlopen\" in current context.\n[Inferior 1 (process 4242) detached]";
        assert_eq!(judge(output), Outcome::LoadFailed("No symbol \"dlopen\" in current context.".into()));
    }

    #[test]
    fn value_lines_need_a_numeric_index() {
        assert_eq!(value_of("$1 = 0"), Some("0"));
        assert_eq!(value_of("$x = (void *) 0x1"), None);
        assert_eq!(value_of("$ = 1"), None);
        assert_eq!(judge("$x = (void *) 0x1234"), Outcome::NotAttached(Some("$x = (void *) 0x1234".into())));
    }

    #[test]
    fn refusals_are_worded_per_rung_and_exit_code() {
        assert_eq!(refusal(Rung::Pkexec, Some(126), None), "pkexec gdb: the password prompt was dismissed");
        assert!(refusal(Rung::Pkexec, Some(127), Some("x")).contains("pkexec refused"));
        assert_eq!(
            refusal(Rung::Sudo, Some(1), Some("sudo: a password is required")),
            "sudo -n gdb failed: sudo: a password is required"
        );
        assert_eq!(refusal(Rung::Direct, Some(1), None), "gdb failed with no output");
        assert_eq!(refusal(Rung::Pkexec, Some(1), Some("why")), "pkexec gdb failed: why");
        let missing = io::Error::new(io::ErrorKind::NotFound, "not found");
        assert_eq!(spawn_refusal(Rung::Pkexec, &missing), "pkexec gdb could not be run (not found)");
    }

    #[test]
    fn the_final_error_joins_every_refusal() {
        let message = attach_error(&["a".into(), "b".into()]).to_string();
        assert!(message.starts_with("Could not attach to the game client: a; b. "), "{message}");
        assert!(message.contains("NOPASSWD") && message.contains("ptrace_scope") && message.contains("PolicyKit"));
    }

    #[test]
    fn the_direct_rung_runs_only_when_allowed() {
        assert_eq!(rungs(true), vec![Rung::Direct, Rung::Pkexec, Rung::Sudo]);
        assert_eq!(rungs(false), vec![Rung::Pkexec, Rung::Sudo]);
    }

    #[test]
    fn strings_are_escaped_for_gdb() {
        assert_eq!(c_string(r#"/home/a "b"\c"#), r#""/home/a \"b\"\\c""#);
        assert_eq!(c_string("line\nbreak"), "\"line\\012break\"");
    }

    #[test]
    fn the_script_sets_the_environment_then_loads_the_library() {
        let script = commands("/opt/jdk \"25\"", "/eng", "/eng/libprojectxbootstrap.so");
        assert_eq!(script[0], r#"call (int) setenv("JAVA_HOME", "/opt/jdk \"25\"", 1)"#);
        assert_eq!(script[1], r#"call (int) setenv("PROJECTX_HOME_DIR", "/eng", 1)"#);
        assert_eq!(script[2], r#"call (void *) dlopen("/eng/libprojectxbootstrap.so", 4362)"#);
        assert_eq!(&script[3..], ["call (char *) dlerror()", "detach", "quit"]);
    }

    #[test]
    fn the_missing_gdb_message_names_each_package_manager() {
        for manager in ["apt", "dnf", "pacman"] {
            assert!(MISSING_GDB.contains(manager));
        }
    }
}
