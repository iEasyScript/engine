use std::collections::HashMap;
use std::fmt::Display;
use std::fs;
use std::mem::size_of;
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::ptr::null_mut;
use std::thread;
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Context, Result};
use windows_sys::Win32::Foundation::{
    CloseHandle, FALSE, FILETIME, HANDLE, HMODULE, INVALID_HANDLE_VALUE, STILL_ACTIVE,
};
use windows_sys::Win32::System::Diagnostics::ToolHelp::{
    CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W, TH32CS_SNAPPROCESS,
};
use windows_sys::Win32::System::ProcessStatus::{K32EnumProcessModulesEx, K32GetModuleBaseNameW, LIST_MODULES_ALL};
use windows_sys::Win32::System::Threading::{
    GetExitCodeProcess, GetProcessTimes, OpenProcess, QueryFullProcessImageNameW, CREATE_NO_WINDOW,
    PROCESS_ACCESS_RIGHTS, PROCESS_NAME_WIN32, PROCESS_QUERY_INFORMATION, PROCESS_QUERY_LIMITED_INFORMATION,
    PROCESS_VM_READ,
};

use super::target::{self, descends_from, Client};
use super::{guard_client, load_engine, poll_until, settle_delay, spawn_named, Inputs, FIND_POLL, FIND_TIMEOUT};
use crate::engine::BOOTSTRAP_NAME;
use crate::game::control;
use crate::game::process::{find_deploy_artifact, missing_artifact_message};

const CLIENT_EXE: &str = "rs2client.exe";
const PATCHER_DLL: &str = "projectx_patcher.dll";
const ENGINE_INJECTOR: &str = "projectx_engine_injector.exe";
const JAVA_HOME_FILE: &str = "java-home.txt";
const NTSTATUS_ERROR: u32 = 0xC000_0000;
const WATCH_POLL: Duration = Duration::from_millis(500);
const FOLLOW_POLL: Duration = Duration::from_secs(1);
const ORPHAN_WAIT: Duration = Duration::from_secs(30);
const IMAGE_PATH_CAPACITY: usize = 32_768;
const MODULE_NAME_CAPACITY: usize = 260;
const RSA_CONSEQUENCE: &str = "The client will use Jagex's RSA keys and cannot connect to a custom server.";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum LauncherStart {
    ClientStarted,
    Crashed(u32),
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Skip {
    Nothing,
    EngineInjected,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum InjectorResult {
    Loaded,
    PatcherAlreadyLoaded,
    EngineAlreadyLoaded,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Dll {
    Engine,
    Patcher,
}

impl Dll {
    fn file_name(self) -> &'static str {
        match self {
            Dll::Engine => BOOTSTRAP_NAME,
            Dll::Patcher => PATCHER_DLL,
        }
    }

    fn already_loaded(self) -> InjectorResult {
        match self {
            Dll::Engine => InjectorResult::EngineAlreadyLoaded,
            Dll::Patcher => InjectorResult::PatcherAlreadyLoaded,
        }
    }
}

struct Handle(HANDLE);

impl Handle {
    fn open(pid: u32, access: PROCESS_ACCESS_RIGHTS) -> Option<Handle> {
        let raw = unsafe { OpenProcess(access, FALSE, pid) };
        (!raw.is_null()).then_some(Handle(raw))
    }

    fn exit_code(&self) -> Option<u32> {
        let mut code = 0u32;
        (unsafe { GetExitCodeProcess(self.0, &mut code) } != 0).then_some(code)
    }

    fn creation_time(&self) -> Option<u64> {
        let mut created = FILETIME::default();
        let (mut exited, mut kernel, mut user) = (FILETIME::default(), FILETIME::default(), FILETIME::default());
        let read = unsafe { GetProcessTimes(self.0, &mut created, &mut exited, &mut kernel, &mut user) } != 0;
        read.then(|| (u64::from(created.dwHighDateTime) << 32) | u64::from(created.dwLowDateTime))
    }
}

impl Drop for Handle {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.0) };
    }
}

struct ProcessEntry {
    pid: u32,
    parent: u32,
    exe: String,
}

