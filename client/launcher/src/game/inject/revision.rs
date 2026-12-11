use std::fmt;
use std::fs::{self, File};
use std::path::Path;

use anyhow::{bail, Context, Result};
use zip::ZipArchive;

use crate::engine::installed_engine_jar;

const VULKAN: &str = "vulkan";
const OPENGL: &str = "opengl";
const BUILD_MARKER: &[u8] = b"RS2Engine-";
const MINOR_MARKER: &[u8] = b"-NXT-";
const VULKAN_TAG: &[u8] = b"NXT-Windows-64-Vulkan";
const TABLE_DIR: &str = "offsets/";
const TABLE_SUFFIX: &str = ".json";
const VULKAN_SUFFIX: &str = "-vulkan";

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Revision {
    pub build: String,
    pub renderer: &'static str,
}

impl fmt::Display for Revision {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} ({})", self.build, self.renderer)
    }
}

pub fn client_revision(bytes: &[u8]) -> Option<Revision> {
    let build = marker_builds(bytes).next()?;
    let renderer = if contains(bytes, VULKAN_TAG) { VULKAN } else { OPENGL };
    Some(Revision { build, renderer })
}

pub fn read_client_revision(client_exe: &Path) -> Option<Revision> {
    fs::read(client_exe).ok().and_then(|bytes| client_revision(&bytes))
}

pub fn engine_revisions(jar: &Path) -> Result<Vec<Revision>> {
    let file = File::open(jar).with_context(|| format!("could not open {}", jar.display()))?;
    let archive = ZipArchive::new(file).with_context(|| format!("{} is not a jar", jar.display()))?;
    let mut revisions: Vec<Revision> =
        archive.file_names().filter_map(|name| name.ok().and_then(|name| table_revision(&name))).collect();
    revisions.sort();
    revisions.dedup();
    Ok(revisions)
}

pub fn guard(client_exe: &Path, engine_home: &Path) -> Result<()> {
    let Some(client) = read_client_revision(client_exe) else {
        log::warn!(
            "Could not read the game client's version from {}; loading without the version check",
            client_exe.display()
        );
        return Ok(());
    };
    let supported = match supported_revisions(engine_home) {
        Some(supported) => supported,
        None => return Ok(()),
    };
    if supported.contains(&client) {
        return Ok(());
    }
    bail!(refusal(&client, &supported))
}

pub fn engine_has_renderer(engine_home: &Path, renderer: &str) -> bool {
    match supported_revisions(engine_home) {
        Some(supported) => supported.iter().any(|revision| revision.renderer == renderer),
        None => true,
    }
}

fn supported_revisions(engine_home: &Path) -> Option<Vec<Revision>> {
    let Some(jar) = installed_engine_jar(engine_home) else {
        log::warn!("No engine jar in {}; skipping the client version check", engine_home.display());
        return None;
    };
    match engine_revisions(&jar) {
        Ok(supported) if !supported.is_empty() => Some(supported),
        Ok(_) => {
            log::warn!("{} lists no supported client versions; skipping the client version check", jar.display());
            None
        }
        Err(e) => {
            log::warn!("Could not read the supported client versions: {e:#}; skipping the check");
            None
        }
    }
}

fn refusal(client: &Revision, supported: &[Revision]) -> String {
    let list: Vec<String> = supported.iter().map(Revision::to_string).collect();
    format!(
        "Project X is out of date for this game client, so it was not loaded.\n\
         Game client version: {client}\n\
         Versions this Project X supports: {}\n\
         Loading it anyway would hook the wrong places in the game and crash it. Restart the launcher to get the \
         newest Project X. If the game updated today, an update for this version may not be out yet; try again later.",
        list.join(", ")
    )
}

