use std::env;
use std::thread;
use std::time::{Duration, Instant};

use crate::scheduler::ScriptPlan;

#[cfg(any(target_os = "linux", windows))]
use std::fs;
#[cfg(any(target_os = "linux", windows))]
use std::path::{Path, PathBuf};

#[cfg(any(target_os = "linux", windows))]
use anyhow::{anyhow, Context};
use anyhow::{bail, Result};

#[cfg(any(target_os = "linux", windows))]
use crate::engine::{self, BOOTSTRAP_NAME};
#[cfg(any(target_os = "linux", windows))]
use crate::game::control;
#[cfg(windows)]
use crate::game::process::find_deploy_artifact;
#[cfg(any(target_os = "linux", windows))]
use crate::java;
#[cfg(any(target_os = "linux", windows))]
use crate::scheduler;

#[cfg(any(target_os = "linux", test))]
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod gdb;
#[cfg(any(target_os = "linux", test))]
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(crate) mod linux;
#[cfg(any(target_os = "linux", windows, test))]
#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
pub(crate) mod revision;
#[cfg(any(target_os = "linux", windows, test))]
#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
mod target;
#[cfg(windows)]
pub(crate) mod windows;

const SETTLE_DELAY: Duration = Duration::from_secs(8);
#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
const FIND_TIMEOUT: Duration = Duration::from_secs(300);
#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
const FIND_POLL: Duration = Duration::from_millis(250);

pub fn maybe_inject_projectx(launcher_pid: u32, plan: Option<ScriptPlan>) {
    #[cfg(any(target_os = "linux", windows))]
    spawn_named("projectx-auto-inject", move || auto_inject(launcher_pid, plan));
    #[cfg(not(any(target_os = "linux", windows)))]
    {
        let _ = (launcher_pid, plan);
        log::warn!("Auto-inject is not supported on this platform");
    }
}

#[cfg(any(target_os = "linux", windows))]
pub fn inject_into_pid(pid: u32) -> Result<()> {
    if !is_client(pid) {
        bail!("pid {pid} is not a live rs2client process");
    }
    if bootstrap_mapped(pid) {
        return Ok(());
    }
    let inputs = Inputs::resolve()?;
    guard_client(pid, &inputs)?;
    load_engine(pid, &inputs)?;
    log::info!("Injected the engine into pid {pid}");
    spawn_named("projectx-engine-start", move || after_manual_inject(pid));
    Ok(())
}

#[cfg(not(any(target_os = "linux", windows)))]
pub fn inject_into_pid(_pid: u32) -> Result<()> {
    bail!("injection is not supported on this platform")
}

pub(crate) fn client_pids() -> Vec<u32> {
    #[cfg(target_os = "linux")]
    return linux::client_pids();
    #[cfg(windows)]
    return windows::client_pids();
    #[cfg(not(any(target_os = "linux", windows)))]
    Vec::new()
}

pub(crate) fn bootstrap_mapped(pid: u32) -> bool {
    #[cfg(target_os = "linux")]
    return linux::bootstrap_mapped(pid);
    #[cfg(windows)]
    return windows::bootstrap_mapped(pid);
    #[cfg(not(any(target_os = "linux", windows)))]
    {
        let _ = pid;
        false
    }
}

pub(super) fn env_seconds(name: &str, default: Duration) -> Duration {
    seconds_or(env::var(name).ok().as_deref(), default)
}

fn seconds_or(value: Option<&str>, default: Duration) -> Duration {
    value
        .and_then(|text| text.trim().parse::<f64>().ok())
        .filter(|seconds| seconds.is_finite() && *seconds >= 0.0)
        .map(Duration::from_secs_f64)
        .unwrap_or(default)
}

#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
fn settle_delay() -> Duration {
    env_seconds("INJECT_DELAY", SETTLE_DELAY)
}

#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
fn spawn_named(name: &str, job: impl FnOnce() + Send + 'static) {
    if let Err(e) = thread::Builder::new().name(name.to_string()).spawn(job) {
        log::warn!("Could not start the {name} thread: {e}");
    }
}

#[cfg_attr(not(any(target_os = "linux", windows)), allow(dead_code))]
pub(super) fn poll_until<T>(timeout: Duration, every: Duration, mut probe: impl FnMut() -> Option<T>) -> Option<T> {
    let deadline = Instant::now() + timeout;
    loop {
        if let Some(found) = probe() {
            return Some(found);
        }
        if Instant::now() >= deadline {
            return None;
        }
        thread::sleep(every);
    }
}

#[cfg(any(target_os = "linux", windows))]
fn wait_for_new_client(launcher_pid: u32) -> Option<u32> {
    poll_until(FIND_TIMEOUT, FIND_POLL, || newest_uninjected_client(launcher_pid))
}

#[cfg(target_os = "linux")]
fn newest_uninjected_client(launcher_pid: u32) -> Option<u32> {
    linux::newest_client(launcher_pid)
}

#[cfg(windows)]
fn newest_uninjected_client(launcher_pid: u32) -> Option<u32> {
    windows::newest_client(launcher_pid, windows::Skip::EngineInjected)
}

#[cfg(target_os = "linux")]
fn is_client(pid: u32) -> bool {
    linux::is_client(pid)
}

#[cfg(windows)]
fn is_client(pid: u32) -> bool {
    windows::is_client(pid)
}

#[cfg(target_os = "linux")]
fn client_executable(pid: u32) -> Option<PathBuf> {
    Some(linux::executable(pid))
}