impl ProcessEntry {
    fn from_raw(entry: &PROCESSENTRY32W) -> ProcessEntry {
        let name = &entry.szExeFile;
        let len = name.iter().position(|&unit| unit == 0).unwrap_or(name.len());
        ProcessEntry {
            pid: entry.th32ProcessID,
            parent: entry.th32ParentProcessID,
            exe: String::from_utf16_lossy(&name[..len]),
        }
    }

    fn is_client(&self) -> bool {
        self.exe.eq_ignore_ascii_case(CLIENT_EXE)
    }
}

pub(crate) fn client_pids() -> Vec<u32> {
    let mut pids: Vec<u32> = snapshot()
        .iter()
        .filter(|entry| entry.is_client())
        .map(|entry| entry.pid)
        .filter(|&pid| is_running(pid))
        .collect();
    pids.sort_unstable();
    pids
}

pub(crate) fn is_client(pid: u32) -> bool {
    snapshot().iter().any(|entry| entry.pid == pid && entry.is_client()) && is_running(pid)
}

pub(crate) fn bootstrap_mapped(pid: u32) -> bool {
    module_names(pid).is_some_and(|modules| has_module(&modules, BOOTSTRAP_NAME))
}

pub(crate) fn image_path(pid: u32) -> Option<PathBuf> {
    let process = Handle::open(pid, PROCESS_QUERY_LIMITED_INFORMATION)?;
    let mut buffer = vec![0u16; IMAGE_PATH_CAPACITY];
    let mut len = buffer.len() as u32;
    let read = unsafe { QueryFullProcessImageNameW(process.0, PROCESS_NAME_WIN32, buffer.as_mut_ptr(), &mut len) } != 0;
    read.then(|| PathBuf::from(String::from_utf16_lossy(&buffer[..len as usize])))
}

pub(crate) fn engine_injector() -> Result<PathBuf> {
    find_deploy_artifact(ENGINE_INJECTOR).ok_or_else(|| anyhow!(missing_artifact_message(ENGINE_INJECTOR)))
}

pub(crate) fn newest_client(launcher_pid: u32, skip: Skip) -> Option<u32> {
    let processes = snapshot();
    let parents = parent_map(&processes);
    let clients: Vec<Client> = processes
        .iter()
        .filter(|entry| entry.is_client())
        .filter(|entry| skip == Skip::Nothing || !bootstrap_mapped(entry.pid))
        .filter_map(|entry| Some(Client { pid: entry.pid, started: creation_time(entry.pid)? }))
        .collect();
    target::choose(&clients, launcher_pid, |pid| parents.get(&pid).copied())
}

pub(crate) fn inject_engine(pid: u32, injector: &Path, bootstrap: &Path, java_home: &Path) -> Result<()> {
    write_java_home(bootstrap, java_home);
    if load(pid, injector, Dll::Engine, bootstrap)? == InjectorResult::EngineAlreadyLoaded {
        log::info!("pid {pid} already has the engine");
    }
    Ok(())
}

pub fn patch_client(launcher_pid: u32) {
    spawn_named("projectx-patcher", move || patch(launcher_pid));
}

pub(crate) fn watch_launcher_start(launcher_pid: u32, timeout: Duration) -> LauncherStart {
    let Some(launcher) = Handle::open(launcher_pid, PROCESS_QUERY_LIMITED_INFORMATION) else {
        return LauncherStart::Unknown;
    };
    poll_until(timeout, WATCH_POLL, || {
        if client_descends_from(launcher_pid) {
            return Some(LauncherStart::ClientStarted);
        }
        match launcher.exit_code() {
            Some(code) => classify_exit(code),
            None => Some(LauncherStart::Unknown),
        }
    })
    .unwrap_or(LauncherStart::Unknown)
}

pub(super) fn follow_relaunches(first: u32) {
    let mut pid = first;
    loop {
        let Some(born) = creation_time(pid) else { return };
        let Some(child) = wait_for_relaunch(pid, born) else { return };
        log::info!("Game client pid {pid} restarted itself as pid {child}");
        thread::sleep(settle_delay());
        if !is_client(child) || bootstrap_mapped(child) {
            return;
        }
        if let Err(e) = inject_relaunched(child) {
            return log::warn!("Could not inject the restarted game client pid {child}: {e:#}");
        }
        log::info!("Injected the engine into the restarted game client pid {child}");
        control::report_engine_start(child);
        pid = child;
    }
}