fn table_revision(entry: &str) -> Option<Revision> {
    let name = entry.strip_prefix(TABLE_DIR)?.strip_suffix(TABLE_SUFFIX)?;
    if name.contains('/') {
        return None;
    }
    let (name, renderer) = match name.strip_suffix(VULKAN_SUFFIX) {
        Some(stripped) => (stripped, VULKAN),
        None => (name, OPENGL),
    };
    let mut groups = name.rsplit('-');
    let minor = groups.next().filter(|group| is_number(group))?;
    let major = groups.next().filter(|group| is_number(group))?;
    Some(Revision { build: format!("{major}-{minor}"), renderer })
}

fn marker_builds(bytes: &[u8]) -> impl Iterator<Item = String> + '_ {
    occurrences(bytes, BUILD_MARKER).filter_map(move |at| build_after(&bytes[at + BUILD_MARKER.len()..]))
}

fn build_after(rest: &[u8]) -> Option<String> {
    let major = leading_digits(rest);
    let rest = rest[major.len()..].strip_prefix(MINOR_MARKER)?;
    let minor = leading_digits(rest);
    if major.is_empty() || minor.is_empty() {
        return None;
    }
    Some(format!("{}-{}", ascii(major), ascii(minor)))
}

fn leading_digits(bytes: &[u8]) -> &[u8] {
    let end = bytes.iter().position(|b| !b.is_ascii_digit()).unwrap_or(bytes.len());
    &bytes[..end]
}

fn ascii(digits: &[u8]) -> String {
    digits.iter().map(|&b| char::from(b)).collect()
}

fn is_number(text: &str) -> bool {
    !text.is_empty() && text.bytes().all(|b| b.is_ascii_digit())
}

fn occurrences<'a>(haystack: &'a [u8], needle: &'a [u8]) -> impl Iterator<Item = usize> + 'a {
    haystack.windows(needle.len()).enumerate().filter(move |(_, window)| *window == needle).map(|(at, _)| at)
}

