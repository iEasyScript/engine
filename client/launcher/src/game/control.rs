use std::collections::BTreeMap;
use std::env;
use std::mem;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use anyhow::{bail, Result};
use serde::Serialize;

use super::inject::{self, env_seconds};
use crate::plugins;

#[cfg(any(unix, windows))]
use std::io::{self, BufRead, BufReader, ErrorKind, Write};
#[cfg(unix)]
use std::os::unix::net::UnixStream;

#[cfg(any(unix, windows))]
use anyhow::{anyhow, Context, Error};
#[cfg(windows)]
use uds_windows::UnixStream;

#[cfg(any(target_os = "linux", windows))]
use super::inject::poll_until;

mod forensics;

const NOT_INJECTED: &str = "not-injected";
const STARTING: &str = "starting";
#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
const ACTIVE: &str = "active";
const ERROR: &str = "error";
const LOADING: &str = "loading";
const IO_TIMEOUT: Duration = Duration::from_secs(5);
const LIFECYCLE_TIMEOUT: Duration = Duration::from_secs(60);
const LIFECYCLE_COMMANDS: [&str; 3] = ["INJECT", "UNINJECT", "REINJECT"];
const ENGINE_BUSY: &str = "the engine is busy or not responding; try again in a moment";
const GRACE_WINDOW: Duration = Duration::from_secs(60);
const UNREACHABLE_LOG_LINES: usize = 20;
const DEFAULT_USER: &str = "user";
#[cfg(windows)]
const USER_VARIABLES: &[&str] = &["USERNAME"];
#[cfg(not(windows))]
const USER_VARIABLES: &[&str] = &["USER", "LOGNAME"];
#[cfg(any(target_os = "linux", windows))]
const START_POLL: Duration = Duration::from_millis(500);
#[cfg(any(target_os = "linux", windows))]
const STDERR_TAIL_LINES: usize = 15;

#[derive(Debug, Clone, Serialize)]
pub struct ClientStatus {
    pub pid: u32,
    pub state: String,
    pub version: Option<String>,
    pub reloads: u32,
    pub detail: Option<String>,
}

impl ClientStatus {
    fn bare(pid: u32, state: &str) -> ClientStatus {
        ClientStatus { pid, state: state.to_string(), version: None, reloads: 0, detail: None }
    }

    fn failed(pid: u32, detail: Option<String>) -> ClientStatus {
        ClientStatus { detail, ..ClientStatus::bare(pid, ERROR) }
    }
}

struct Tracked {
    first_mapped: Instant,
    log_shown: bool,
}

static TRACKED: Mutex<BTreeMap<u32, Tracked>> = Mutex::new(BTreeMap::new());
static EXIT_REPORTS: Mutex<Vec<(u32, String)>> = Mutex::new(Vec::new());

pub fn socket_path(pid: u32) -> PathBuf {
    socket_path_from(&|name| env::var(name).ok(), &jvm_temp_dir(), pid)
}

#[cfg(any(unix, windows))]
pub fn send_command(pid: u32, cmd: &str) -> Result<String> {
    exchange(&socket_path(pid), cmd)
}

#[cfg(not(any(unix, windows)))]
pub fn send_command(_pid: u32, _cmd: &str) -> Result<String> {
    bail!("control socket is not supported on this platform")
}

pub fn discover_clients() -> Vec<ClientStatus> {
    let live = inject::client_pids();
    let mut statuses: Vec<ClientStatus> = live.iter().map(|&pid| classify(pid)).collect();
    statuses.sort_by_key(|status| status.pid);
    collect_exit_reports(&live);
    statuses
}

pub fn take_exit_reports() -> Vec<(u32, String)> {
    mem::take(&mut *lock(&EXIT_REPORTS))
}

pub fn any_client_running() -> bool {
    !inject::client_pids().is_empty()
}

pub fn inject_pid(pid: u32) -> Result<()> {
    inject::inject_into_pid(pid)
}

pub fn is_injected(pid: u32) -> bool {
    inject::bootstrap_mapped(pid)
}