#[cfg(windows)]
fn client_executable(pid: u32) -> Option<PathBuf> {
    windows::image_path(pid)
}

#[cfg(any(target_os = "linux", windows))]
struct Inputs {
    bootstrap: PathBuf,
    java_home: PathBuf,
    #[cfg(windows)]
    injector: PathBuf,
}

#[cfg(any(target_os = "linux", windows))]
impl Inputs {
    fn resolve() -> Result<Inputs> {
        Ok(Inputs {
            bootstrap: locate_bootstrap()?,
            java_home: locate_java()?,
            #[cfg(windows)]
            injector: windows::engine_injector()?,
        })
    }

    fn engine_home(&self) -> &Path {
        self.bootstrap.parent().unwrap_or(&self.bootstrap)
    }
}

#[cfg(any(target_os = "linux", windows))]
fn locate_bootstrap() -> Result<PathBuf> {
    let found = engine::find_bootstrap();
    #[cfg(windows)]
    let found = found.or_else(|| find_deploy_artifact(BOOTSTRAP_NAME));
    let path = found.ok_or_else(|| {
        anyhow!(
            "the engine ({BOOTSTRAP_NAME}) is not installed. Restart the launcher so it can download the engine, \
             then try again"
        )
    })?;
    fs::canonicalize(&path).with_context(|| format!("could not open the engine at {}", path.display()))
}

#[cfg(any(target_os = "linux", windows))]
fn locate_java() -> Result<PathBuf> {
    java::resolve_home().ok_or_else(|| {
        anyhow!(
            "no Java 25 or newer was found (looked in {}). Install Java 25 or newer, or set JAVA_HOME to one",
            java::searched_locations()
        )
    })
}

#[cfg(any(target_os = "linux", windows))]
fn guard_client(pid: u32, inputs: &Inputs) -> Result<()> {
    match client_executable(pid) {
        Some(exe) => revision::guard(&exe, inputs.engine_home()),
        None => {
            log::warn!(
                "Could not find the game client file of pid {pid}; loading the engine without the version check"
            );
            Ok(())
        }
    }
}

#[cfg(target_os = "linux")]
fn load_engine(pid: u32, inputs: &Inputs) -> Result<()> {
    gdb::inject(pid, &inputs.bootstrap, &inputs.java_home)
}

#[cfg(windows)]
fn load_engine(pid: u32, inputs: &Inputs) -> Result<()> {
    windows::inject_engine(pid, &inputs.injector, &inputs.bootstrap, &inputs.java_home)
}

#[cfg(any(target_os = "linux", windows))]
fn auto_inject(launcher_pid: u32, plan: Option<ScriptPlan>) {
    let inputs = match Inputs::resolve() {
        Ok(inputs) => inputs,
        Err(e) => return log::warn!("Auto-inject skipped: {e:#}"),
    };
    let Some(pid) = wait_for_new_client(launcher_pid) else {
        return log::warn!("Auto-inject skipped: no new game client appeared within {} s", FIND_TIMEOUT.as_secs());
    };
    thread::sleep(settle_delay());
    if bootstrap_mapped(pid) {
        log::info!("pid {pid} already has the engine; not injecting it again");
        hand_over(pid, plan);
        return;
    }
    if let Err(e) = guard_client(pid, &inputs) {
        return log::error!("{e:#}");
    }
    match load_engine(pid, &inputs) {
        Ok(()) => {
            log::info!("Injected the engine into pid {pid}");
            control::report_engine_start(pid);
            hand_over(pid, plan);
            #[cfg(windows)]
            windows::follow_relaunches(pid);
        }
        Err(e) => log::warn!("Auto-inject into pid {pid} failed: {e:#}"),
    }
}

#[cfg(any(target_os = "linux", windows))]
fn hand_over(pid: u32, plan: Option<ScriptPlan>) {
    if let Some(plan) = plan {
        scheduler::deliver_in_background(pid, plan);
    }
}

#[cfg(any(target_os = "linux", windows))]
fn after_manual_inject(pid: u32) {
    control::report_engine_start(pid);
    #[cfg(windows)]
    windows::follow_relaunches(pid);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settle_seconds_parse_with_a_default() {
        assert_eq!(seconds_or(None, SETTLE_DELAY), Duration::from_secs(8));
        assert_eq!(seconds_or(Some("3"), SETTLE_DELAY), Duration::from_secs(3));
        assert_eq!(seconds_or(Some(" 0.5 "), SETTLE_DELAY), Duration::from_millis(500));
        assert_eq!(seconds_or(Some("0"), SETTLE_DELAY), Duration::ZERO);
        assert_eq!(seconds_or(Some("soon"), SETTLE_DELAY), SETTLE_DELAY);
        assert_eq!(seconds_or(Some("-2"), SETTLE_DELAY), SETTLE_DELAY);
        assert_eq!(seconds_or(Some("inf"), SETTLE_DELAY), SETTLE_DELAY);
    }

    #[test]
    fn polling_stops_at_the_first_answer() {
        let mut calls = 0;
        let found = poll_until(Duration::from_secs(5), Duration::from_millis(1), || {
            calls += 1;
            (calls == 3).then_some(calls)
        });
        assert_eq!(found, Some(3));
    }

    #[test]
    fn polling_gives_up_after_the_timeout() {
        let found: Option<()> = poll_until(Duration::from_millis(20), Duration::from_millis(5), || None);
        assert_eq!(found, None);
    }
}