fn inject_relaunched(pid: u32) -> Result<()> {
    let inputs = Inputs::resolve()?;
    guard_client(pid, &inputs)?;
    load_engine(pid, &inputs)
}

fn wait_for_relaunch(pid: u32, born: u64) -> Option<u32> {
    let mut gone_since: Option<Instant> = None;
    loop {
        if let Some(child) = relaunched_child(pid, born) {
            return Some(child);
        }
        if is_same_process(pid, born) {
            gone_since = None;
        } else if gone_since.get_or_insert_with(Instant::now).elapsed() >= ORPHAN_WAIT {
            return None;
        }
        thread::sleep(FOLLOW_POLL);
    }
}

fn relaunched_child(parent: u32, born: u64) -> Option<u32> {
    snapshot()
        .into_iter()
        .filter(|entry| entry.parent == parent && entry.is_client())
        .filter(|entry| creation_time(entry.pid).is_some_and(|started| started > born))
        .find(|entry| !bootstrap_mapped(entry.pid))
        .map(|entry| entry.pid)
}

fn patch(launcher_pid: u32) {
    let helpers = locate_helper(PATCHER_DLL).and_then(|dll| Ok((dll, locate_helper(ENGINE_INJECTOR)?)));
    let (dll, injector) = match helpers {
        Ok(found) => found,
        Err(e) => return log::warn!("{e:#} {RSA_CONSEQUENCE}"),
    };
    let Some(pid) = poll_until(FIND_TIMEOUT, FIND_POLL, || newest_client(launcher_pid, Skip::Nothing)) else {
        return log::warn!("No game client appeared within {} s to patch. {RSA_CONSEQUENCE}", FIND_TIMEOUT.as_secs());
    };
    match load(pid, &injector, Dll::Patcher, &dll) {
        Ok(InjectorResult::Loaded) => log::info!("Patched game client pid {pid}"),
        Ok(InjectorResult::PatcherAlreadyLoaded) => log::info!("Game client pid {pid} is already patched"),
        Ok(InjectorResult::EngineAlreadyLoaded) => log::error!(
            "Could not patch game client pid {pid}: the engine was loaded first, so the patcher can no longer be added. \
             {RSA_CONSEQUENCE}"
        ),
        Err(e) => log::error!("Could not patch game client pid {pid}: {e:#}. {RSA_CONSEQUENCE}"),
    }
}

fn locate_helper(name: &str) -> Result<PathBuf> {
    let found = find_deploy_artifact(name).ok_or_else(|| anyhow!(missing_artifact_message(name)))?;
    fs::canonicalize(&found).with_context(|| format!("could not open {}", found.display()))
}

fn load(pid: u32, injector: &Path, dll: Dll, path: &Path) -> Result<InjectorResult> {
    if let Some(done) = module_names(pid).and_then(|modules| already_loaded(dll, &modules)) {
        return Ok(done);
    }
    run_injector(injector, pid, path)?;
    match module_names(pid) {
        Some(modules) => confirm_loaded(dll, &modules),
        None => Ok(InjectorResult::Loaded),
    }
}

fn already_loaded(dll: Dll, modules: &[String]) -> Option<InjectorResult> {
    if has_module(modules, dll.file_name()) {
        Some(dll.already_loaded())
    } else if dll == Dll::Patcher && has_module(modules, BOOTSTRAP_NAME) {
        Some(InjectorResult::EngineAlreadyLoaded)
    } else {
        None
    }
}

fn confirm_loaded(dll: Dll, modules: &[String]) -> Result<InjectorResult> {
    if has_module(modules, dll.file_name()) {
        return Ok(InjectorResult::Loaded);
    }
    match already_loaded(dll, modules) {
        Some(result) => Ok(result),
        None => bail!("{ENGINE_INJECTOR} reported success, but {} is not loaded in the game client", dll.file_name()),
    }
}