#[cfg(any(target_os = "linux", windows))]
pub fn report_engine_start(pid: u32) {
    note_mapped(pid);
    let grace = grace_window();
    match poll_until(grace, START_POLL, || start_outcome(pid)) {
        Some(StartOutcome::Running) => log::info!("The engine is running in pid {pid}"),
        Some(StartOutcome::SupervisorError(detail)) => {
            let reason = detail.as_deref().unwrap_or("the supervisor gave no reason");
            log::error!("The engine in pid {pid} failed to start: {reason}");
            log_stderr_tail(pid);
        }
        Some(StartOutcome::BootstrapFailed(reason)) => {
            log::error!("The engine in pid {pid} could not start: {reason}");
            log_stderr_tail(pid);
        }
        Some(StartOutcome::Dropped) => {
            log::warn!("pid {pid} exited or dropped the engine library before the engine started")
        }
        None => {
            log::warn!("The engine in pid {pid} has not answered after {} s", grace.as_secs());
            log_bootstrap_tail(pid);
            log_stderr_tail(pid);
        }
    }
}

#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
pub(crate) fn bootstrap_failure(pid: u32) -> Option<String> {
    forensics::read_text(&bootstrap_log_path(pid)).and_then(|log| forensics::session_failure(&log))
}

fn socket_path_from(lookup: &dyn Fn(&str) -> Option<String>, temp: &Path, pid: u32) -> PathBuf {
    let file = format!("{pid}.sock");
    match non_empty(lookup, "XDG_RUNTIME_DIR") {
        Some(runtime) => PathBuf::from(runtime).join("projectx").join(file),
        None => temp.join(format!("projectx-{}", user_name(lookup))).join(file),
    }
}

fn user_name(lookup: &dyn Fn(&str) -> Option<String>) -> String {
    USER_VARIABLES.iter().find_map(|name| non_empty(lookup, name)).unwrap_or_else(|| DEFAULT_USER.to_string())
}

fn non_empty(lookup: &dyn Fn(&str) -> Option<String>, name: &str) -> Option<String> {
    lookup(name).filter(|value| !value.is_empty())
}

fn jvm_temp_dir() -> PathBuf {
    if cfg!(windows) {
        env::temp_dir()
    } else {
        PathBuf::from("/tmp")
    }
}

fn bootstrap_log_path(pid: u32) -> PathBuf {
    jvm_temp_dir().join(format!("projectx_log_{pid}.txt"))
}

#[cfg(any(target_os = "linux", windows))]
fn stderr_path(pid: u32) -> PathBuf {
    jvm_temp_dir().join(format!("projectx_stderr_{pid}.txt"))
}

#[cfg(any(unix, windows))]
fn exchange(path: &Path, cmd: &str) -> Result<String> {
    if cmd.contains(['\r', '\n']) {
        bail!("a control command must be a single line");
    }
    let stream =
        UnixStream::connect(path).with_context(|| format!("could not reach the engine at {}", path.display()))?;
    stream.set_read_timeout(Some(reply_timeout(cmd))).context("could not set the read timeout")?;
    stream.set_write_timeout(Some(IO_TIMEOUT)).context("could not set the write timeout")?;
    (&stream).write_all(format!("{cmd}\n").as_bytes()).context("could not send the command to the engine")?;
    let mut reply = String::new();
    BufReader::new(&stream).read_line(&mut reply).map_err(read_failure)?;
    let reply = reply.trim_end_matches(['\r', '\n']);
    if reply.is_empty() {
        bail!("the engine closed the connection without answering");
    }
    Ok(reply.to_string())
}

fn reply_timeout(cmd: &str) -> Duration {
    let verb = cmd.split_whitespace().next().unwrap_or_default();
    if LIFECYCLE_COMMANDS.iter().any(|c| verb.eq_ignore_ascii_case(c)) {
        LIFECYCLE_TIMEOUT
    } else {
        IO_TIMEOUT
    }
}

#[cfg(any(unix, windows))]
fn read_failure(e: io::Error) -> Error {
    if matches!(e.kind(), ErrorKind::TimedOut | ErrorKind::WouldBlock) {
        anyhow!(ENGINE_BUSY)
    } else {
        Error::new(e).context("the engine did not answer")
    }
}

