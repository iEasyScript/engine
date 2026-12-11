use std::collections::HashSet;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;

use tokio::task::spawn_blocking;
use tokio::time::{sleep, Instant};

use super::{IpcEvent, IpcState, ScheduledAccount};
use crate::game::control::discover_clients;

const SLOT_POLL: Duration = Duration::from_millis(500);
const CLIENT_POLL: Duration = Duration::from_secs(2);
const CLIENT_APPEAR_TIMEOUT: Duration = Duration::from_secs(300);
const TICK: Duration = Duration::from_secs(1);

struct Position {
    index: usize,
    total: usize,
}

enum Outcome {
    Finished,
    Stopped,
}

fn running_pids() -> HashSet<u32> {
    discover_clients().into_iter().map(|c| c.pid).collect()
}

async fn pids_now() -> HashSet<u32> {
    spawn_blocking(running_pids).await.unwrap_or_default()
}

fn can_watch_clients() -> bool {
    cfg!(any(target_os = "linux", windows))
}

impl IpcState {
    fn scheduler_status(&self, running: bool, message: impl Into<String>, at: Option<&Position>) {
        self.send_event(&IpcEvent::SchedulerStatus {
            running,
            message: message.into(),
            index: at.map(|p| p.index),
            total: at.map(|p| p.total),
        });
    }

    fn stop_requested(&self) -> bool {
        self.scheduler.stop.load(Ordering::SeqCst)
    }

    pub(super) fn start_scheduler(self: &Arc<Self>, accounts: Vec<ScheduledAccount>, delay_seconds: u64, repeat: bool) {
        if accounts.is_empty() {
            return self.scheduler_status(false, "Add an account before starting.", None);
        }
        if self.scheduler.running.swap(true, Ordering::SeqCst) {
            return self.scheduler_status(true, "A run is already going.", None);
        }
        self.scheduler.stop.store(false, Ordering::SeqCst);
        let this = self.clone();
        self.runtime.spawn(async move {
            let outcome = this.run_schedule(&accounts, delay_seconds, repeat).await;
            this.scheduler.running.store(false, Ordering::SeqCst);
            let message = match outcome {
                Outcome::Stopped => "Stopped.",
                Outcome::Finished => "Run finished.",
            };
            this.scheduler_status(false, message, None);
        });
    }

    pub(super) fn stop_scheduler(&self) {
        self.scheduler.stop.store(true, Ordering::SeqCst);
        self.scheduler_status(false, "Stopping after the launch in flight.", None);
    }

    async fn run_schedule(self: &Arc<Self>, accounts: &[ScheduledAccount], delay_seconds: u64, repeat: bool) -> Outcome {
        let total = accounts.len();
        loop {
            for (index, account) in accounts.iter().enumerate() {
                let at = Position { index, total };
                if let Outcome::Stopped = self.launch_scheduled(account, &at).await {
                    return Outcome::Stopped;
                }
                let last = index + 1 == total && !repeat;
                if !last {
                    if let Outcome::Stopped = self.count_down(delay_seconds, &at).await {
                        return Outcome::Stopped;
                    }
                }
            }
            if !repeat {
                return Outcome::Finished;
            }
        }
    }

    async fn launch_scheduled(self: &Arc<Self>, account: &ScheduledAccount, at: &Position) -> Outcome {
        if let Outcome::Stopped = self.wait_for_free_slot(at).await {
            return Outcome::Stopped;
        }
        if self.stop_requested() {
            return Outcome::Stopped;
        }
        let name = &account.display_name;
        self.scheduler_status(true, format!("Launching {name}"), Some(at));
        let watch = can_watch_clients() && self.session_owning(&account.account_id).is_some();
        let before = if watch { pids_now().await } else { HashSet::new() };
        match self.live_launch(&account.account_id, name).await {
            Some(_) => {
                if let Outcome::Stopped = self.wait_for_new_client(&before, name).await {
                    return Outcome::Stopped;
                }
                self.scheduler_status(true, format!("{name} is up"), Some(at));
            }
            None => self.scheduler_status(true, format!("Could not launch {name}; moving on."), Some(at)),
        }
        Outcome::Finished
    }

    async fn wait_for_free_slot(&self, at: &Position) -> Outcome {
        if self.launch_in_progress() {
            self.scheduler_status(true, "Waiting for the previous launch to finish", Some(at));
        }
        while self.launch_in_progress() {
            if self.stop_requested() {
                return Outcome::Stopped;
            }
            sleep(SLOT_POLL).await;
        }
        Outcome::Finished
    }

