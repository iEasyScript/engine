use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use serde::{Deserialize, Deserializer, Serialize};

const CRASH_MARKER: &str = "vulkan-launch-crashed";
const CRASH_MEMORY: Duration = Duration::from_secs(14 * 24 * 60 * 60);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Renderer {
    Vulkan,
    OpenGl,
}

impl Renderer {
    pub fn tag(self) -> &'static str {
        match self {
            Renderer::Vulkan => "vulkan",
            Renderer::OpenGl => "opengl",
        }
    }
}

impl fmt::Display for Renderer {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Renderer::Vulkan => "Vulkan",
            Renderer::OpenGl => "OpenGL",
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize)]
pub enum RendererPref {
    #[default]
    Auto,
    Vulkan,
    OpenGl,
}

impl<'de> Deserialize<'de> for RendererPref {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let name = String::deserialize(deserializer)?;
        Ok(match name.as_str() {
            "Auto" => RendererPref::Auto,
            "Vulkan" => RendererPref::Vulkan,
            "OpenGl" | "OpenGL" => RendererPref::OpenGl,
            other => {
                log::warn!("Unknown renderer preference {other:?} in config.json; using Auto");
                RendererPref::Auto
            }
        })
    }
}

pub fn resolve(pref: RendererPref, engine_has_vulkan_table: bool, vulkan_launch_crashed: bool) -> Renderer {
    decide(pref, engine_has_vulkan_table, vulkan_launch_crashed, cfg!(windows), host_supports_vulkan)
}

fn decide(
    pref: RendererPref,
    engine_has_vulkan_table: bool,
    vulkan_launch_crashed: bool,
    windows: bool,
    host_supports_vulkan: impl FnOnce() -> bool,
) -> Renderer {
    if !windows {
        if pref == RendererPref::Vulkan {
            log::warn!("Only the Windows client has a Vulkan build; using OpenGL");
        }
        return Renderer::OpenGl;
    }
    match pref {
        RendererPref::OpenGl => Renderer::OpenGl,
        RendererPref::Vulkan => Renderer::Vulkan,
        RendererPref::Auto if !engine_has_vulkan_table => {
            log::info!("The installed engine has no Vulkan offsets for this client; using OpenGL");
            Renderer::OpenGl
        }
        RendererPref::Auto if !host_supports_vulkan() => {
            log::info!("No usable Vulkan driver on this PC; using OpenGL");
            Renderer::OpenGl
        }
        RendererPref::Auto if vulkan_launch_crashed => {
            log::info!("The Vulkan client crashed on start recently; using OpenGL");
            Renderer::OpenGl
        }
        RendererPref::Auto => Renderer::Vulkan,
    }
}

pub fn resolve_for(pref: RendererPref, engine_home: Option<&Path>, auto_inject: bool, data_dir: &Path) -> Renderer {
    let table = match engine_home.filter(|_| auto_inject) {
        Some(home) => engine_has_vulkan_table(home),
        None => true,
    };
    resolve(pref, table, crash_is_recent(data_dir, SystemTime::now()))
}

#[cfg(any(target_os = "linux", windows))]
fn engine_has_vulkan_table(home: &Path) -> bool {
    use crate::game::inject::revision::engine_has_renderer;
    engine_has_renderer(home, Renderer::Vulkan.tag())
}

#[cfg(not(any(target_os = "linux", windows)))]
fn engine_has_vulkan_table(_home: &Path) -> bool {
    false
}

fn marker(data_dir: &Path) -> PathBuf {
    data_dir.join(CRASH_MARKER)
}

pub fn note_vulkan_launch_crash(data_dir: &Path) {
    if let Err(e) = fs::write(marker(data_dir), b"") {
        log::warn!("Could not remember the Vulkan start crash: {e}");
    }
}

fn crash_is_recent(data_dir: &Path, now: SystemTime) -> bool {
    fs::metadata(marker(data_dir))
        .and_then(|m| m.modified())
        .ok()
        .and_then(|written| now.duration_since(written).ok())
        .is_some_and(|age| age < CRASH_MEMORY)
}

