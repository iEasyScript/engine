use std::env;
use std::path::PathBuf;

const HELPERS: [(&str, &str); 3] = [
    ("PROJECTX_EMBED_PATCHER", "projectx_patcher.dll"),
    ("PROJECTX_EMBED_INJECTOR", "projectx_injector.exe"),
    ("PROJECTX_EMBED_ENGINE_INJECTOR", "projectx_engine_injector.exe"),
];

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rustc-check-cfg=cfg(embedded_helpers)");
    stamp_version();
    embed_helpers();
    embed_icon();
}

fn set_env(name: &str) -> Option<String> {
    println!("cargo:rerun-if-env-changed={name}");
    env::var(name).ok().map(|value| value.trim().to_string()).filter(|value| !value.is_empty())
}

fn stamp_version() {
    let version = set_env("PROJECTX_VERSION").unwrap_or_else(|| {
        let crate_version = env::var("CARGO_PKG_VERSION").unwrap_or_else(|_| "0.0.0".to_string());
        format!("{crate_version}-dev")
    });
    println!("cargo:rustc-env=PROJECTX_LAUNCHER_VERSION={version}");
}

fn embed_helpers() {
    let Some(dir) = set_env("PROJECTX_EMBED_DIR") else { return };
    let dir = PathBuf::from(dir);
    for (variable, file) in HELPERS {
        let path = dir.join(file);
        println!("cargo:rerun-if-changed={}", path.display());
        if !path.is_file() {
            panic!("PROJECTX_EMBED_DIR is set, but {} is missing from it", path.display());
        }
        println!("cargo:rustc-env={variable}={}", path.display());
    }
    println!("cargo:rustc-cfg=embedded_helpers");
}

#[cfg(windows)]
fn embed_icon() {
    if env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }
    println!("cargo:rerun-if-changed=assets/projectx.rc");
    println!("cargo:rerun-if-changed=assets/projectx.ico");
    if let Err(failure) = embed_resource::compile("assets/projectx.rc", embed_resource::NONE).manifest_optional() {
        panic!("Could not embed the launcher icon: {failure}");
    }
}

#[cfg(not(windows))]
fn embed_icon() {}
