use std::fs;
use std::io;
use std::path::Path;

use directories::ProjectDirs;

use crate::config;

const FORMER_NAME: &str = "bolt-rs3";

pub fn migrate_data_folder() {
    let (Some(former), Some(current)) = (ProjectDirs::from("", "", FORMER_NAME), config::project_dirs()) else { return };
    migrate(former.data_dir(), current.data_dir(), |from, to| fs::rename(from, to));
}

fn has_entries(dir: &Path) -> bool {
    fs::read_dir(dir).is_ok_and(|mut entries| entries.next().is_some())
}

fn should_migrate(former: &Path, current: &Path) -> bool {
    former != current && has_entries(former) && !has_entries(current)
}

pub(crate) fn migrate(former: &Path, current: &Path, rename: impl Fn(&Path, &Path) -> io::Result<()>) -> bool {
    if !should_migrate(former, current) {
        return false;
    }
    match move_folder(former, current, rename) {
        Ok(()) => {
            log::info!("Moved the launcher's data from {} to {}", former.display(), current.display());
            true
        }
        Err(e) => {
            log::warn!("Could not move the launcher's data from {}: {e}; starting with a fresh folder", former.display());
            false
        }
    }
}

fn move_folder(from: &Path, to: &Path, rename: impl Fn(&Path, &Path) -> io::Result<()>) -> io::Result<()> {
    if let Some(parent) = to.parent() {
        fs::create_dir_all(parent)?;
    }
    if to.exists() {
        fs::remove_dir(to)?;
    }
    if rename(from, to).is_ok() {
        return Ok(());
    }
    copy_tree(from, to)?;
    fs::remove_dir_all(from)
}

fn copy_tree(from: &Path, to: &Path) -> io::Result<()> {
    fs::create_dir_all(to)?;
    for entry in fs::read_dir(from)? {
        let entry = entry?;
        let source = entry.path();
        let target = to.join(entry.file_name());
        if fs::metadata(&source)?.is_dir() {
            copy_tree(&source, &target)?;
        } else {
            fs::copy(&source, &target)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;

    fn refuse(_: &Path, _: &Path) -> io::Result<()> {
        Err(io::Error::other("cross-device"))
    }

    #[test]
    fn content_moves_when_there_is_no_current_folder() {
        let root = scratch_dir("migrate-move");
        let former = root.join("bolt-rs3");
        fs::create_dir_all(former.join("Jagex")).unwrap();
        fs::write(former.join("creds.json"), "{}").unwrap();
        let current = root.join("new").join("project-x-launcher");
        assert!(migrate(&former, &current, |a, b| fs::rename(a, b)));
        assert!(current.join("creds.json").is_file());
        assert!(current.join("Jagex").is_dir());
        assert!(!former.exists());
    }

    #[test]
    fn a_failed_rename_falls_back_to_copying() {
        let root = scratch_dir("migrate-copy");
        let former = root.join("old");
        fs::create_dir_all(former.join("a").join("b")).unwrap();
        fs::write(former.join("a").join("b").join("file"), "x").unwrap();
        let current = root.join("current");
        fs::create_dir_all(&current).unwrap();
        assert!(migrate(&former, &current, refuse));
        assert_eq!(fs::read_to_string(current.join("a").join("b").join("file")).unwrap(), "x");
        assert!(!former.exists());
    }

    #[test]
    fn a_used_current_folder_or_an_empty_former_one_stops_the_move() {
        let root = scratch_dir("migrate-skip");
        let former = root.join("old");
        let current = root.join("current");
        fs::create_dir_all(&former).unwrap();
        fs::create_dir_all(&current).unwrap();
        assert!(!migrate(&former, &current, refuse));
        fs::write(former.join("creds.json"), "old").unwrap();
        fs::write(current.join("creds.json"), "new").unwrap();
        assert!(!migrate(&former, &current, refuse));
        assert_eq!(fs::read_to_string(current.join("creds.json")).unwrap(), "new");
        assert!(!migrate(&root.join("missing"), &root.join("elsewhere"), refuse));
        assert!(!migrate(&former, &former, refuse));
    }
}
