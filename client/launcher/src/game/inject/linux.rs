use std::fs;
use std::path::PathBuf;

use super::target::{self, Client};
use crate::engine::BOOTSTRAP_NAME;

const PROC: &str = "/proc";
const CLIENT_NAME: &str = "rs2client";
const START_TIME_FIELD: usize = 22;
const FIRST_FIELD_AFTER_NAME: usize = 3;

pub(crate) fn client_pids() -> Vec<u32> {
    let entries = match fs::read_dir(PROC) {
        Ok(entries) => entries,
        Err(e) => {
            log::warn!("Could not list running processes in {PROC}: {e}");
            return Vec::new();
        }
    };
    let mut pids: Vec<u32> = entries
        .flatten()
        .filter_map(|entry| entry.file_name().to_str()?.parse().ok())
        .filter(|&pid| is_client(pid))
        .collect();
    pids.sort_unstable();
    pids
}

pub(crate) fn is_client(pid: u32) -> bool {
    fs::read(proc_file(pid, "cmdline")).is_ok_and(|cmdline| argv0_is_client(&cmdline))
}

pub(crate) fn bootstrap_mapped(pid: u32) -> bool {
    fs::read(proc_file(pid, "maps")).is_ok_and(|maps| String::from_utf8_lossy(&maps).contains(BOOTSTRAP_NAME))
}

pub(super) fn executable(pid: u32) -> PathBuf {
    proc_file(pid, "exe")
}

pub(super) fn newest_client(launcher_pid: u32) -> Option<u32> {
    let clients: Vec<Client> = client_pids()
        .into_iter()
        .filter(|&pid| !bootstrap_mapped(pid))
        .filter_map(|pid| Some(Client { pid, started: start_time(pid)? }))
        .collect();
    target::choose(&clients, launcher_pid, parent)
}

fn start_time(pid: u32) -> Option<u64> {
    fs::read_to_string(proc_file(pid, "stat")).ok().and_then(|stat| start_time_from_stat(&stat))
}

fn parent(pid: u32) -> Option<u32> {
    fs::read_to_string(proc_file(pid, "status")).ok().and_then(|status| parent_from_status(&status))
}

fn proc_file(pid: u32, name: &str) -> PathBuf {
    PathBuf::from(PROC).join(pid.to_string()).join(name)
}

fn argv0_is_client(cmdline: &[u8]) -> bool {
    let argv0 = cmdline.split(|&b| b == 0).next().unwrap_or_default();
    String::from_utf8_lossy(argv0).contains(CLIENT_NAME)
}

fn start_time_from_stat(stat: &str) -> Option<u64> {
    let after_name = &stat[stat.rfind(')')? + 1..];
    after_name.split_whitespace().nth(START_TIME_FIELD - FIRST_FIELD_AFTER_NAME)?.parse().ok()
}

fn parent_from_status(status: &str) -> Option<u32> {
    status.lines().find_map(|line| line.strip_prefix("PPid:"))?.trim().parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn start_time_survives_a_name_with_spaces_and_parentheses() {
        let stat = "4242 (rs2 (client) x) S 1 4242 4242 0 -1 4194560 100 0 0 0 5 6 0 0 20 0 30 0 987654 1000 200";
        assert_eq!(start_time_from_stat(stat), Some(987654));
        assert_eq!(start_time_from_stat("4242 (short) S 1"), None);
        assert_eq!(start_time_from_stat("garbage"), None);
    }

    #[test]
    fn the_parent_comes_from_the_ppid_line() {
        assert_eq!(parent_from_status("Name:\trs2client\nPPid:\t1234\nTracerPid:\t0\n"), Some(1234));
        assert_eq!(parent_from_status("Name:\trs2client\n"), None);
    }

    #[test]
    fn only_argv0_identifies_a_client() {
        assert!(argv0_is_client(b"/home/a/rs2client\0--configURI\0x"));
        assert!(!argv0_is_client(b"/usr/bin/gdb\0rs2client"));
        assert!(!argv0_is_client(b""));
    }
}
