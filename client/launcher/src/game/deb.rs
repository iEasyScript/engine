use std::fs::{self, File, OpenOptions};
use std::io::{self, Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::process;
use std::sync::atomic::{AtomicU64, Ordering};

use anyhow::{anyhow, bail, Context, Result};
use xz2::read::XzDecoder;

const DATA_MEMBER: &str = "data.tar.xz";
const LAUNCHER_PATH: &str = "usr/share/games/runescape-launcher/runescape";

pub fn data_tar_xz(deb_bytes: &[u8]) -> Result<Vec<u8>> {
    let mut archive = ar::Archive::new(Cursor::new(deb_bytes));
    while let Some(entry) = archive.next_entry() {
        let mut entry = entry.context("The package is not a readable ar archive")?;
        if entry.header().identifier().starts_with(DATA_MEMBER.as_bytes()) {
            let mut data = Vec::new();
            entry.read_to_end(&mut data).context("Could not read data.tar.xz from the package")?;
            return Ok(data);
        }
    }
    bail!("No data.tar.xz found in the package")
}

pub fn extract_rs3_binary(deb_bytes: impl AsRef<[u8]>, output: &Path) -> Result<()> {
    let data = data_tar_xz(deb_bytes.as_ref())?;
    let mut tar = tar::Archive::new(XzDecoder::new(Cursor::new(data)));
    for entry in tar.entries().context("The package's data is unreadable")? {
        let mut entry = entry.context("The package's data is unreadable")?;
        let path = entry.path()?.to_string_lossy().into_owned();
        if path.trim_start_matches("./") == LAUNCHER_PATH {
            let mut binary = Vec::new();
            entry.read_to_end(&mut binary)?;
            if let Some(parent) = output.parent() {
                fs::create_dir_all(parent)?;
            }
            return write_executable(output, &binary);
        }
    }
    Err(anyhow!("The package does not contain {LAUNCHER_PATH}"))
}

pub(crate) fn write_executable(target: &Path, bytes: &[u8]) -> Result<()> {
    let temp = executable_temp(target);
    let written = write_synced(&temp, bytes).and_then(|_| fs::rename(&temp, target));
    if let Err(e) = written {
        let _ = fs::remove_file(&temp);
        return Err(anyhow!(e)).with_context(|| format!("Could not write {}", target.display()));
    }
    Ok(())
}

fn executable_temp(target: &Path) -> PathBuf {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let serial = NEXT.fetch_add(1, Ordering::Relaxed);
    target.with_file_name(format!(".{name}.{}.{serial}.tmp", process::id()))
}

fn write_synced(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut file = executable_file(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

#[cfg(unix)]
fn executable_file(path: &Path) -> io::Result<File> {
    use std::os::unix::fs::OpenOptionsExt;
    OpenOptions::new().write(true).create(true).truncate(true).mode(0o755).open(path)
}

#[cfg(not(unix))]
fn executable_file(path: &Path) -> io::Result<File> {
    OpenOptions::new().write(true).create(true).truncate(true).open(path)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::testing::scratch_dir;

    pub(crate) fn xz_tar(entries: &[(&str, &[u8])], links: &[(&str, &str)]) -> Vec<u8> {
        let mut builder = tar::Builder::new(Vec::new());
        for (path, data) in entries {
            let mut header = tar::Header::new_gnu();
            header.set_size(data.len() as u64);
            header.set_mode(0o644);
            header.set_cksum();
            builder.append_data(&mut header, path, *data).unwrap();
        }
        for (path, target) in links {
            let mut header = tar::Header::new_gnu();
            header.set_entry_type(tar::EntryType::Symlink);
            header.set_size(0);
            builder.append_link(&mut header, path, target).unwrap();
        }
        let tar = builder.into_inner().unwrap();
        let mut xz = xz2::write::XzEncoder::new(Vec::new(), 1);
        xz.write_all(&tar).unwrap();
        xz.finish().unwrap()
    }

    pub(crate) fn deb(members: &[(&str, Vec<u8>)]) -> Vec<u8> {
        let mut builder = ar::Builder::new(Vec::new());
        for (name, data) in members {
            let header = ar::Header::new(name.as_bytes().to_vec(), data.len() as u64);
            builder.append(&header, data.as_slice()).unwrap();
        }
        builder.into_inner().unwrap()
    }

    fn launcher_deb(path: &str, binary: &[u8]) -> Vec<u8> {
        deb(&[
            ("debian-binary", b"2.0\n".to_vec()),
            ("control.tar.xz", xz_tar(&[("./control", b"Package: runescape-launcher\n")], &[])),
            ("data.tar.xz", xz_tar(&[(path, binary)], &[])),
        ])
    }

    #[test]
    fn the_launcher_is_extracted_from_either_path_form() {
        for path in ["./usr/share/games/runescape-launcher/runescape", "usr/share/games/runescape-launcher/runescape"] {
            let dir = scratch_dir("deb-extract");
            let out = dir.join("bin").join("rs3linux");
            extract_rs3_binary(launcher_deb(path, b"ELF bytes"), &out).unwrap();
            assert_eq!(fs::read(&out).unwrap(), b"ELF bytes");
            assert_eq!(fs::read_dir(out.parent().unwrap()).unwrap().count(), 1);
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                assert_eq!(fs::metadata(&out).unwrap().permissions().mode() & 0o777, 0o755);
            }
        }
    }

    #[test]
    fn missing_members_and_binaries_are_errors() {
        let dir = scratch_dir("deb-missing");
        let no_data = deb(&[("debian-binary", b"2.0\n".to_vec())]);
        assert!(extract_rs3_binary(no_data, &dir.join("x")).unwrap_err().to_string().contains("No data.tar.xz"));
        let wrong = launcher_deb("./usr/bin/other", b"x");
        assert!(extract_rs3_binary(wrong, &dir.join("x")).unwrap_err().to_string().contains(LAUNCHER_PATH));
    }

    #[cfg(unix)]
    #[test]
    fn replacing_keeps_an_open_handle_on_the_old_bytes() {
        let dir = scratch_dir("deb-replace");
        let out = dir.join("rs3linux");
        fs::write(&out, b"old").unwrap();
        let mut held = File::open(&out).unwrap();
        extract_rs3_binary(launcher_deb(LAUNCHER_PATH, b"new"), &out).unwrap();
        let mut old = String::new();
        held.read_to_string(&mut old).unwrap();
        assert_eq!(old, "old");
        assert_eq!(fs::read(&out).unwrap(), b"new");
    }
}