fn contains(haystack: &[u8], needle: &[u8]) -> bool {
    occurrences(haystack, needle).next().is_some()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;
    use std::io::Write;
    use std::path::PathBuf;
    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    fn revision(build: &str, renderer: &'static str) -> Revision {
        Revision { build: build.into(), renderer }
    }

    fn engine_home(label: &str, tables: &[&str]) -> PathBuf {
        let home = scratch_dir(label);
        let mut zip = ZipWriter::new(File::create(home.join("projectx-engine-1.2.0.jar")).unwrap());
        for name in tables {
            zip.start_file(*name, SimpleFileOptions::default()).unwrap();
            zip.write_all(b"{}").unwrap();
        }
        zip.finish().unwrap();
        home
    }

    fn client_file(home: &Path, bytes: &[u8]) -> PathBuf {
        let path = home.join("rs2client");
        fs::write(&path, bytes).unwrap();
        path
    }

    #[test]
    fn revisions_display_as_build_and_renderer() {
        assert_eq!(revision("949-4", OPENGL).to_string(), "949-4 (opengl)");
    }

    #[test]
    fn table_names_give_build_and_renderer() {
        assert_eq!(table_revision("offsets/windows-x86_64-950-1-vulkan.json"), Some(revision("950-1", VULKAN)));
        assert_eq!(table_revision("offsets/linux-x86_64-949-4.json"), Some(revision("949-4", OPENGL)));
        assert_eq!(table_revision("offsets/index.json"), None);
        assert_eq!(table_revision("offsets/linux-x86_64-949-x.json"), None);
        assert_eq!(table_revision("other/linux-x86_64-949-4.json"), None);
    }

    #[test]
    fn the_platform_tag_tells_the_renderers_apart() {
        let opengl = b"..RS2Engine-950-NXT-1..NXT-Linux-64..";
        let vulkan = b"..RS2Engine-950-NXT-1..NXT-Windows-64-Vulkan..";
        assert_eq!(client_revision(opengl), Some(revision("950-1", OPENGL)));
        assert_eq!(client_revision(vulkan), Some(revision("950-1", VULKAN)));
    }

    #[test]
    fn malformed_markers_give_no_revision() {
        assert_eq!(client_revision(b"no marker here"), None);
        assert_eq!(client_revision(b"RS2Engine-950-1"), None);
        assert_eq!(client_revision(b"RS2Engine--NXT-1"), None);
        assert_eq!(client_revision(b"RS2Engine-950-NXT-"), None);
        assert_eq!(client_revision(b"trailing RS2Engine-"), None);
    }

    #[test]
    fn a_marker_at_the_end_of_the_buffer_is_read() {
        assert_eq!(client_revision(b"xxRS2Engine-951-NXT-12"), Some(revision("951-12", OPENGL)));
    }

    #[test]
    fn a_later_valid_marker_is_used_when_the_first_is_broken() {
        assert_eq!(client_revision(b"RS2Engine-x RS2Engine-949-NXT-4"), Some(revision("949-4", OPENGL)));
    }

    #[test]
    fn jar_tables_are_sorted_and_unique() {
        let home = engine_home(
            "revision-jar",
            &[
                "offsets/windows-x86_64-950-1-vulkan.json",
                "offsets/linux-x86_64-949-4.json",
                "offsets/index.json",
                "offsets/windows-x86_64-949-4.json",
                "META-INF/MANIFEST.MF",
            ],
        );
        let jar = installed_engine_jar(&home).unwrap();
        assert_eq!(engine_revisions(&jar).unwrap(), vec![revision("949-4", OPENGL), revision("950-1", VULKAN)]);
    }

    #[test]
    fn the_guard_passes_without_evidence() {
        let home = engine_home("revision-guard-evidence", &["offsets/linux-x86_64-949-4.json"]);
        assert!(guard(&client_file(&home, b"no marker"), &home).is_ok());
        assert!(guard(&home.join("missing-client"), &home).is_ok());

        let empty = scratch_dir("revision-guard-nojar");
        assert!(guard(&client_file(&empty, b"RS2Engine-951-NXT-1"), &empty).is_ok());

        let tableless = engine_home("revision-guard-tableless", &["offsets/index.json"]);
        assert!(guard(&client_file(&tableless, b"RS2Engine-951-NXT-1"), &tableless).is_ok());
    }

    #[test]
    fn the_guard_passes_on_an_exact_match() {
        let home = engine_home("revision-guard-match", &["offsets/windows-x86_64-950-1-vulkan.json"]);
        let client = client_file(&home, b"RS2Engine-950-NXT-1 NXT-Windows-64-Vulkan");
        assert!(guard(&client, &home).is_ok());
    }

    #[test]
    fn the_guard_refuses_another_renderer_or_build() {
        let home = engine_home(
            "revision-guard-refuse",
            &["offsets/linux-x86_64-949-4.json", "offsets/windows-x86_64-950-1.json"],
        );
        let other_renderer = client_file(&home, b"RS2Engine-950-NXT-1 NXT-Windows-64-Vulkan");
        let message = guard(&other_renderer, &home).unwrap_err().to_string();
        assert!(message.contains("950-1 (vulkan)"), "{message}");
        assert!(message.contains("949-4 (opengl), 950-1 (opengl)"), "{message}");
        assert!(message.contains("out of date"), "{message}");
        assert!(!message.contains("gradlew"), "{message}");

        let other_build = client_file(&home, b"RS2Engine-951-NXT-1");
        assert!(guard(&other_build, &home).is_err());
    }

    #[test]
    fn renderer_coverage_defaults_to_yes_without_evidence() {
        assert!(engine_has_renderer(&scratch_dir("revision-renderer-nojar"), VULKAN));
        assert!(engine_has_renderer(&engine_home("revision-renderer-tableless", &["offsets/index.json"]), VULKAN));
        let opengl_only = engine_home("revision-renderer-opengl", &["offsets/linux-x86_64-949-4.json"]);
        assert!(!engine_has_renderer(&opengl_only, VULKAN));
        assert!(engine_has_renderer(&opengl_only, OPENGL));
    }
}
