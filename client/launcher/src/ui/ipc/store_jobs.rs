use std::sync::atomic::Ordering;
use std::sync::Arc;

use anyhow::{anyhow, Result};
use reqwest::Client;

use super::{lock, open_link, IpcEvent, IpcState, StorePairing, StoreScriptRow};
use crate::http_client;
use crate::store::{self, Entitlement, StorePlugin};

struct InstallSlot {
    state: Arc<IpcState>,
    name: String,
}

impl Drop for InstallSlot {
    fn drop(&mut self) {
        lock(&self.state.store.installs).remove(&self.name);
    }
}

fn listing_name(listing: &StorePlugin) -> String {
    listing.name.clone().unwrap_or_else(|| listing.internal_name.clone())
}

pub(super) fn store_rows(listings: Vec<StorePlugin>, owned: &[Entitlement]) -> Vec<StoreScriptRow> {
    listings
        .into_iter()
        .filter(StorePlugin::on_store)
        .map(|listing| {
            let entitlement = owned.iter().find(|e| e.internal_name == listing.internal_name);
            StoreScriptRow {
                name: listing_name(&listing),
                install_state: store::install_state(&listing),
                owned: entitlement.is_some(),
                expires_at: entitlement.and_then(|e| e.expires_at.clone()),
                trial: entitlement.is_some_and(|e| e.trial),
                pending: entitlement.is_some_and(|e| e.pending),
                installable: listing.paid,
                free: listing.free,
                internal_name: listing.internal_name,
                version: listing.version,
                store_url: listing.store_url,
                prices: listing.prices,
                sale_percent: listing.sale_percent,
            }
        })
        .collect()
}

async fn install_listing(client: &Client, internal_name: &str) -> Result<String> {
    let listings = store::catalogue(client).await?;
    let listing = listings
        .iter()
        .find(|l| l.internal_name == internal_name)
        .ok_or_else(|| anyhow!("The store no longer lists {internal_name}"))?;
    if store::loads_in_game(listing) {
        store::remove_saved_builds(listing);
        return Ok(format!(
            "{} downloads into the game each time you start it with Project X. Nothing is saved on your PC.",
            listing_name(listing)
        ));
    }
    let path = store::install(client, listing).await?;
    Ok(format!("Installed {}", path.display()))
}

impl IpcState {
    fn emit_store_status(&self, error: Option<String>) {
        let token = store::read_token();
        let signed_in = token.is_some();
        let account = if signed_in { lock(&self.store.account).clone() } else { None };
        let name = account.as_ref().and_then(|a| a.name.clone()).or_else(|| token.and_then(|t| t.name));
        self.send_event(&IpcEvent::StoreStatus {
            signed_in,
            name,
            store: store::store_base(),
            pairing: lock(&self.store.pairing).clone(),
            error,
            account,
        });
    }

    pub(super) fn store_status_requested(self: &Arc<Self>) {
        self.emit_store_status(None);
        self.refresh_store_account();
    }

    fn refresh_store_account(self: &Arc<Self>) {
        if store::read_token().is_none() {
            return;
        }
        let this = self.clone();
        self.runtime.spawn(async move {
            match store::account(&http_client()).await {
                Ok(account) => {
                    let changed = {
                        let mut cached = lock(&this.store.account);
                        let changed = *cached != account;
                        *cached = account;
                        changed
                    };
                    if changed {
                        this.emit_store_status(None);
                    }
                }
                Err(e) => log::info!("Could not refresh the store account: {e:#}"),
            }
        });
    }

    pub(super) fn store_sign_in(self: &Arc<Self>) {
        if self.store.pairing_busy.swap(true, Ordering::SeqCst) {
            log::info!("A store sign-in is already waiting for the browser");
            return;
        }
        let this = self.clone();
        self.runtime.spawn(async move {
            let shown = this.clone();
            let show = move |start: &store::PairStart| {
                let pairing = StorePairing { code: start.user_code.clone(), url: start.url() };
                *lock(&shown.store.pairing) = Some(pairing.clone());
                shown.emit_store_status(None);
                open_link(&pairing.url);
            };
            let result = store::pair(&http_client(), &store::device_label(), show).await;
            *lock(&this.store.pairing) = None;
            this.store.pairing_busy.store(false, Ordering::SeqCst);
            match result {
                Ok(_) => {
                    this.emit_store_status(None);
                    this.refresh_store_account();
                    this.refresh_store_list();
                }
                Err(e) => this.emit_store_status(Some(format!("{e:#}"))),
            }
        });
    }

