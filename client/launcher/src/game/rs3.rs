use std::fs;
use std::path::{Path, PathBuf};
#[cfg(not(target_os = "linux"))]
use std::process::Command;

use anyhow::{anyhow, bail, Context, Result};
use reqwest::Client;
use sha2::{Digest, Sha256};
use url::Url;

use crate::download::{self, hex};
use crate::game::process::host_binary_type;
use crate::game::renderer::Renderer;

pub const DEFAULT_CONFIG_URI: &str = "https://www.runescape.com/k=5/l=0/jav_config.ws";
pub const LOGIN_RSA_PARAM: &str = "99";
pub const JS5_RSA_PARAM: &str = "100";

const PACKAGE_ROOT: &str = "https://content.runescape.com/downloads/ubuntu/";
const PACKAGES_INDEX: &str = "dists/trusty/non-free/binary-amd64/Packages";
const PACKAGE_NAME: &str = "runescape-launcher";
#[cfg(not(target_os = "linux"))]
const WINDOWS_INSTALLER: &str = "https://content.runescape.com/downloads/windows/RuneScape-Setup.exe";
#[cfg(target_os = "macos")]
const MAC_IMAGE: &str = "https://content.runescape.com/downloads/osx/RuneScape.dmg";
#[cfg(target_os = "macos")]
const MAC_INNER_BINARY: &str = "RuneScape/RuneScape.app/Contents/MacOS/RuneScape";
#[cfg(windows)]
const EMBEDDED_INNOEXTRACT: &[u8] = include_bytes!("../../vendor/innoextract/innoextract.exe");
#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub fn with_host_binary_type(config_uri: &str, renderer: Renderer) -> String {
    let Ok(mut url) = Url::parse(config_uri) else { return config_uri.to_string() };
    if url.query_pairs().any(|(key, _)| key == "binaryType") {
        return config_uri.to_string();
    }
    url.query_pairs_mut().append_pair("binaryType", &host_binary_type(renderer).to_string());
    url.to_string()
}

pub async fn fetch_jav_config_params(client: &Client, config_uri: &str) -> Result<Vec<(String, String)>> {
    let response = client.get(config_uri).send().await.with_context(|| format!("Could not reach {config_uri}"))?;
    if !response.status().is_success() {
        bail!("{config_uri} answered {}", response.status());
    }
    let body = response.text().await.with_context(|| format!("Could not read {config_uri}"))?;
    Ok(parse_params(&body))
}

fn parse_params(body: &str) -> Vec<(String, String)> {
    body.lines()
        .filter_map(|line| line.trim_end_matches('\r').strip_prefix("param="))
        .filter_map(|entry| entry.split_once('='))
        .map(|(key, value)| (key.to_string(), value.to_string()))
        .collect()
}

pub fn extract_modulus(params: &[(String, String)], param: &str) -> Option<String> {
    params.iter().find(|(key, _)| key == param).map(|(_, value)| value.clone())
}

