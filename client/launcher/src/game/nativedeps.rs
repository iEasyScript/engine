use std::ffi::CString;
use std::fs;
use std::io::{Cursor, Read};
use std::os::unix::fs::symlink;
use std::path::{Path, PathBuf};

use anyhow::{anyhow, bail, Context, Result};
use reqwest::Client;
use sha2::{Digest, Sha256};
use tokio::task::spawn_blocking;
use xz2::read::XzDecoder;

use crate::download::{self, hex};
use crate::game::deb::{data_tar_xz, write_executable};

struct Package {
    label: &'static str,
    sonames: &'static [&'static str],
    url: &'static str,
    sha256: &'static str,
}

const PACKAGES: [Package; 2] = [
    Package {
        label: "openssl 1.1",
        sonames: &["libssl.so.1.1", "libcrypto.so.1.1"],
        url: "https://security.debian.org/debian-security/pool/updates/main/o/openssl/libssl1.1_1.1.1w-0+deb11u8_amd64.deb",
        sha256: "dcc68a543de6cb955a57077b66dcdb15f61d1e31e072f2c6cc4082c37da1b00d",
    },
    Package {
        label: "gtk2",
        sonames: &["libgtk-x11-2.0.so.0", "libgdk-x11-2.0.so.0"],
        url: "http://deb.debian.org/debian/pool/main/g/gtk%2B2.0/libgtk2.0-0_2.24.33-2+deb12u1_amd64.deb",
        sha256: "d1e9a26a5961748f220c5989c89516fead2a5054b80914f94c71c3fee6fdebe3",
    },
];

pub fn prefix(data_dir: &Path) -> PathBuf {
    data_dir.join("native-deps")
}

pub fn provisioned_prefix(data_dir: &Path) -> Option<PathBuf> {
    let prefix = prefix(data_dir);
    let has_content = fs::read_dir(&prefix).is_ok_and(|mut entries| entries.next().is_some());
    has_content.then_some(prefix)
}

pub async fn ensure(client: &Client, data_dir: &Path) -> Result<()> {
    let prefix = prefix(data_dir);
    for package in &PACKAGES {
        ensure_package(client, package, &prefix).await.with_context(|| format!("Could not provide {}", package.label))?;
    }
    Ok(())
}

async fn ensure_package(client: &Client, package: &Package, prefix: &Path) -> Result<()> {
    if package.sonames.iter().all(|soname| prefix.join(soname).exists()) {
        return Ok(());
    }
    if package.sonames.iter().all(|soname| host_resolves(soname)) {
        return Ok(());
    }
    let deb = download::to_memory(client, package.url, package.label).await?;
    let actual = hex(&Sha256::digest(&deb));
    if actual != package.sha256 {
        bail!("checksum mismatch: expected {}, got {}", package.sha256, actual);
    }
    let prefix = prefix.to_path_buf();
    let sonames = package.sonames;
    spawn_blocking(move || unpack_libraries(&deb, sonames, &prefix)).await?
}

fn host_resolves(soname: &str) -> bool {
    let Ok(name) = CString::new(soname) else { return false };
    unsafe {
        let handle = libc::dlopen(name.as_ptr(), libc::RTLD_LAZY | libc::RTLD_LOCAL);
        if handle.is_null() {
            return false;
        }
        libc::dlclose(handle);
    }
    true
}

fn matches_soname(file_name: &str, sonames: &[&str]) -> bool {
    sonames.iter().any(|soname| file_name.starts_with(soname))
}