fn parse_status(pid: u32, reply: &str) -> ClientStatus {
    let reply = reply.trim();
    if reply.split_whitespace().next() != Some("OK") {
        return ClientStatus::failed(pid, Some(reply.to_string()));
    }
    let (head, error_text) = match reply.split_once(" error=") {
        Some((head, tail)) => (head, Some(tail.trim())),
        None => (reply, None),
    };
    let mut tokens = head.split_whitespace().skip(1).peekable();
    let state = match tokens.peek() {
        Some(&LOADING) => STARTING,
        Some(token) if !token.contains('=') => *token,
        _ => ERROR,
    };
    let mut status = ClientStatus {
        detail: error_text.filter(|text| !text.is_empty()).map(str::to_string),
        ..ClientStatus::bare(pid, state)
    };
    for (key, value) in tokens.filter_map(|token| token.split_once('=')) {
        match key {
            "version" => status.version = Some(value).filter(|v| !v.is_empty() && *v != "-").map(str::to_string),
            "reloads" => status.reloads = value.parse().unwrap_or(0),
            _ => {}
        }
    }
    status
}

fn classify(pid: u32) -> ClientStatus {
    if !inject::bootstrap_mapped(pid) {
        return ClientStatus::bare(pid, NOT_INJECTED);
    }
    let first_mapped = note_mapped(pid);
    match send_command(pid, "STATUS") {
        Ok(reply) => parse_status(pid, &reply),
        Err(_) => unreachable_status(pid, first_mapped),
    }
}

fn unreachable_status(pid: u32, first_mapped: Instant) -> ClientStatus {
    let log = forensics::read_text(&bootstrap_log_path(pid));
    let within_grace = is_within_grace(first_mapped, Instant::now(), grace_window());
    let status = unreachable_verdict(pid, log.as_deref(), within_grace);
    if status.state == ERROR && first_error_sighting(pid) {
        log_bootstrap_lines(pid, log.as_deref());
    }
    status
}

fn unreachable_verdict(pid: u32, log: Option<&str>, within_grace: bool) -> ClientStatus {
    if let Some(reason) = log.and_then(forensics::session_failure) {
        return ClientStatus::failed(pid, Some(reason));
    }
    if within_grace {
        return ClientStatus::bare(pid, STARTING);
    }
    ClientStatus::failed(pid, log.and_then(forensics::last_line).map(str::to_string))
}

fn is_within_grace(first_mapped: Instant, now: Instant, grace: Duration) -> bool {
    now.saturating_duration_since(first_mapped) < grace
}