    pub(super) fn store_sign_out(self: &Arc<Self>) {
        let error = store::sign_out().err().map(|e| format!("{e:#}"));
        *lock(&self.store.account) = None;
        self.emit_store_status(error);
        self.refresh_store_list();
    }

    pub(super) async fn sync_store(&self, client: &Client) {
        let results = match store::sync_owned(client).await {
            Ok(results) => results,
            Err(e) => return log::info!("The store could not be reached to update owned scripts: {e:#}"),
        };
        for (internal_name, outcome) in results {
            let (ok, message) = match outcome {
                Ok(message) => (true, message),
                Err(e) => (false, format!("Could not update {internal_name}: {e:#}")),
            };
            self.send_event(&IpcEvent::StoreResult { internal_name, ok, message });
        }
    }

    pub(super) fn refresh_store_list(self: &Arc<Self>) {
        let this = self.clone();
        self.runtime.spawn(async move {
            let client = http_client();
            this.sync_store(&client).await;
            let event = match Self::fetch_store_rows(&client).await {
                Ok(scripts) => IpcEvent::StoreScripts { scripts, error: None },
                Err(e) => IpcEvent::StoreScripts { scripts: Vec::new(), error: Some(format!("{e:#}")) },
            };
            this.send_event(&event);
        });
    }

    async fn fetch_store_rows(client: &Client) -> Result<Vec<StoreScriptRow>> {
        let listings = store::catalogue(client).await?;
        let owned = if store::read_token().is_some() { store::entitlements(client).await? } else { Vec::new() };
        Ok(store_rows(listings, &owned))
    }

    fn take_install_slot(self: &Arc<Self>, internal_name: &str) -> Option<InstallSlot> {
        lock(&self.store.installs)
            .insert(internal_name.to_string())
            .then(|| InstallSlot { state: self.clone(), name: internal_name.to_string() })
    }

    pub(super) fn store_install(self: &Arc<Self>, internal_name: String) {
        let Some(slot) = self.take_install_slot(&internal_name) else {
            return self.send_event(&IpcEvent::StoreResult {
                internal_name,
                ok: false,
                message: "Already working on this script".to_string(),
            });
        };
        let this = self.clone();
        self.runtime.spawn(async move {
            let result = install_listing(&http_client(), &internal_name).await;
            drop(slot);
            let (ok, message) = match result {
                Ok(message) => (true, message),
                Err(e) => (false, format!("{e:#}")),
            };
            this.send_event(&IpcEvent::StoreResult { internal_name, ok, message });
            this.refresh_store_list();
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ui::ipc::tests::{drain_events, test_state};
    use serde_json::json;
    use tokio::task;

    fn listing(name: &str, paid: bool) -> StorePlugin {
        serde_json::from_value(json!({
            "internalName": name,
            "version": "1.0.0",
            "paid": paid,
            "requiresSubscription": true,
            "storeUrl": format!("https://store/{name}"),
        }))
        .unwrap()
    }

    #[tokio::test]
    async fn a_second_install_of_the_same_script_is_refused_until_the_first_ends() {
        let (state, mut rx) = test_state("store-install-twice");
        let slot = state.take_install_slot("gates").unwrap();
        state.store_install("gates".into());
        assert_eq!(
            drain_events(&mut rx),
            vec![json!({"type": "store_result", "internal_name": "gates", "ok": false, "message": "Already working on this script"})]
        );
        drop(slot);
        assert!(state.take_install_slot("gates").is_some());
    }

    #[tokio::test]
    async fn a_second_sign_in_during_a_pairing_is_ignored() {
        let (state, mut rx) = test_state("store-pairing");
        state.store.pairing_busy.store(true, Ordering::SeqCst);
        state.store_sign_in();
        task::yield_now().await;
        assert!(drain_events(&mut rx).is_empty());
        assert!(state.store.pairing_busy.load(Ordering::SeqCst));
    }

    #[test]
    fn rows_join_listings_with_what_the_player_owns() {
        let owned: Vec<Entitlement> =
            serde_json::from_value(json!([{"internalName": "a", "expiresAt": "2026-12-20T10:00:00Z", "trial": true}])).unwrap();
        let rows = store_rows(vec![listing("a", true), listing("b", false)], &owned);
        assert_eq!(rows.len(), 2);
        assert!(rows[0].owned && rows[0].trial && !rows[0].pending);
        assert_eq!(rows[0].expires_at.as_deref(), Some("2026-12-20T10:00:00Z"));
        assert_eq!(rows[0].name, "a");
        assert!(rows[0].installable);
        assert!(!rows[1].owned && !rows[1].installable);
    }
}
