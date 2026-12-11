use std::sync::atomic::Ordering;
use std::sync::Arc;

use anyhow::Result;

use super::{lock, open_link, AppCommand, IpcEvent, IpcState};
use crate::plugins::{self, Catalog, LauncherDownload};
use crate::{http_client, self_update, VERSION};

const DOWNLOADING: &str = "downloading";
const RESTARTING: &str = "restarting";
const FAILED: &str = "failed";

impl IpcState {
    pub(super) async fn refresh_catalog(&self) -> Option<Catalog> {
        let plugins = self.config_snapshot().plugins;
        match plugins::fetch_catalog(&http_client(), &plugins).await {
            Ok(catalog) => {
                *lock(&self.catalog) = Some(catalog.clone());
                Some(catalog)
            }
            Err(e) => {
                log::warn!("Could not fetch the release catalogue: {e:#}");
                None
            }
        }
    }

    pub(super) fn emit_launcher_status(&self, catalog: Option<&Catalog>) {
        self.send_event(&IpcEvent::LauncherStatus { status: plugins::launcher_status(catalog) });
    }

    pub(super) async fn check_release(&self) {
        let Some(catalog) = self.refresh_catalog().await else { return };
        if let Some(update) = plugins::launcher_update(&catalog) {
            log::info!("Launcher {VERSION} can update to {} ({}): {}", update.version_label(), catalog.release_tag, update.file);
        }
        self.emit_launcher_status(Some(&catalog));
    }

    pub(super) fn launcher_status(self: &Arc<Self>) {
        let cached = lock(&self.catalog).clone();
        self.emit_launcher_status(cached.as_ref());
        if cached.is_some_and(|c| !c.is_stale()) {
            return;
        }
        let this = self.clone();
        self.runtime.spawn(async move {
            if let Some(catalog) = this.refresh_catalog().await {
                this.emit_launcher_status(Some(&catalog));
            }
        });
    }

    fn update_progress(&self, stage: &'static str, message: impl Into<String>) {
        self.send_event(&IpcEvent::LauncherUpdateProgress { stage, message: message.into() });
    }

    pub(super) fn install_launcher_update(self: &Arc<Self>) {
        let offered = lock(&self.catalog).as_ref().and_then(plugins::launcher_update).cloned();
        let Some(update) = offered else {
            return log::info!("No launcher update is on offer");
        };
        if !self_update::supported(&update) {
            return open_link(&update.page);
        }
        if self.updating.swap(true, Ordering::SeqCst) {
            return log::info!("The launcher update is already being installed");
        }
        let this = self.clone();
        self.runtime.spawn(async move {
            this.update_progress(DOWNLOADING, format!("Downloading launcher {}...", update.version_label()));
            match this.replace_launcher(&update).await {
                Ok(()) => {
                    this.update_progress(RESTARTING, "Restarting into the new launcher...");
                    this.command(AppCommand::CloseWindow);
                }
                Err(e) => {
                    this.updating.store(false, Ordering::SeqCst);
                    this.update_progress(FAILED, format!("The update could not be installed: {e:#}"));
                }
            }
        });
    }

    async fn replace_launcher(&self, update: &LauncherDownload) -> Result<()> {
        let progress = |line: String| self.update_progress(DOWNLOADING, line);
        let exe = self_update::install(&http_client(), update, &progress).await?;
        self_update::relaunch(&exe)
    }
}