fn unpack_libraries(deb: &[u8], sonames: &[&str], prefix: &Path) -> Result<()> {
    fs::create_dir_all(prefix).with_context(|| format!("Could not create {}", prefix.display()))?;
    let data = data_tar_xz(deb)?;
    let mut tar = tar::Archive::new(XzDecoder::new(Cursor::new(data)));
    let mut staged = Vec::new();
    let mut links = Vec::new();
    for entry in tar.entries()? {
        let mut entry = entry?;
        let path = entry.path()?.into_owned();
        let Some(name) = path.file_name().map(|n| n.to_string_lossy().into_owned()) else { continue };
        if !matches_soname(&name, sonames) {
            continue;
        }
        let kind = entry.header().entry_type();
        if kind.is_file() {
            let mut bytes = Vec::new();
            entry.read_to_end(&mut bytes)?;
            write_executable(&prefix.join(&name), &bytes)?;
            staged.push(name);
        } else if kind.is_symlink() {
            if let Some(target) = entry.link_name()?.and_then(|t| t.file_name().map(|n| n.to_string_lossy().into_owned())) {
                links.push((name, target));
            }
        }
    }
    if staged.is_empty() {
        return Err(anyhow!("No matching libraries found in package"));
    }
    for (name, target) in links {
        let link = prefix.join(&name);
        if staged.contains(&target) && fs::symlink_metadata(&link).is_err() {
            symlink(&target, &link).with_context(|| format!("Could not link {}", link.display()))?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::game::deb::tests::{deb, xz_tar};
    use crate::testing::{scratch_dir, serve, Reply};

    #[test]
    fn the_real_loader_answers_for_libc_and_not_for_nonsense() {
        assert!(host_resolves("libc.so.6"));
        assert!(!host_resolves("libprojectx-made-up.so.42"));
    }

    #[test]
    fn an_empty_or_missing_prefix_is_not_provisioned() {
        let dir = scratch_dir("nativedeps-prefix");
        assert_eq!(provisioned_prefix(&dir), None);
        fs::create_dir_all(prefix(&dir)).unwrap();
        assert_eq!(provisioned_prefix(&dir), None);
        fs::write(prefix(&dir).join("libssl.so.1.1"), b"").unwrap();
        assert_eq!(provisioned_prefix(&dir), Some(prefix(&dir)));
    }

    #[test]
    fn sonames_match_versioned_files_only_of_their_own_library() {
        let sonames = ["libgtk-x11-2.0.so.0"];
        assert!(matches_soname("libgtk-x11-2.0.so.0", &sonames));
        assert!(matches_soname("libgtk-x11-2.0.so.0.2400.33", &sonames));
        assert!(!matches_soname("libgtk-3.so.0", &sonames));
    }

    #[test]
    fn libraries_and_their_links_are_staged_flat() {
        let dir = scratch_dir("nativedeps-unpack");
        let data = xz_tar(
            &[("./usr/lib/x86_64-linux-gnu/libgtk-x11-2.0.so.0.2400.33", b"lib"), ("./usr/share/doc/readme", b"doc")],
            &[("./usr/lib/x86_64-linux-gnu/libgtk-x11-2.0.so.0", "libgtk-x11-2.0.so.0.2400.33")],
        );
        let package = deb(&[("debian-binary", b"2.0\n".to_vec()), ("data.tar.xz", data)]);
        unpack_libraries(&package, &["libgtk-x11-2.0.so.0"], &dir).unwrap();
        assert_eq!(fs::read(dir.join("libgtk-x11-2.0.so.0.2400.33")).unwrap(), b"lib");
        assert_eq!(fs::read_link(dir.join("libgtk-x11-2.0.so.0")).unwrap(), PathBuf::from("libgtk-x11-2.0.so.0.2400.33"));
        assert!(!dir.join("readme").exists());
    }

    #[tokio::test]
    async fn a_checksum_mismatch_writes_nothing_and_a_staged_package_asks_nothing() {
        let server = serve(|_| Reply::ok(b"not the package".to_vec()));
        let url: &'static str = Box::leak(server.url("/p.deb").into_boxed_str());
        let package = Package { label: "test", sonames: &["libprojectx-test.so.9"], url, sha256: "00" };
        let dir = scratch_dir("nativedeps-mismatch");
        let error = ensure_package(&Client::new(), &package, &dir).await.unwrap_err();
        assert!(error.to_string().contains("checksum mismatch"));
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 0);

        fs::write(dir.join("libprojectx-test.so.9"), b"").unwrap();
        ensure_package(&Client::new(), &package, &dir).await.unwrap();
        assert_eq!(server.hits().len(), 1);
    }
}
