use std::time::Duration;

use reqwest::Client;
use tokio::time::timeout;

use crate::auth::oauth::{self, is_rejection};
use crate::auth::types::{AuthTokens, Session, User};
use crate::config::{Credentials, SavedSession};

const REFRESH_MARGIN_MS: u64 = 5 * 60 * 1000;
const REFRESH_TIMEOUT: Duration = Duration::from_secs(10);

pub fn restore(creds: &Credentials) -> Vec<Session> {
    creds.sessions.iter().filter_map(restored).collect()
}

fn restored(saved: &SavedSession) -> Option<Session> {
    let session_id = saved.session_id.clone().filter(|_| !saved.accounts.is_empty());
    let Some(session_id) = session_id else {
        log::warn!("The saved sign-in for {} is from an older launcher; sign in again to use it", saved.display_name);
        return None;
    };
    Some(Session {
        user: User { id: None, user_id: saved.user_id.clone(), display_name: saved.display_name.clone(), suffix: String::new() },
        accounts: saved.accounts.clone(),
        tokens: AuthTokens {
            access_token: saved.access_token.clone(),
            id_token: saved.id_token.clone(),
            refresh_token: saved.refresh_token.clone(),
            sub: saved.user_id.clone(),
            expiry: saved.expiry,
        },
        session_id,
        consent_id_token: saved.consent_id_token.clone(),
    })
}

fn needs_refresh(expiry: u64, now_ms: u64) -> bool {
    expiry < now_ms.saturating_add(REFRESH_MARGIN_MS)
}

enum Refresh {
    Kept,
    Renewed(AuthTokens),
    Rejected,
}

async fn refresh_one(client: &Client, endpoint: &str, saved: &SavedSession) -> Refresh {
    let attempt = timeout(REFRESH_TIMEOUT, oauth::refresh_token_at(client, endpoint, &saved.refresh_token)).await;
    match attempt {
        Ok(Ok(tokens)) => Refresh::Renewed(tokens),
        Ok(Err(e)) if is_rejection(&e) => {
            log::warn!("Jagex no longer accepts the saved sign-in for {}: {e:#}", saved.display_name);
            Refresh::Rejected
        }
        Ok(Err(e)) => {
            log::warn!("Could not refresh the sign-in for {}, keeping it for later: {e:#}", saved.display_name);
            Refresh::Kept
        }
        Err(_) => {
            log::warn!("Refreshing the sign-in for {} timed out, keeping it for later", saved.display_name);
            Refresh::Kept
        }
    }
}

pub async fn refresh_expiring(client: &Client, endpoint: &str, creds: &mut Credentials, now_ms: u64) {
    let mut kept = Vec::with_capacity(creds.sessions.len());
    for mut saved in creds.sessions.drain(..) {
        if !needs_refresh(saved.expiry, now_ms) {
            kept.push(saved);
            continue;
        }
        match refresh_one(client, endpoint, &saved).await {
            Refresh::Renewed(tokens) => {
                saved.access_token = tokens.access_token;
                saved.id_token = tokens.id_token;
                saved.refresh_token = tokens.refresh_token;
                saved.expiry = tokens.expiry;
                kept.push(saved);
            }
            Refresh::Kept => kept.push(saved),
            Refresh::Rejected => {}
        }
    }
    creds.sessions = kept;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::oauth::fake_jwt;
    use crate::auth::types::Account;
    use crate::testing::{closed_port, serve, Reply};
    use serde_json::json;

    const NOW: u64 = 1_000_000_000;

    fn saved(user: &str, expiry: u64) -> SavedSession {
        SavedSession {
            user_id: user.into(),
            display_name: user.into(),
            access_token: "old-access".into(),
            id_token: "old-id".into(),
            refresh_token: format!("refresh-{user}"),
            expiry,
            accounts: vec![Account { account_id: "c".into(), display_name: None, user_hash: "h".into() }],
            session_id: Some("sid".into()),
            consent_id_token: None,
            last_account_id: None,
        }
    }

    #[test]
    fn incomplete_saves_are_skipped_and_complete_ones_restored() {
        let mut no_accounts = saved("a", 0);
        no_accounts.accounts.clear();
        let mut no_session = saved("b", 0);
        no_session.session_id = None;
        let creds = Credentials { sessions: vec![no_accounts, no_session, saved("c", 7)] };
        let restored = restore(&creds);
        assert_eq!(restored.len(), 1);
        assert_eq!(restored[0].tokens.sub, "c");
        assert_eq!(restored[0].user.id, None);
        assert_eq!(restored[0].user.suffix, "");
        assert_eq!(restored[0].tokens.expiry, 7);
    }

    #[tokio::test]
    async fn only_sessions_near_expiry_are_refreshed_and_only_rejections_are_dropped() {
        let fresh_id = fake_jwt(&json!({"sub": "soon"}));
        let reply = format!(r#"{{"access_token":"new","id_token":"{fresh_id}","refresh_token":"r2","expires_in":3600}}"#);
        let server = serve(move |request| {
            if request.body.contains("refresh-rejected") {
                Reply::status(400, r#"{"error":"invalid_grant"}"#)
            } else if request.body.contains("refresh-flaky") {
                Reply::status(503, "")
            } else {
                Reply::ok(reply.clone())
            }
        });
        let mut creds = Credentials {
            sessions: vec![
                saved("soon", NOW + 4 * 60 * 1000),
                saved("later", NOW + 10 * 60 * 1000),
                saved("rejected", NOW - 1),
                saved("flaky", NOW - 1),
            ],
        };
        refresh_expiring(&Client::new(), &server.url("/token"), &mut creds, NOW).await;
        let users: Vec<&str> = creds.sessions.iter().map(|s| s.user_id.as_str()).collect();
        assert_eq!(users, ["soon", "later", "flaky"]);
        assert_eq!(creds.sessions[0].access_token, "new");
        assert_eq!(creds.sessions[1].access_token, "old-access");
        assert_eq!(creds.sessions[2].access_token, "old-access");
        assert_eq!(server.hits().len(), 3);
        assert!(server.hits().iter().all(|r| r.method == "POST"));
    }

    #[tokio::test]
    async fn an_unreachable_token_service_keeps_every_session() {
        let mut creds = Credentials { sessions: vec![saved("a", 0)] };
        let endpoint = format!("http://127.0.0.1:{}/token", closed_port());
        refresh_expiring(&Client::new(), &endpoint, &mut creds, NOW).await;
        assert_eq!(creds.sessions.len(), 1);
    }
}
