use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::process;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use reqwest::{Client, Response};
use sha2::{Digest, Sha256};
use tokio::fs::File;
use tokio::io::AsyncWriteExt;
use tokio::time::timeout;

pub const IDLE_TIMEOUT: Duration = Duration::from_secs(60);
const CEILING: Duration = Duration::from_secs(6 * 60 * 60);
const MIB: u64 = 1024 * 1024;
const PROGRESS_STEP: u64 = 8 * MIB;

pub struct TempFile {
    path: PathBuf,
}

impl TempFile {
    pub fn beside(dir: &Path, name: &str) -> TempFile {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let serial = NEXT.fetch_add(1, Ordering::Relaxed);
        TempFile { path: dir.join(format!(".{name}.{}.{serial}.part", process::id())) }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn persist(self, target: &Path) -> io::Result<()> {
        fs::rename(&self.path, target)
    }
}

impl Drop for TempFile {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

pub struct Fetch<'a> {
    pub url: &'a str,
    pub file: &'a str,
    pub sha256: &'a str,
    pub label: &'a str,
    pub size_hint: u64,
}

pub async fn to_temp(
    client: &Client,
    fetch: &Fetch<'_>,
    dir: &Path,
    progress: &(dyn Fn(String) + Sync),
) -> Result<TempFile> {
    let mut response = open(client, fetch.url, fetch.file).await?;
    let total = response.content_length().filter(|n| *n > 0).unwrap_or(fetch.size_hint);
    let temp = TempFile::beside(dir, fetch.file);
    let mut out = File::create(temp.path())
        .await
        .with_context(|| format!("Could not create {}", temp.path().display()))?;
    let mut hasher = Sha256::new();
    let mut received = 0u64;
    let mut reported = 0u64;
    while let Some(chunk) = next_chunk(&mut response, fetch.file).await? {
        hasher.update(&chunk);
        out.write_all(&chunk).await.with_context(|| format!("Could not write {}", temp.path().display()))?;
        received += chunk.len() as u64;
        if received - reported >= PROGRESS_STEP {
            reported = received - received % PROGRESS_STEP;
            progress(progress_line(fetch.label, reported, total));
        }
    }
    out.flush().await?;
    out.sync_all().await?;
    drop(out);
    verify(fetch, &hex(&hasher.finalize()))?;
    Ok(temp)
}

pub async fn to_memory(client: &Client, url: &str, what: &str) -> Result<Vec<u8>> {
    let mut response = open(client, url, what).await?;
    let mut body = Vec::with_capacity(response.content_length().unwrap_or(0).min(256 * MIB) as usize);
    while let Some(chunk) = next_chunk(&mut response, what).await? {
        body.extend_from_slice(&chunk);
    }
    Ok(body)
}

async fn open(client: &Client, url: &str, what: &str) -> Result<Response> {
    let request = client.get(url).timeout(CEILING).send();
    let response = timeout(IDLE_TIMEOUT, request)
        .await
        .map_err(|_| anyhow!("{what}: the server did not answer within {} s", IDLE_TIMEOUT.as_secs()))?
        .with_context(|| format!("Could not download {what}"))?;
    if !response.status().is_success() {
        bail!("Could not download {what}: {} answered {}", url, response.status());
    }
    Ok(response)
}

async fn next_chunk(response: &mut Response, what: &str) -> Result<Option<bytes::Bytes>> {
    timeout(IDLE_TIMEOUT, response.chunk())
        .await
        .map_err(|_| anyhow!("{what}: the download stalled for {} s", IDLE_TIMEOUT.as_secs()))?
        .with_context(|| format!("The download of {what} broke off"))
}

fn verify(fetch: &Fetch<'_>, actual: &str) -> Result<()> {
    let expected = fetch.sha256.trim();
    if expected.is_empty() || expected.eq_ignore_ascii_case(actual) {
        return Ok(());
    }
    bail!("Checksum mismatch for {} (expected {}, got {})", fetch.file, expected, actual)
}

fn progress_line(label: &str, received: u64, total: u64) -> String {
    let mb = |bytes: u64| (bytes + MIB / 2) / MIB;
    if total > 0 {
        format!("Downloading {label}... {} MB of {} MB", mb(received), mb(total))
    } else {
        format!("Downloading {label}... {} MB", mb(received))
    }
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{scratch_dir, serve, Reply};
    use std::io::Read;
    use std::sync::Mutex;
    use std::thread;

    fn files_in(dir: &Path) -> Vec<String> {
        fs::read_dir(dir).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect()
    }

    #[tokio::test]
    async fn a_verified_download_reports_progress_every_eight_mebibytes() {
        let body = vec![7u8; (17 * MIB) as usize];
        let sha = hex(&Sha256::digest(&body));
        let served = body.clone();
        let server = serve(move |_| Reply::ok(served.clone()));
        let dir = scratch_dir("download-progress");
        let lines = Mutex::new(Vec::new());
        let progress = |line: String| lines.lock().unwrap().push(line);
        let url = server.url("/big");
        let fetch = Fetch { url: &url, file: "big.bin", sha256: &sha.to_uppercase(), label: "engine", size_hint: 0 };
        let temp = to_temp(&Client::new(), &fetch, &dir, &progress).await.unwrap();
        temp.persist(&dir.join("big.bin")).unwrap();
        assert_eq!(fs::read(dir.join("big.bin")).unwrap().len(), body.len());
        assert_eq!(*lines.lock().unwrap(), vec!["Downloading engine... 8 MB of 17 MB", "Downloading engine... 16 MB of 17 MB"]);
        assert_eq!(files_in(&dir), vec!["big.bin"]);
    }

    #[tokio::test]
    async fn a_checksum_mismatch_leaves_nothing_behind() {
        let server = serve(|_| Reply::ok(b"not what was published".to_vec()));
        let dir = scratch_dir("download-mismatch");
        let url = server.url("/x");
        let fetch = Fetch { url: &url, file: "x.jar", sha256: &"ab".repeat(32), label: "x", size_hint: 0 };
        let error = to_temp(&Client::new(), &fetch, &dir, &|_| {}).await.err().unwrap();
        assert!(error.to_string().starts_with("Checksum mismatch for x.jar"), "{error}");
        assert!(files_in(&dir).is_empty());
    }

    #[tokio::test]
    async fn a_refused_download_names_the_status_and_leaves_nothing() {
        let server = serve(|_| Reply::status(404, "gone"));
        let dir = scratch_dir("download-404");
        let url = server.url("/x");
        let fetch = Fetch { url: &url, file: "x.jar", sha256: "", label: "x", size_hint: 0 };
        let error = to_temp(&Client::new(), &fetch, &dir, &|_| {}).await.err().unwrap();
        assert!(error.to_string().contains("404"));
        assert!(files_in(&dir).is_empty());
    }

    #[tokio::test]
    async fn a_stream_that_breaks_off_leaves_no_part_file() {
        use std::io::Write;
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let mut buf = [0u8; 1024];
                let _ = stream.read(&mut buf);
                let _ = stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\npartial");
            }
        });
        let dir = scratch_dir("download-broken");
        let url = format!("http://127.0.0.1:{port}/x");
        let fetch = Fetch { url: &url, file: "x.bin", sha256: "", label: "x", size_hint: 0 };
        assert!(to_temp(&Client::new(), &fetch, &dir, &|_| {}).await.is_err());
        assert!(files_in(&dir).is_empty());
    }

    #[test]
    fn temporary_names_are_unique_per_download() {
        let dir = Path::new("d");
        assert_ne!(TempFile::beside(dir, "a").path(), TempFile::beside(dir, "a").path());
    }
}