#[derive(Debug)]
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub struct PackageInfo {
    pub filename: String,
    pub sha256: String,
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub async fn fetch_package_info(client: &Client) -> Result<PackageInfo> {
    let url = format!("{PACKAGE_ROOT}{PACKAGES_INDEX}");
    let index = download::to_memory(client, &url, "the RuneScape package index").await?;
    parse_package_index(&String::from_utf8_lossy(&index))
}

fn parse_package_index(index: &str) -> Result<PackageInfo> {
    let index = index.replace("\r\n", "\n");
    let stanza = index
        .split("\n\n")
        .map(|stanza| stanza_fields(stanza))
        .find(|fields| field(fields, "Package") == Some(PACKAGE_NAME))
        .ok_or_else(|| anyhow!("The package index has no {PACKAGE_NAME}"))?;
    let filename = field(&stanza, "Filename").ok_or_else(|| anyhow!("{PACKAGE_NAME} has no Filename in the index"))?;
    let sha256 = field(&stanza, "SHA256").ok_or_else(|| anyhow!("{PACKAGE_NAME} has no SHA256 in the index"))?;
    Ok(PackageInfo { filename: filename.to_string(), sha256: sha256.to_string() })
}

fn stanza_fields(stanza: &str) -> Vec<(String, String)> {
    stanza
        .lines()
        .map(|line| line.trim_end_matches('\r'))
        .filter_map(|line| line.split_once(": "))
        .map(|(key, value)| (key.trim().to_string(), value.trim().to_string()))
        .collect()
}

fn field<'a>(fields: &'a [(String, String)], name: &str) -> Option<&'a str> {
    fields.iter().find(|(key, _)| key == name).map(|(_, value)| value.as_str())
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn is_up_to_date(hash_path: &Path, expected_hash: &str) -> bool {
    fs::read_to_string(hash_path).is_ok_and(|stored| stored.trim() == expected_hash)
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub async fn download_deb(client: &Client, filename: &str) -> Result<bytes::Bytes> {
    let url = format!("{PACKAGE_ROOT}{}", filename.trim_start_matches('/'));
    Ok(download::to_memory(client, &url, filename).await?.into())
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn verify_hash(data: &[u8], expected: &str) -> bool {
    hex(&Sha256::digest(data)) == expected
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn save_hash(hash_path: &Path, hash: &str) -> Result<()> {
    fs::write(hash_path, hash).with_context(|| format!("Could not write {}", hash_path.display()))
}

pub async fn acquire_host_launcher(client: &Client, out: &Path) -> Result<()> {
    acquire(client, out).await
}

#[cfg(target_os = "linux")]
async fn acquire(client: &Client, out: &Path) -> Result<()> {
    use crate::game::deb::extract_rs3_binary;
    use tokio::task::spawn_blocking;
    let package = fetch_package_info(client).await?;
    let deb = download_deb(client, &package.filename).await?;
    if !verify_hash(&deb, &package.sha256) {
        bail!("{} does not match the checksum in the package index", package.filename);
    }
    if let Some(parent) = out.parent() {
        fs::create_dir_all(parent)?;
    }
    let out = out.to_path_buf();
    spawn_blocking(move || extract_rs3_binary(deb, &out)).await?
}

#[cfg(not(target_os = "linux"))]
struct Scratch(PathBuf);

#[cfg(not(target_os = "linux"))]
impl Scratch {
    fn beside(out: &Path, name: &str) -> Result<Scratch> {
        let parent = out.parent().ok_or_else(|| anyhow!("{} has no folder", out.display()))?;
        let dir = parent.join(name);
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).with_context(|| format!("Could not create {}", dir.display()))?;
        Ok(Scratch(dir))
    }
}

#[cfg(not(target_os = "linux"))]
impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[cfg(not(target_os = "linux"))]
async fn download_into(client: &Client, url: &str, target: &Path) -> Result<()> {
    let bytes = download::to_memory(client, url, url).await?;
    fs::write(target, bytes).with_context(|| format!("Could not write {}", target.display()))
}

#[cfg(not(target_os = "linux"))]
fn move_into_place(found: &Path, out: &Path) -> Result<()> {
    if let Some(parent) = out.parent() {
        fs::create_dir_all(parent)?;
    }
    if fs::rename(found, out).is_err() {
        fs::copy(found, out).with_context(|| format!("Could not copy {} to {}", found.display(), out.display()))?;
    }
    Ok(())
}

#[cfg(not(target_os = "linux"))]
fn run_tool(command: &mut Command, tool: &str) -> Result<()> {
    hide_console(command);
    let output = command.output().with_context(|| format!("Could not run {tool}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        if stderr.is_empty() {
            bail!("{tool} failed ({})", output.status);
        }
        bail!("{tool} failed ({}): {stderr}", output.status);
    }
    Ok(())
}

#[cfg(windows)]
fn hide_console(command: &mut Command) {
    use std::os::windows::process::CommandExt;
    command.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(all(not(windows), not(target_os = "linux")))]
fn hide_console(_command: &mut Command) {}

#[cfg(windows)]
async fn acquire(client: &Client, out: &Path) -> Result<()> {
    acquire_from_installer(client, out).await
}

#[cfg(not(target_os = "linux"))]
#[cfg_attr(target_os = "macos", allow(dead_code))]
async fn acquire_from_installer(client: &Client, out: &Path) -> Result<()> {
    let scratch = Scratch::beside(out, ".rs3windows.extract.tmp")?;
    let extractor = innoextract(&scratch.0)?;
    let installer = scratch.0.join("RuneScape-Setup.exe");
    download_into(client, WINDOWS_INSTALLER, &installer).await?;
    run_tool(
        Command::new(&extractor).args(["-e", "--progress=0", "--color=0", "-d"]).arg(&scratch.0).arg(&installer),
        "innoextract",
    )?;
    let found = pick_launcher_exe(&exe_files_under(&scratch.0))
        .ok_or_else(|| anyhow!("The RuneScape installer holds no launcher; its layout may have changed"))?;
    move_into_place(&found, out)
}

#[cfg(windows)]
fn innoextract(scratch: &Path) -> Result<PathBuf> {
    let path = scratch.join("innoextract.exe");
    fs::write(&path, EMBEDDED_INNOEXTRACT).with_context(|| format!("Could not write {}", path.display()))?;
    Ok(path)
}

#[cfg(all(not(windows), not(target_os = "linux")))]
fn innoextract(_scratch: &Path) -> Result<PathBuf> {
    tool_on_path(&["innoextract"]).ok_or_else(|| {
        anyhow!(
            "The Windows RuneScape installer is an Inno Setup archive and needs innoextract to unpack. Install it \
             (brew install innoextract), or put rs3windows.exe beside the launcher by hand"
        )
    })
}

#[cfg(target_os = "macos")]
async fn acquire(client: &Client, out: &Path) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    let seven_zip = tool_on_path(&["7z", "7zz", "7za"])
        .ok_or_else(|| anyhow!("Unpacking the RuneScape image needs 7-Zip. Install p7zip (apt install p7zip-full / brew install p7zip)"))?;
    let scratch = Scratch::beside(out, ".rs3mac.extract.tmp")?;
    let image = scratch.0.join("RuneScape.dmg");
    download_into(client, MAC_IMAGE, &image).await?;
    let output_flag = format!("-o{}", scratch.0.display());
    run_tool(Command::new(&seven_zip).arg("e").arg("-y").arg(&image).arg(MAC_INNER_BINARY).arg(output_flag), "7-Zip")?;
    let found = scratch.0.join("RuneScape");
    if !found.is_file() {
        bail!("7-Zip did not unpack {MAC_INNER_BINARY} from the RuneScape image");
    }
    move_into_place(&found, out)?;
    fs::set_permissions(out, fs::Permissions::from_mode(0o755))?;
    Ok(())
}

#[cfg(all(not(windows), not(target_os = "linux")))]
fn tool_on_path(names: &[&str]) -> Option<PathBuf> {
    use std::env;
    let path = env::var_os("PATH")?;
    env::split_paths(&path).find_map(|dir| names.iter().map(|name| dir.join(name)).find(|candidate| candidate.is_file()))
}

#[cfg_attr(target_os = "linux", allow(dead_code))]
fn exe_files_under(dir: &Path) -> Vec<PathBuf> {
    let mut found = Vec::new();
    let mut pending = vec![dir.to_path_buf()];
    while let Some(next) = pending.pop() {
        let Ok(entries) = fs::read_dir(&next) else { continue };
        let mut paths: Vec<PathBuf> = entries.flatten().map(|e| e.path()).collect();
        paths.sort();
        for path in paths {
            if path.is_dir() {
                pending.push(path);
            } else if path.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("exe")) {
                found.push(path);
            }
        }
    }
    found
}

