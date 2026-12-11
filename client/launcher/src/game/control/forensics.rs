use std::fs;
use std::path::Path;

const SESSION_MARKER: &str = "[BOOTSTRAP] loaded into pid";
const FAILURE_MARKER: &str = "[ENGINE FAILED]";
const NO_FAILURE_REASON: &str = "the engine gave up without saying why";
const CRASH_FILE: &str = "last-crash.txt";
const EXIT_FILE: &str = "last-exit.txt";
const BACKTRACE_HEADER: &str = "=== Native backtrace";
const PROBLEMATIC_FRAME: &str = "# Problematic frame:";
const NO_RECORD: &str =
    "the client closed without leaving a crash or exit record: it was killed, or died before the engine could record why.";

pub(super) fn read_text(path: &Path) -> Option<String> {
    fs::read(path).ok().map(|bytes| String::from_utf8_lossy(&bytes).into_owned())
}

pub(super) fn session_failure(log: &str) -> Option<String> {
    latest_session(log).lines().filter_map(|line| line.trim().strip_prefix(FAILURE_MARKER)).next_back().map(|reason| {
        match reason.trim() {
            "" => NO_FAILURE_REASON.to_string(),
            reason => reason.to_string(),
        }
    })
}

pub(super) fn last_lines(text: &str, count: usize) -> Vec<&str> {
    let lines: Vec<&str> = text.lines().map(str::trim).filter(|line| !line.is_empty()).collect();
    lines[lines.len().saturating_sub(count)..].to_vec()
}

pub(super) fn last_line(text: &str) -> Option<&str> {
    last_lines(text, 1).pop()
}

pub(super) fn exit_report(pid: u32, logs: &Path) -> Option<String> {
    let java_crash = logs.join(format!("hs_err_pid{pid}.log"));
    if java_crash.is_file() {
        return Some(java_crash_report(&read_text(&java_crash).unwrap_or_default(), &java_crash));
    }
    let crash_path = logs.join(CRASH_FILE);
    let exit_path = logs.join(EXIT_FILE);
    let crash_text = read_text(&crash_path).unwrap_or_default();
    let exit_text = read_text(&exit_path);
    let crash = Record::parse(&crash_text);
    let exit = exit_text.as_deref().map(Record::parse);
    let own_exit = exit.as_ref().filter(|record| record.belongs_to(pid));
    let closed_cleanly = own_exit.is_some_and(|record| record.field("exit_code") == Some("0"));
    if crash.belongs_to(pid) && !closed_cleanly {
        return Some(crash_report(&crash, &crash_path));
    }
    if let Some(record) = own_exit {
        return (!closed_cleanly).then(|| exit_code_report(record, &exit_path));
    }
    if exit.is_some_and(|record| record.field("pid").is_none()) {
        return None;
    }
    Some(NO_RECORD.to_string())
}

fn latest_session(log: &str) -> &str {
    log.rfind(SESSION_MARKER).map_or(log, |at| &log[at..])
}

struct Record<'a> {
    fields: Vec<(&'a str, &'a str)>,
    first_frame: Option<&'a str>,
}

impl<'a> Record<'a> {
    fn parse(text: &'a str) -> Record<'a> {
        let mut fields = Vec::new();
        let mut lines = text.lines();
        let mut first_frame = None;
        while let Some(line) = lines.next() {
            if line.trim_start().starts_with(BACKTRACE_HEADER) {
                first_frame = lines.by_ref().map(str::trim).find(|frame| !frame.is_empty());
                break;
            }
            if let Some((key, value)) = line.split_once(':') {
                fields.push((key.trim(), value.trim()));
            }
        }
        Record { fields, first_frame }
    }

    fn field(&self, key: &str) -> Option<&'a str> {
        self.fields.iter().find(|(name, _)| *name == key).map(|(_, value)| *value)
    }

    fn present(&self, key: &str) -> Option<&'a str> {
        self.field(key).filter(|value| !value.is_empty())
    }

    fn belongs_to(&self, pid: u32) -> bool {
        self.field("pid").and_then(|value| value.parse::<u32>().ok()) == Some(pid)
    }
}