fn grace_window() -> Duration {
    env_seconds("INJECT_GRACE", GRACE_WINDOW)
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn note_mapped(pid: u32) -> Instant {
    lock(&TRACKED).entry(pid).or_insert_with(|| Tracked { first_mapped: Instant::now(), log_shown: false }).first_mapped
}

fn first_error_sighting(pid: u32) -> bool {
    lock(&TRACKED).get_mut(&pid).is_some_and(|tracked| !mem::replace(&mut tracked.log_shown, true))
}

fn forget_exited(live: &[u32]) -> Vec<u32> {
    let mut tracked = lock(&TRACKED);
    let gone: Vec<u32> = tracked.keys().copied().filter(|pid| !live.contains(pid)).collect();
    for pid in &gone {
        tracked.remove(pid);
    }
    gone
}

fn collect_exit_reports(live: &[u32]) {
    let gone = forget_exited(live);
    if gone.is_empty() {
        return;
    }
    let logs = match plugins::home_dir() {
        Ok(home) => home.join(".projectx").join("logs"),
        Err(e) => return log::warn!("Could not look for crash records: {e:#}"),
    };
    let reports: Vec<(u32, String)> =
        gone.into_iter().filter_map(|pid| forensics::exit_report(pid, &logs).map(|report| (pid, report))).collect();
    for (pid, report) in &reports {
        log::warn!("Game client pid {pid} is gone: {report}");
    }
    lock(&EXIT_REPORTS).extend(reports);
}

fn log_bootstrap_lines(pid: u32, log: Option<&str>) {
    match log {
        Some(text) => log::warn!(
            "The engine in pid {pid} is not answering. Last lines of its bootstrap log:\n{}",
            forensics::last_lines(text, UNREACHABLE_LOG_LINES).join("\n")
        ),
        None => log::warn!(
            "The engine in pid {pid} is not answering and its bootstrap log {} could not be read",
            bootstrap_log_path(pid).display()
        ),
    }
}

#[cfg(any(target_os = "linux", windows))]
fn log_bootstrap_tail(pid: u32) {
    log_bootstrap_lines(pid, forensics::read_text(&bootstrap_log_path(pid)).as_deref());
}

#[cfg(any(target_os = "linux", windows))]
fn log_stderr_tail(pid: u32) {
    let path = stderr_path(pid);
    let Some(text) = forensics::read_text(&path) else { return };
    let tail = forensics::last_lines(&text, STDERR_TAIL_LINES);
    if !tail.is_empty() {
        log::warn!("Java error output of pid {pid} ({}):\n{}", path.display(), tail.join("\n"));
    }
}

#[cfg(any(target_os = "linux", windows))]
enum StartOutcome {
    Running,
    SupervisorError(Option<String>),
    BootstrapFailed(String),
    Dropped,
}

#[cfg(any(target_os = "linux", windows))]
fn start_outcome(pid: u32) -> Option<StartOutcome> {
    if let Ok(reply) = send_command(pid, "STATUS") {
        let status = parse_status(pid, &reply);
        match status.state.as_str() {
            ACTIVE => return Some(StartOutcome::Running),
            ERROR => return Some(StartOutcome::SupervisorError(status.detail)),
            _ => {}
        }
    }
    if let Some(reason) = bootstrap_failure(pid) {
        return Some(StartOutcome::BootstrapFailed(reason));
    }
    (!inject::bootstrap_mapped(pid)).then_some(StartOutcome::Dropped)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;
    use std::collections::HashMap;
    use std::thread;

    #[cfg(unix)]
    use std::os::unix::net::UnixListener;
    #[cfg(windows)]
    use uds_windows::UnixListener;

    fn env_of(pairs: &[(&str, &str)]) -> impl Fn(&str) -> Option<String> {
        let map: HashMap<String, String> = pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
        move |name| map.get(name).cloned()
    }

    fn path_with(pairs: &[(&str, &str)]) -> PathBuf {
        socket_path_from(&env_of(pairs), Path::new("/tmpdir"), 42)
    }

    #[test]
    fn loading_and_unloading_get_the_long_wait() {
        for cmd in ["INJECT", "UNINJECT", "REINJECT", "uninject"] {
            assert_eq!(reply_timeout(cmd), LIFECYCLE_TIMEOUT, "{cmd}");
        }
        for cmd in ["STATUS", "PING", "PLAN STATUS", "CONFIG Pickpocketer", ""] {
            assert_eq!(reply_timeout(cmd), IO_TIMEOUT, "{cmd}");
        }
    }

    #[test]
    fn a_timed_out_reply_reads_as_busy_without_the_os_text() {
        let busy = read_failure(io::Error::new(ErrorKind::TimedOut, "os error 10060"));
        assert_eq!(format!("{busy:#}"), ENGINE_BUSY);
        let other = read_failure(io::Error::new(ErrorKind::ConnectionReset, "reset"));
        assert_eq!(format!("{other:#}"), "the engine did not answer: reset");
    }

    #[test]
    fn the_runtime_dir_wins_when_set() {
        assert_eq!(
            path_with(&[("XDG_RUNTIME_DIR", "/run/user/1000"), ("USER", "a"), ("USERNAME", "a")]),
            PathBuf::from("/run/user/1000").join("projectx").join("42.sock")
        );
    }

    #[test]
    fn an_empty_runtime_dir_falls_back_to_temp() {
        let user = USER_VARIABLES[0];
        assert_eq!(
            path_with(&[("XDG_RUNTIME_DIR", ""), (user, "leigh")]),
            Path::new("/tmpdir").join("projectx-leigh").join("42.sock")
        );
    }

    #[cfg(windows)]
    #[test]
    fn windows_takes_the_user_from_username_only() {
        assert_eq!(
            path_with(&[("USERNAME", "leigh"), ("USER", "other")]),
            Path::new("/tmpdir").join("projectx-leigh").join("42.sock")
        );
        assert_eq!(
            path_with(&[("USERNAME", ""), ("USER", "other"), ("LOGNAME", "x")]),
            Path::new("/tmpdir").join("projectx-user").join("42.sock")
        );
    }

    #[cfg(unix)]
    #[test]
    fn unix_takes_user_then_logname() {
        assert_eq!(
            path_with(&[("USER", "a"), ("LOGNAME", "b"), ("USERNAME", "c")]),
            PathBuf::from("/tmpdir/projectx-a/42.sock")
        );
        assert_eq!(path_with(&[("USER", ""), ("LOGNAME", "b")]), PathBuf::from("/tmpdir/projectx-b/42.sock"));
        assert_eq!(path_with(&[("USERNAME", "c")]), PathBuf::from("/tmpdir/projectx-user/42.sock"));
    }

    #[test]
    fn no_user_at_all_is_called_user() {
        assert_eq!(path_with(&[]), Path::new("/tmpdir").join("projectx-user").join("42.sock"));
    }

    #[test]
    fn the_jvm_temp_dir_follows_the_platform() {
        if cfg!(windows) {
            assert_eq!(jvm_temp_dir(), env::temp_dir());
        } else {
            assert_eq!(jvm_temp_dir(), PathBuf::from("/tmp"));
        }
        assert!(bootstrap_log_path(9).ends_with("projectx_log_9.txt"));
    }

    #[test]
    fn an_active_reply_fills_every_field() {
        let status = parse_status(7, "OK active pid=7 version=1.8.0 reloads=2");
        assert_eq!(
            (status.state.as_str(), status.version.as_deref(), status.reloads, status.detail),
            (ACTIVE, Some("1.8.0"), 2, None)
        );
    }

    #[test]
    fn a_supervisor_error_reaches_the_card_whole() {
        let status =
            parse_status(7, "OK error pid=7 version=- reloads=0 error=Engine failed (missing class: a.B) at start");
        assert_eq!(status.state, ERROR);
        assert_eq!(status.version, None);
        assert_eq!(status.detail.as_deref(), Some("Engine failed (missing class: a.B) at start"));
    }

    #[test]
    fn loading_is_reported_as_starting() {
        assert_eq!(parse_status(1, "OK loading pid=1 version=- reloads=0").state, STARTING);
    }

    #[test]
    fn an_unloaded_reply_keeps_its_reload_count() {
        let status = parse_status(1, "OK unloaded pid=1 version=- reloads=3");
        assert_eq!((status.state.as_str(), status.version, status.reloads), ("unloaded", None, 3));
    }

    #[test]
    fn non_ok_replies_are_errors_with_the_whole_reply() {
        let status = parse_status(1, "  ERR busy \r\n");
        assert_eq!((status.state.as_str(), status.detail.as_deref()), (ERROR, Some("ERR busy")));
        assert_eq!(parse_status(1, "OKAY active").state, ERROR);
    }

    #[test]
    fn malformed_ok_replies_degrade_gently() {
        assert_eq!(parse_status(1, "OK").state, ERROR);
        assert_eq!(parse_status(1, "OK pid=1 version=2").state, ERROR);
        assert_eq!(parse_status(1, "OK active reloads=x").reloads, 0);
        assert_eq!(parse_status(1, "OK active version= reloads=1").version, None);
        assert_eq!(parse_status(1, "OK error pid=1 error=   ").detail, None);
    }

    #[test]
    fn statuses_serialise_with_their_field_names() {
        let json = serde_json::to_value(ClientStatus::bare(5, NOT_INJECTED)).unwrap();
        assert_eq!(
            json,
            serde_json::json!({"pid": 5, "state": "not-injected", "version": null, "reloads": 0, "detail": null})
        );
    }

    #[test]
    fn a_zero_grace_window_makes_an_unreachable_client_an_error_at_once() {
        let now = Instant::now();
        assert!(!is_within_grace(now, now, Duration::ZERO));
        assert!(is_within_grace(now, now, GRACE_WINDOW));
        let status = unreachable_verdict(3, Some("[BOOTSTRAP] loaded into pid 3\nstarting JVM\n"), false);
        assert_eq!((status.state.as_str(), status.detail.as_deref()), (ERROR, Some("starting JVM")));
        assert_eq!(unreachable_verdict(3, None, false).detail, None);
    }

    #[test]
    fn an_unreachable_client_inside_the_window_is_starting() {
        let status = unreachable_verdict(3, Some("[BOOTSTRAP] loaded into pid 3\n"), true);
        assert_eq!((status.state.as_str(), status.detail), (STARTING, None));
    }

    #[test]
    fn a_bootstrap_failure_cuts_the_window_short() {
        let log = "[BOOTSTRAP] loaded into pid 3\n[ENGINE FAILED] no Java 25 found\n";
        let status = unreachable_verdict(3, Some(log), true);
        assert_eq!((status.state.as_str(), status.detail.as_deref()), (ERROR, Some("no Java 25 found")));
    }

    #[test]
    fn exit_reports_drain() {
        lock(&EXIT_REPORTS).push((77, "gone".to_string()));
        assert!(take_exit_reports().contains(&(77, "gone".to_string())));
        assert!(!take_exit_reports().contains(&(77, "gone".to_string())));
    }

    #[test]
    fn exited_pids_are_forgotten_and_only_once() {
        note_mapped(4_000_001);
        note_mapped(4_000_002);
        let gone = forget_exited(&[4_000_002]);
        assert!(gone.contains(&4_000_001) && !gone.contains(&4_000_002));
        assert!(!forget_exited(&[4_000_002]).contains(&4_000_001));
        assert!(first_error_sighting(4_000_002));
        assert!(!first_error_sighting(4_000_002));
        assert!(!first_error_sighting(4_000_001));
    }

    #[test]
    fn multi_line_commands_are_refused() {
        assert!(exchange(Path::new("unused.sock"), "STATUS\nUNINJECT").is_err());
    }

    fn serve_once(label: &str, reply: &'static [u8]) -> (PathBuf, thread::JoinHandle<String>) {
        let path = scratch_dir(label).join("1.sock");
        let listener = UnixListener::bind(&path).unwrap();
        let handle = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let mut request = String::new();
            BufReader::new(&stream).read_line(&mut request).unwrap();
            (&stream).write_all(reply).unwrap();
            request
        });
        (path, handle)
    }

    #[test]
    fn a_crlf_reply_is_trimmed() {
        let (path, server) = serve_once("control-crlf", b"OK active pid=1 version=1.0 reloads=0\r\nsecond line\n");
        assert_eq!(exchange(&path, "STATUS").unwrap(), "OK active pid=1 version=1.0 reloads=0");
        assert_eq!(server.join().unwrap(), "STATUS\n");
    }

    #[test]
    fn an_empty_reply_is_an_error() {
        let (path, server) = serve_once("control-empty", b"");
        let error = exchange(&path, "PING").unwrap_err().to_string();
        assert!(error.contains("without answering"), "{error}");
        server.join().unwrap();
    }

    #[test]
    fn a_missing_socket_names_the_path() {
        let path = scratch_dir("control-missing").join("9.sock");
        let error = format!("{:#}", exchange(&path, "STATUS").unwrap_err());
        assert!(error.contains(&path.display().to_string()), "{error}");
    }

    #[test]
    fn a_silent_supervisor_times_out() {
        let path = scratch_dir("control-silent").join("1.sock");
        let listener = UnixListener::bind(&path).unwrap();
        let server = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            thread::sleep(Duration::from_secs(6));
            drop(stream);
        });
        let started = Instant::now();
        assert!(exchange(&path, "STATUS").is_err());
        let waited = started.elapsed();
        assert!(waited >= Duration::from_secs(4) && waited < Duration::from_secs(6), "{waited:?}");
        server.join().unwrap();
    }
}