fn run_injector(injector: &Path, pid: u32, dll: &Path) -> Result<()> {
    let output = Command::new(injector)
        .arg("--pid")
        .arg(pid.to_string())
        .arg("--dll")
        .arg(dll)
        .stdin(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .with_context(|| format!("could not run {}", injector.display()))?;
    if output.status.success() {
        return Ok(());
    }
    bail!(injector_failure(output.status, &String::from_utf8_lossy(&output.stderr)))
}

fn injector_failure(status: impl Display, stderr: &str) -> String {
    match stderr.trim() {
        "" => format!("{ENGINE_INJECTOR} exited with {status}"),
        detail => format!("{ENGINE_INJECTOR} exited with {status}: {detail}"),
    }
}

fn write_java_home(bootstrap: &Path, java_home: &Path) {
    let Some(dir) = bootstrap.parent() else { return };
    let file = dir.join(JAVA_HOME_FILE);
    if let Err(e) = fs::write(&file, format!("{}\n", java_home.display())) {
        log::warn!("Could not write {}: {e}; the engine will look for Java itself", file.display());
    }
}

fn classify_exit(code: u32) -> Option<LauncherStart> {
    if code == STILL_ACTIVE as u32 {
        None
    } else if code & NTSTATUS_ERROR == NTSTATUS_ERROR {
        Some(LauncherStart::Crashed(code))
    } else {
        Some(LauncherStart::Unknown)
    }
}

fn client_descends_from(ancestor: u32) -> bool {
    let processes = snapshot();
    let parents = parent_map(&processes);
    processes
        .iter()
        .filter(|entry| entry.is_client())
        .any(|entry| descends_from(entry.pid, ancestor, |pid| parents.get(&pid).copied()))
}

fn parent_map(processes: &[ProcessEntry]) -> HashMap<u32, u32> {
    processes.iter().map(|entry| (entry.pid, entry.parent)).collect()
}

fn creation_time(pid: u32) -> Option<u64> {
    Handle::open(pid, PROCESS_QUERY_LIMITED_INFORMATION)?.creation_time()
}

fn is_running(pid: u32) -> bool {
    Handle::open(pid, PROCESS_QUERY_LIMITED_INFORMATION)
        .and_then(|process| process.exit_code())
        .is_some_and(|code| code == STILL_ACTIVE as u32)
}

fn is_same_process(pid: u32, born: u64) -> bool {
    is_running(pid) && creation_time(pid) == Some(born)
}

fn has_module(modules: &[String], name: &str) -> bool {
    modules.iter().any(|module| module.eq_ignore_ascii_case(name))
}

fn snapshot() -> Vec<ProcessEntry> {
    let raw = unsafe { CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) };
    if raw == INVALID_HANDLE_VALUE {
        log::warn!("Could not list running processes");
        return Vec::new();
    }
    let snapshot = Handle(raw);
    let mut entry = PROCESSENTRY32W { dwSize: size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
    let mut processes = Vec::new();
    let mut more = unsafe { Process32FirstW(snapshot.0, &mut entry) } != 0;
    while more {
        processes.push(ProcessEntry::from_raw(&entry));
        more = unsafe { Process32NextW(snapshot.0, &mut entry) } != 0;
    }
    processes
}

fn module_names(pid: u32) -> Option<Vec<String>> {
    let process = Handle::open(pid, PROCESS_QUERY_INFORMATION | PROCESS_VM_READ)?;
    let handles = module_handles(&process)?;
    Some(handles.into_iter().filter_map(|module| module_base_name(&process, module)).collect())
}

fn module_handles(process: &Handle) -> Option<Vec<HMODULE>> {
    let mut modules: Vec<HMODULE> = vec![null_mut(); 512];
    loop {
        let capacity = (modules.len() * size_of::<HMODULE>()) as u32;
        let mut needed = 0u32;
        let listed = unsafe {
            K32EnumProcessModulesEx(process.0, modules.as_mut_ptr(), capacity, &mut needed, LIST_MODULES_ALL)
        };
        if listed == 0 {
            return None;
        }
        let count = needed as usize / size_of::<HMODULE>();
        if count <= modules.len() {
            modules.truncate(count);
            return Some(modules);
        }
        modules.resize(count, null_mut());
    }
}

fn module_base_name(process: &Handle, module: HMODULE) -> Option<String> {
    let mut buffer = [0u16; MODULE_NAME_CAPACITY];
    let len = unsafe { K32GetModuleBaseNameW(process.0, module, buffer.as_mut_ptr(), buffer.len() as u32) } as usize;
    (len > 0).then(|| String::from_utf16_lossy(&buffer[..len]))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::scratch_dir;
    use std::process;

    fn modules(names: &[&str]) -> Vec<String> {
        names.iter().map(|name| name.to_string()).collect()
    }

    #[test]
    fn launcher_exit_codes_are_classified() {
        assert_eq!(classify_exit(259), None);
        assert_eq!(classify_exit(0xC000_0094), Some(LauncherStart::Crashed(0xC000_0094)));
        assert_eq!(classify_exit(0xC000_0005), Some(LauncherStart::Crashed(0xC000_0005)));
        assert_eq!(classify_exit(0), Some(LauncherStart::Unknown));
        assert_eq!(classify_exit(1), Some(LauncherStart::Unknown));
        assert_eq!(classify_exit(0x8000_0003), Some(LauncherStart::Unknown));
    }

    #[test]
    fn an_already_loaded_patcher_and_engine_are_told_apart() {
        let patched = modules(&["rs2client.exe", "PROJECTX_PATCHER.DLL"]);
        let engine = modules(&["rs2client.exe", "projectxbootstrap.dll"]);
        let clean = modules(&["rs2client.exe", "kernel32.dll"]);
        assert_eq!(already_loaded(Dll::Patcher, &patched), Some(InjectorResult::PatcherAlreadyLoaded));
        assert_eq!(already_loaded(Dll::Patcher, &engine), Some(InjectorResult::EngineAlreadyLoaded));
        assert_eq!(already_loaded(Dll::Engine, &engine), Some(InjectorResult::EngineAlreadyLoaded));
        assert_eq!(already_loaded(Dll::Engine, &patched), None);
        assert_eq!(already_loaded(Dll::Patcher, &clean), None);
    }

    #[test]
    fn success_is_reported_only_when_the_dll_is_mapped_afterwards() {
        let both = modules(&["projectx_patcher.dll", "projectxbootstrap.dll"]);
        assert_eq!(confirm_loaded(Dll::Patcher, &both).unwrap(), InjectorResult::Loaded);
        let engine = modules(&["projectxbootstrap.dll"]);
        assert_eq!(confirm_loaded(Dll::Engine, &engine).unwrap(), InjectorResult::Loaded);
        assert_eq!(confirm_loaded(Dll::Patcher, &engine).unwrap(), InjectorResult::EngineAlreadyLoaded);
        let error = confirm_loaded(Dll::Engine, &modules(&["kernel32.dll"])).unwrap_err().to_string();
        assert!(error.contains("projectxbootstrap.dll is not loaded"), "{error}");
    }

    #[test]
    fn injector_failures_carry_the_trimmed_stderr() {
        assert_eq!(
            injector_failure("exit code: 1", "  [projectx-injector] FATAL: OpenProcess failed\r\n"),
            "projectx_engine_injector.exe exited with exit code: 1: [projectx-injector] FATAL: OpenProcess failed"
        );
        assert_eq!(injector_failure("exit code: 2", " \n"), "projectx_engine_injector.exe exited with exit code: 2");
    }

    #[test]
    fn the_java_home_file_sits_beside_the_bootstrap() {
        let dir = scratch_dir("inject-java-home");
        write_java_home(&dir.join(BOOTSTRAP_NAME), Path::new(r"C:\Java\jdk-25"));
        assert_eq!(fs::read_to_string(dir.join(JAVA_HOME_FILE)).unwrap(), "C:\\Java\\jdk-25\n");
    }

    #[test]
    fn this_test_process_is_not_a_client() {
        let me = process::id();
        assert!(!is_client(me));
        assert!(!bootstrap_mapped(me));
        assert!(creation_time(me).is_some());
        assert!(image_path(me).is_some());
    }
}