    async fn wait_for_new_client(&self, before: &HashSet<u32>, name: &str) -> Outcome {
        if !can_watch_clients() {
            return Outcome::Finished;
        }
        let deadline = Instant::now() + CLIENT_APPEAR_TIMEOUT;
        while Instant::now() < deadline {
            if pids_now().await.iter().any(|pid| !before.contains(pid)) {
                return Outcome::Finished;
            }
            if self.stop_requested() {
                return Outcome::Stopped;
            }
            sleep(CLIENT_POLL).await;
        }
        log::warn!("No new game client appeared for {name} within {} minutes; carrying on", CLIENT_APPEAR_TIMEOUT.as_secs() / 60);
        Outcome::Finished
    }

    async fn count_down(&self, seconds: u64, at: &Position) -> Outcome {
        for left in (1..=seconds).rev() {
            if self.stop_requested() {
                return Outcome::Stopped;
            }
            self.scheduler_status(true, format!("Next in {left}s"), Some(at));
            sleep(TICK).await;
        }
        if self.stop_requested() {
            return Outcome::Stopped;
        }
        Outcome::Finished
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ui::ipc::tests::{drain_events, test_state};
    use serde_json::Value;

    fn accounts(ids: &[&str]) -> Vec<ScheduledAccount> {
        ids.iter().map(|id| ScheduledAccount { account_id: (*id).into(), display_name: format!("char-{id}") }).collect()
    }

    async fn until_idle(state: &IpcState) {
        let deadline = Instant::now() + Duration::from_secs(20);
        while state.scheduler.running.load(Ordering::SeqCst) {
            assert!(Instant::now() < deadline, "the run never ended");
            sleep(Duration::from_millis(20)).await;
        }
    }

    fn scheduler_messages(events: &[Value]) -> Vec<String> {
        events.iter().filter(|e| e["type"] == "scheduler_status").map(|e| e["message"].as_str().unwrap().to_string()).collect()
    }

    #[tokio::test]
    async fn an_empty_list_is_refused() {
        let (state, mut rx) = test_state("schedule-empty");
        state.start_scheduler(Vec::new(), 0, false);
        assert_eq!(scheduler_messages(&drain_events(&mut rx)), vec!["Add an account before starting."]);
        assert!(!state.scheduler.running.load(Ordering::SeqCst));
    }

    #[tokio::test]
    async fn a_second_start_is_refused_while_one_runs() {
        let (state, mut rx) = test_state("schedule-twice");
        state.scheduler.running.store(true, Ordering::SeqCst);
        state.start_scheduler(accounts(&["a"]), 0, false);
        let events = drain_events(&mut rx);
        assert_eq!(events[0]["running"], true);
        assert_eq!(events[0]["message"], "A run is already going.");
    }

    #[tokio::test]
    async fn a_single_account_run_finishes_without_a_countdown() {
        let (state, mut rx) = test_state("schedule-single");
        state.start_scheduler(accounts(&["a"]), 30, false);
        until_idle(&state).await;
        let events = drain_events(&mut rx);
        let messages = scheduler_messages(&events);
        assert_eq!(messages.last().unwrap(), "Run finished.");
        assert!(messages.iter().all(|m| !m.starts_with("Next in")));
        assert!(events.iter().any(|e| e["type"] == "launch_error"));
        let launching = events.iter().find(|e| e["message"] == "Launching char-a").unwrap();
        assert_eq!(launching["index"], 0);
        assert_eq!(launching["total"], 1);
    }

    #[tokio::test]
    async fn stopping_during_the_countdown_ends_with_stopped() {
        let (state, mut rx) = test_state("schedule-stop");
        state.start_scheduler(accounts(&["a", "b"]), 30, false);
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            let seen = drain_events(&mut rx);
            if scheduler_messages(&seen).iter().any(|m| m.starts_with("Next in")) {
                break;
            }
            assert!(Instant::now() < deadline, "no countdown started");
            sleep(Duration::from_millis(20)).await;
        }
        state.stop_scheduler();
        until_idle(&state).await;
        let messages = scheduler_messages(&drain_events(&mut rx));
        assert_eq!(messages.last().unwrap(), "Stopped.");
        assert!(messages.iter().all(|m| m != "Launching char-b"));
    }
}
