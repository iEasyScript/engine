use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

const CURRENT: &str = "launcher.log";
const LEGACY_PREVIOUS: &str = "launcher.previous.log";
const ARCHIVE_PREFIX: &str = "launcher-";
const ARCHIVE_SUFFIX: &str = ".log";
const ARCHIVES_KEPT: usize = 5;

pub fn rotate(dir: &Path) -> io::Result<PathBuf> {
    fs::create_dir_all(dir)?;
    let current = dir.join(CURRENT);
    if let Ok(meta) = fs::metadata(&current) {
        let written = meta.modified().unwrap_or_else(|_| SystemTime::now());
        fs::rename(&current, free_name(dir, &archive_name(written)))?;
    }
    let _ = fs::remove_file(dir.join(LEGACY_PREVIOUS));
    prune(dir, ARCHIVES_KEPT);
    Ok(current)
}

fn archive_name(time: SystemTime) -> String {
    let secs = time.duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    let (year, month, day) = civil_date(secs / 86_400);
    let rest = secs % 86_400;
    format!(
        "{ARCHIVE_PREFIX}{year:04}-{month:02}-{day:02}_{:02}-{:02}-{:02}{ARCHIVE_SUFFIX}",
        rest / 3600,
        rest % 3600 / 60,
        rest % 60
    )
}

fn civil_date(days_since_epoch: u64) -> (u64, u64, u64) {
    let z = days_since_epoch + 719_468;
    let era = z / 146_097;
    let day_of_era = z % 146_097;
    let year_of_era = (day_of_era - day_of_era / 1460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let month_index = (5 * day_of_year + 2) / 153;
    let day = day_of_year - (153 * month_index + 2) / 5 + 1;
    let month = if month_index < 10 { month_index + 3 } else { month_index - 9 };
    let year = year_of_era + era * 400 + u64::from(month <= 2);
    (year, month, day)
}

fn free_name(dir: &Path, name: &str) -> PathBuf {
    let first = dir.join(name);
    if !first.exists() {
        return first;
    }
    let stem = name.trim_end_matches(ARCHIVE_SUFFIX);
    (1..).map(|n| dir.join(format!("{stem}-{n}{ARCHIVE_SUFFIX}"))).find(|p| !p.exists()).unwrap_or(first)
}

fn is_archive(name: &str) -> bool {
    name.starts_with(ARCHIVE_PREFIX) && name.ends_with(ARCHIVE_SUFFIX)
}

fn prune(dir: &Path, keep: usize) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    let mut archives: Vec<String> = entries
        .flatten()
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|name| is_archive(name))
        .collect();
    archives.sort_unstable_by(|a, b| b.cmp(a));
    for name in archives.into_iter().skip(keep) {
        if let Err(e) = fs::remove_file(dir.join(&name)) {
            log::warn!("Could not remove the old log {name}: {e}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::env;
    use std::process;
    use std::time::Duration;

    fn scratch(name: &str) -> PathBuf {
        let dir = env::temp_dir().join(format!("px-logfiles-{name}-{}", process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn names(dir: &Path) -> Vec<String> {
        let mut out: Vec<String> =
            fs::read_dir(dir).unwrap().flatten().map(|e| e.file_name().to_string_lossy().into_owned()).collect();
        out.sort();
        out
    }

    #[test]
    fn archive_names_carry_the_utc_date_and_time() {
        let time = UNIX_EPOCH + Duration::from_secs(1_797_003_649);
        assert_eq!(archive_name(time), "launcher-2026-12-11_15-40-49.log");
        assert_eq!(archive_name(UNIX_EPOCH), "launcher-1970-01-01_00-00-00.log");
        assert_eq!(civil_date(11_016), (2000, 2, 29));
    }

    #[test]
    fn the_last_log_is_archived_and_a_fresh_one_starts() {
        let dir = scratch("archive");
        fs::write(dir.join(CURRENT), "old session").unwrap();
        fs::write(dir.join(LEGACY_PREVIOUS), "older").unwrap();
        let current = rotate(&dir).unwrap();
        assert_eq!(current, dir.join(CURRENT));
        let listed = names(&dir);
        assert_eq!(listed.len(), 1, "{listed:?}");
        assert!(is_archive(&listed[0]));
        assert_eq!(fs::read_to_string(dir.join(&listed[0])).unwrap(), "old session");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn only_the_newest_five_archives_are_kept() {
        let dir = scratch("prune");
        for day in 1..=8 {
            fs::write(dir.join(format!("launcher-2026-12-0{day}_10-00-00.log")), "x").unwrap();
        }
        fs::write(dir.join("unrelated.log"), "x").unwrap();
        prune(&dir, ARCHIVES_KEPT);
        let listed = names(&dir);
        assert_eq!(
            listed,
            [
                "launcher-2026-12-04_10-00-00.log",
                "launcher-2026-12-05_10-00-00.log",
                "launcher-2026-12-06_10-00-00.log",
                "launcher-2026-12-07_10-00-00.log",
                "launcher-2026-12-08_10-00-00.log",
                "unrelated.log",
            ]
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn two_sessions_in_the_same_second_keep_both_logs() {
        let dir = scratch("clash");
        fs::write(dir.join("launcher-2026-12-11_15-40-49.log"), "first").unwrap();
        let next = free_name(&dir, "launcher-2026-12-11_15-40-49.log");
        assert_eq!(next, dir.join("launcher-2026-12-11_15-40-49-1.log"));
        let _ = fs::remove_dir_all(&dir);
    }
}