#[cfg_attr(target_os = "linux", allow(dead_code))]
fn pick_launcher_exe(candidates: &[PathBuf]) -> Option<PathBuf> {
    let lower_name = |path: &PathBuf| path.file_name().map(|n| n.to_string_lossy().to_lowercase()).unwrap_or_default();
    candidates.iter().find(|path| lower_name(path) == "rs3windows.exe").cloned().or_else(|| {
        candidates
            .iter()
            .find(|path| {
                let name = lower_name(path);
                (name.contains("runescape") || name.contains("rs3")) && !name.starts_with("unins") && !name.contains("setup")
            })
            .cloned()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{scratch_dir, serve, Reply};

    #[test]
    fn the_package_is_read_from_its_own_stanza() {
        let index = "Package: other\nFilename: pool/other.deb\nSHA256: 111\n\nPackage: runescape-launcher\nVersion: 2.2.12\nFilename: pool/non-free/r/runescape-launcher/runescape-launcher_2.2.12_amd64.deb\nSHA256: abc\n";
        let info = parse_package_index(index).unwrap();
        assert_eq!(info.filename, "pool/non-free/r/runescape-launcher/runescape-launcher_2.2.12_amd64.deb");
        assert_eq!(info.sha256, "abc");
    }

    #[test]
    fn missing_packages_and_fields_are_distinct_errors() {
        assert!(parse_package_index("Package: other\nFilename: x\nSHA256: y\n").unwrap_err().to_string().contains("no runescape-launcher"));
        let no_hash = parse_package_index("Package: runescape-launcher\nFilename: x\n").unwrap_err().to_string();
        assert!(no_hash.contains("SHA256"));
        let no_file = parse_package_index("Package: runescape-launcher\nSHA256: y\n\n").unwrap_err().to_string();
        assert!(no_file.contains("Filename"));
        let other_first = "Package: other\nSHA256: wrong\n\nPackage: runescape-launcher\nFilename: f\n";
        assert!(parse_package_index(other_first).is_err());
    }

    #[test]
    fn the_binary_type_is_added_once_and_a_given_one_wins() {
        let added = with_host_binary_type("https://www.runescape.com/k=5/l=0/jav_config.ws", Renderer::OpenGl);
        assert!(added.ends_with(&format!("jav_config.ws?binaryType={}", host_binary_type(Renderer::OpenGl))));
        let extended = with_host_binary_type("http://h:8829/jav_config.ws?x=1", Renderer::Vulkan);
        assert!(extended.ends_with(&format!("?x=1&binaryType={}", host_binary_type(Renderer::Vulkan))));
        let given = "http://h/jav_config.ws?binaryType=7";
        assert_eq!(with_host_binary_type(given, Renderer::Vulkan), given);
        assert_eq!(with_host_binary_type("not a url", Renderer::OpenGl), "not a url");
    }

    #[test]
    fn config_params_keep_their_order_and_inner_equals() {
        let params = parse_params("title=RuneScape\r\nparam=99=abc=def\r\nparam=100=00ff\nparam=99=second\nmsg=hello\n");
        assert_eq!(params[0], ("99".to_string(), "abc=def".to_string()));
        assert_eq!(params.len(), 3);
        assert_eq!(extract_modulus(&params, LOGIN_RSA_PARAM).as_deref(), Some("abc=def"));
        assert_eq!(extract_modulus(&params, JS5_RSA_PARAM).as_deref(), Some("00ff"));
        assert_eq!(extract_modulus(&params, "5"), None);
    }

    #[tokio::test]
    async fn a_config_server_error_page_is_an_error() {
        let server = serve(|_| Reply::status(500, "param=99=nope"));
        assert!(fetch_jav_config_params(&Client::new(), &server.url("/jav_config.ws")).await.is_err());
    }

    #[test]
    fn the_stored_hash_is_compared_trimmed() {
        let dir = scratch_dir("rs3-hash");
        let path = dir.join("rs3linux.sha256");
        assert!(!is_up_to_date(&path, "abc"));
        fs::write(&path, "abc\n").unwrap();
        assert!(is_up_to_date(&path, "abc"));
        save_hash(&path, "def").unwrap();
        assert!(is_up_to_date(&path, "def"));
        assert!(verify_hash(b"", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
    }

    #[test]
    fn the_installer_launcher_is_picked_by_name() {
        let paths = |names: &[&str]| names.iter().map(PathBuf::from).collect::<Vec<_>>();
        assert_eq!(pick_launcher_exe(&paths(&["app/unins000.exe", "app/RuneScape.exe", "app/RS3Windows.EXE"])), Some(PathBuf::from("app/RS3Windows.EXE")));
        assert_eq!(pick_launcher_exe(&paths(&["app/unins000.exe", "RuneScape-Setup.exe", "app/RuneScape.exe"])), Some(PathBuf::from("app/RuneScape.exe")));
        assert_eq!(pick_launcher_exe(&paths(&["app/unins000.exe", "tmp/helper.exe"])), None);
    }

    #[test]
    fn executables_are_found_in_nested_folders_case_insensitively() {
        let dir = scratch_dir("rs3-exe-scan");
        fs::create_dir_all(dir.join("app").join("bin")).unwrap();
        fs::write(dir.join("app").join("bin").join("RuneScape.EXE"), b"").unwrap();
        fs::write(dir.join("app").join("readme.txt"), b"").unwrap();
        let found = exe_files_under(&dir);
        assert_eq!(found.len(), 1);
        assert!(found[0].ends_with("RuneScape.EXE"));
    }

    #[cfg(windows)]
    #[tokio::test]
    async fn the_scratch_folder_is_removed_when_the_download_fails() {
        let dir = scratch_dir("rs3-scratch");
        let out = dir.join("rs3windows.exe");
        let scratch = Scratch::beside(&out, ".rs3windows.extract.tmp").unwrap();
        use crate::testing::closed_port;
        let unreachable = format!("http://127.0.0.1:{}/setup.exe", closed_port());
        assert!(download_into(&Client::new(), &unreachable, &scratch.0.join("x")).await.is_err());
        drop(scratch);
        assert!(!dir.join(".rs3windows.extract.tmp").exists());
    }
}