fn crash_report(record: &Record<'_>, path: &Path) -> String {
    let fault = record.present("exception").or_else(|| record.present("signal")).unwrap_or("a fatal fault");
    let mut report = format!("the client crashed: {fault}");
    if let Some(access) = record.present("access") {
        report.push_str(&format!(", {access}"));
    }
    if let Some(file) = record.first_frame.and_then(frame_file) {
        report.push_str(&format!(" in {file}"));
    }
    report.push_str(&format!(". Details: {}", path.display()));
    report
}

fn frame_file(frame: &str) -> Option<&str> {
    let file = frame.rsplit(['/', '\\']).next().unwrap_or(frame).trim();
    let unknown = file.is_empty() || file.starts_with('?') || frame.starts_with('?');
    (!unknown).then_some(file)
}

fn exit_code_report(record: &Record<'_>, path: &Path) -> String {
    match record.present("exit_code") {
        Some(code) => format!("the client exited with code {code}. Details: {}", path.display()),
        None => format!("the client exited with an unknown code. Details: {}", path.display()),
    }
}

fn java_crash_report(text: &str, path: &Path) -> String {
    let frame = text
        .lines()
        .skip_while(|line| !line.trim_start().starts_with(PROBLEMATIC_FRAME))
        .nth(1)
        .map(|line| line.trim_start_matches(['#', ' ']).trim())
        .filter(|frame| !frame.is_empty());
    match frame {
        Some(frame) => format!("the client crashed in Java in {frame}. Report: {}", path.display()),
        None => format!("the client crashed in Java. Report: {}", path.display()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;
    use std::path::PathBuf;

    const ACCESS_VIOLATION: &str =
        "pid: 4242\nexception: 0xc0000005 (EXCEPTION_ACCESS_VIOLATION)\naccess: read of 0x18\n\
        === Native backtrace\nC:\\Users\\p\\AppData\\rs2client.exe+0x12ab\nC:\\Windows\\ntdll.dll+0x99\n";

    fn logs(label: &str, files: &[(&str, &str)]) -> PathBuf {
        let dir = scratch_dir(label);
        for (name, text) in files {
            fs::write(dir.join(name), text).unwrap();
        }
        dir
    }

    #[test]
    fn the_latest_session_failure_is_the_reason() {
        let log = "[BOOTSTRAP] loaded into pid 1\n[ENGINE FAILED] old reason\n[BOOTSTRAP] loaded into pid 1\n\
            noise\n  [ENGINE FAILED]  first  \n[ENGINE FAILED] Java 25 or newer was not found \n";
        assert_eq!(session_failure(log).as_deref(), Some("Java 25 or newer was not found"));
    }

    #[test]
    fn an_earlier_session_failure_does_not_count() {
        let log =
            "[BOOTSTRAP] loaded into pid 1\n[ENGINE FAILED] old reason\n[BOOTSTRAP] loaded into pid 1\nall good\n";
        assert_eq!(session_failure(log), None);
    }

    #[test]
    fn a_log_without_markers_reports_no_failure() {
        assert_eq!(session_failure("Failed to create JVM -1\n"), None);
        assert_eq!(session_failure("[ENGINE FAILED] no session marker yet").as_deref(), Some("no session marker yet"));
    }

    #[test]
    fn last_lines_skip_blank_lines() {
        assert_eq!(last_lines("a\n\n b \nc\n\n", 2), vec!["b", "c"]);
        assert_eq!(last_line("one\ntwo\n  \n"), Some("two"));
        assert_eq!(last_line(" \n"), None);
    }

    #[test]
    fn a_windows_crash_record_names_the_fault_access_and_frame() {
        let dir = logs("forensics-crash", &[(CRASH_FILE, ACCESS_VIOLATION)]);
        let report = exit_report(4242, &dir).unwrap();
        assert!(
            report.starts_with(
                "the client crashed: 0xc0000005 (EXCEPTION_ACCESS_VIOLATION), read of 0x18 in rs2client.exe+0x12ab."
            ),
            "{report}"
        );
        assert!(report.ends_with(&format!("Details: {}", dir.join(CRASH_FILE).display())));
    }

    #[test]
    fn a_crash_followed_by_a_clean_exit_says_nothing() {
        let dir = logs("forensics-clean", &[(CRASH_FILE, ACCESS_VIOLATION), (EXIT_FILE, "pid: 4242\nexit_code: 0\n")]);
        assert_eq!(exit_report(4242, &dir), None);
    }

    #[test]
    fn a_crash_with_a_non_zero_exit_is_still_the_crash() {
        let dir =
            logs("forensics-crash-exit", &[(CRASH_FILE, ACCESS_VIOLATION), (EXIT_FILE, "pid: 4242\nexit_code: 3\n")]);
        assert!(exit_report(4242, &dir).unwrap().starts_with("the client crashed: 0xc0000005"));
    }

    #[test]
    fn records_of_other_processes_are_ignored() {
        let dir = logs("forensics-others", &[(CRASH_FILE, ACCESS_VIOLATION), (EXIT_FILE, "pid: 7\nexit_code: 0\n")]);
        assert!(exit_report(4242, &dir).unwrap().starts_with("the client crashed:"));
        assert_eq!(exit_report(99, &dir).as_deref(), Some(NO_RECORD));
    }

    #[test]
    fn a_java_crash_points_at_the_problematic_frame() {
        let hs_err = "#\n# A fatal error has been detected\n# Problematic frame:\n# C  [rs2client.exe+0x1234]\n#\n";
        let dir = logs("forensics-hserr", &[("hs_err_pid4242.log", hs_err), (CRASH_FILE, ACCESS_VIOLATION)]);
        let report = exit_report(4242, &dir).unwrap();
        assert!(report.starts_with("the client crashed in Java in C  [rs2client.exe+0x1234]. Report: "), "{report}");
        assert!(report.contains("hs_err_pid4242.log"));
    }

    #[test]
    fn a_java_crash_without_a_frame_still_reports() {
        let dir = logs("forensics-hserr-bare", &[("hs_err_pid5.log", "# nothing useful\n")]);
        assert!(exit_report(5, &dir).unwrap().starts_with("the client crashed in Java. Report: "));
    }

    #[test]
    fn a_non_zero_exit_is_reported() {
        let dir = logs("forensics-exit", &[(EXIT_FILE, "pid: 12\nexit_code: 1\n")]);
        let report = exit_report(12, &dir).unwrap();
        assert!(report.starts_with("the client exited with code 1. Details: "), "{report}");
    }

    #[test]
    fn an_old_exit_file_without_a_pid_says_nothing() {
        let dir = logs("forensics-old-exit", &[(EXIT_FILE, "exit_code: 1\n")]);
        assert_eq!(exit_report(12, &dir), None);
    }

    #[test]
    fn no_records_at_all_means_the_client_was_killed() {
        assert_eq!(exit_report(12, &scratch_dir("forensics-empty")).as_deref(), Some(NO_RECORD));
    }

    #[test]
    fn unknown_backtrace_frames_are_left_out() {
        let record = "pid: 8\nsignal: SIGSEGV\n=== Native backtrace\n??:0\n";
        let dir = logs("forensics-unknown-frame", &[(CRASH_FILE, record)]);
        let report = exit_report(8, &dir).unwrap();
        assert!(report.starts_with("the client crashed: SIGSEGV. Details: "), "{report}");
    }

    #[test]
    fn a_crash_without_a_fault_names_a_fatal_fault() {
        let dir = logs("forensics-no-fault", &[(CRASH_FILE, "pid: 8\n")]);
        assert!(exit_report(8, &dir).unwrap().starts_with("the client crashed: a fatal fault. Details: "));
    }

    #[test]
    fn frames_lose_their_folders() {
        assert_eq!(frame_file("/opt/game/rs2client+0x10"), Some("rs2client+0x10"));
        assert_eq!(frame_file("C:\\a\\b.dll+0x1"), Some("b.dll+0x1"));
        assert_eq!(frame_file("?? (unknown)"), None);
        assert_eq!(frame_file("C:\\a\\"), None);
    }
}
