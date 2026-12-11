use std::sync::Arc;

use anyhow::{anyhow, Result};
use tokio::task::{spawn_blocking, JoinError};

use super::{ClientRow, IpcEvent, IpcState};
use crate::game::control::{discover_clients, inject_pid, is_injected, send_command, take_exit_reports};
use crate::scheduler::{self, ScriptPlan};
use crate::{engine, http_client, navpath};

const ACTIVE: &str = "active";

fn client_rows() -> Vec<ClientRow> {
    discover_clients()
        .into_iter()
        .map(|status| {
            let active = status.state == ACTIVE;
            let pid = status.pid;
            ClientRow {
                plan: if active { scheduler::status(pid) } else { None },
                session: if active { scheduler::session_status(pid) } else { None },
                status,
            }
        })
        .collect()
}

fn flatten<T>(joined: Result<Result<T>, JoinError>) -> Result<T> {
    joined.map_err(|e| anyhow!("the job stopped unexpectedly: {e}"))?
}

fn first_injection(pid: u32) -> Result<String> {
    if is_injected(pid) {
        send_command(pid, "INJECT")
    } else {
        inject_pid(pid).map(|()| format!("Injected engine into pid {pid}"))
    }
}

impl IpcState {
    pub(super) fn list_clients(self: &Arc<Self>) {
        let this = self.clone();
        self.runtime.spawn(async move {
            this.send_clients_list().await;
            for (pid, message) in spawn_blocking(take_exit_reports).await.unwrap_or_default() {
                this.send_event(&IpcEvent::ClientControlResult { pid, ok: false, message });
            }
        });
    }

    async fn send_clients_list(&self) {
        let clients = spawn_blocking(client_rows).await.unwrap_or_default();
        self.send_event(&IpcEvent::ClientsList { clients });
    }

    async fn report_action(&self, pid: u32, result: Result<String>) {
        let (ok, message) = match result {
            Ok(reply) => (true, reply),
            Err(e) => (false, format!("{e:#}")),
        };
        self.send_event(&IpcEvent::ClientControlResult { pid, ok, message });
        self.send_clients_list().await;
    }

    fn client_action(self: &Arc<Self>, pid: u32, job: impl FnOnce() -> Result<String> + Send + 'static) {
        let this = self.clone();
        self.runtime.spawn(async move {
            let result = flatten(spawn_blocking(job).await);
            this.report_action(pid, result).await;
        });
    }

    pub(super) fn control_client(self: &Arc<Self>, pid: u32, command: &'static str) {
        self.client_action(pid, move || send_command(pid, command));
    }

    pub(super) fn run_plan(self: &Arc<Self>, pid: u32, plan: ScriptPlan) {
        self.client_action(pid, move || scheduler::deliver(pid, &plan));
    }

    pub(super) fn stop_plan(self: &Arc<Self>, pid: u32) {
        self.client_action(pid, move || scheduler::stop(pid));
    }

    pub(super) fn session_action(self: &Arc<Self>, pid: u32, log_in: bool) {
        let failure = if log_in { "could not log in" } else { "could not log out" };
        self.client_action(pid, move || scheduler::session(pid, log_in).map_err(|e| e.context(failure)));
    }

    pub(super) fn script_settings(self: &Arc<Self>, pid: u32, script: String) {
        let this = self.clone();
        self.runtime.spawn(async move {
            let asked = script.clone();
            let event = match flatten(spawn_blocking(move || scheduler::script_settings(pid, &asked)).await) {
                Ok((name, fields)) => IpcEvent::ScriptSettings { script, name: Some(name), fields: Some(fields), error: None },
                Err(e) => IpcEvent::ScriptSettings { script, name: None, fields: None, error: Some(format!("{e:#}")) },
            };
            this.send_event(&event);
        });
    }

    pub(super) fn inject_client(self: &Arc<Self>, pid: u32) {
        let this = self.clone();
        self.runtime.spawn(async move {
            let result = this.inject_with_current_engine(pid).await;
            this.report_action(pid, result).await;
        });
    }

    async fn inject_with_current_engine(&self, pid: u32) -> Result<String> {
        let client = http_client();
        let plugins = self.config_snapshot().plugins;
        let injected = spawn_blocking(move || is_injected(pid)).await.unwrap_or(false);
        let progress = |line: String| log::info!("{line}");
        if let Err(e) = engine::ensure(&client, &plugins, &progress).await {
            if !injected {
                return Err(anyhow!("The engine is not installed: {e:#}"));
            }
            log::warn!("Could not update the engine, so pid {pid} keeps the installed one: {e:#}");
        }
        if let Err(e) = navpath::ensure(&client, &plugins, &progress).await {
            log::warn!("The route planner could not be prepared: {e:#}");
        }
        flatten(spawn_blocking(move || first_injection(pid)).await)
    }
}