#[cfg(windows)]
fn host_supports_vulkan() -> bool {
    use windows_sys::Win32::Foundation::FreeLibrary;
    use windows_sys::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryW};
    let name: Vec<u16> = "vulkan-1.dll".encode_utf16().chain(Some(0)).collect();
    unsafe {
        let module = LoadLibraryW(name.as_ptr());
        if module.is_null() {
            return false;
        }
        let entry = GetProcAddress(module, c"vkGetInstanceProcAddr".as_ptr().cast());
        FreeLibrary(module);
        entry.is_some()
    }
}

#[cfg(not(windows))]
fn host_supports_vulkan() -> bool {
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;

    fn on_windows(pref: RendererPref, table: bool, crashed: bool) -> Renderer {
        decide(pref, table, crashed, true, || true)
    }

    #[test]
    fn windows_choices_follow_preference_tables_drivers_and_crashes() {
        assert_eq!(on_windows(RendererPref::OpenGl, true, false), Renderer::OpenGl);
        assert_eq!(on_windows(RendererPref::Auto, false, false), Renderer::OpenGl);
        assert_eq!(on_windows(RendererPref::Auto, true, true), Renderer::OpenGl);
        assert_eq!(on_windows(RendererPref::Vulkan, false, true), Renderer::Vulkan);
        assert_eq!(on_windows(RendererPref::Auto, true, false), Renderer::Vulkan);
        assert_eq!(decide(RendererPref::Auto, true, false, true, || false), Renderer::OpenGl);
    }

    #[test]
    fn other_platforms_always_get_opengl() {
        for pref in [RendererPref::Auto, RendererPref::Vulkan, RendererPref::OpenGl] {
            assert_eq!(decide(pref, true, false, false, || true), Renderer::OpenGl);
        }
    }

    #[test]
    fn the_crash_marker_is_remembered_for_fourteen_days() {
        let dir = scratch_dir("renderer-crash");
        assert!(!crash_is_recent(&dir, SystemTime::now()));
        note_vulkan_launch_crash(&dir);
        assert!(crash_is_recent(&dir, SystemTime::now()));
        assert!(!crash_is_recent(&dir, SystemTime::now() + Duration::from_secs(15 * 24 * 60 * 60)));
        assert!(!crash_is_recent(&dir, SystemTime::now() - Duration::from_secs(3600)));
    }

    #[test]
    fn preferences_serialize_by_name_and_read_leniently() {
        for pref in [RendererPref::Auto, RendererPref::Vulkan, RendererPref::OpenGl] {
            let json = serde_json::to_string(&pref).unwrap();
            assert_eq!(serde_json::from_str::<RendererPref>(&json).unwrap(), pref);
        }
        assert_eq!(serde_json::to_string(&RendererPref::OpenGl).unwrap(), "\"OpenGl\"");
        assert_eq!(serde_json::from_str::<RendererPref>("\"OpenGL\"").unwrap(), RendererPref::OpenGl);
        assert_eq!(serde_json::from_str::<RendererPref>("\"DirectX\"").unwrap(), RendererPref::Auto);
    }

    #[test]
    fn without_injection_the_engine_table_is_never_asked() {
        let dir = scratch_dir("renderer-no-inject");
        let missing_home = dir.join("no-engine-here");
        let chosen = resolve_for(RendererPref::OpenGl, Some(&missing_home), false, &dir);
        assert_eq!(chosen, Renderer::OpenGl);
        let _ = resolve_for(RendererPref::Auto, None, true, &dir);
    }

    #[test]
    fn tags_and_names() {
        assert_eq!(Renderer::Vulkan.tag(), "vulkan");
        assert_eq!(Renderer::OpenGl.tag(), "opengl");
        assert_eq!(Renderer::Vulkan.to_string(), "Vulkan");
        assert_eq!(Renderer::OpenGl.to_string(), "OpenGL");
    }
}
