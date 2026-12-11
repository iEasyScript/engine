use anyhow::{bail, Context, Result};
use reqwest::header::ACCEPT;
use reqwest::Client;
use serde_json::json;

use super::types::SessionResponse;

pub(crate) const SESSIONS_ENDPOINT: &str = "https://auth.jagex.com/game-session/v1/sessions";

pub async fn create_session(client: &Client, id_token: &str) -> Result<String> {
    create_session_at(client, SESSIONS_ENDPOINT, id_token).await
}

pub(crate) async fn create_session_at(client: &Client, endpoint: &str, id_token: &str) -> Result<String> {
    let response = client
        .post(endpoint)
        .header(ACCEPT, "application/json")
        .json(&json!({ "idToken": id_token }))
        .send()
        .await
        .context("could not reach Jagex's game-session service")?;
    let status = response.status();
    if !status.is_success() {
        let body = response.text().await.unwrap_or_default();
        bail!("Jagex would not create a game session ({status}): {}", body.trim());
    }
    let session: SessionResponse = response.json().await.context("Jagex's game-session reply was not understood")?;
    Ok(session.session_id)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{serve, Reply};

    #[tokio::test]
    async fn a_session_id_is_read_from_the_reply() {
        let server = serve(|_| Reply::ok(r#"{"sessionId":"S-1"}"#));
        let id = create_session_at(&Client::new(), &server.url("/s"), "consent").await.unwrap();
        assert_eq!(id, "S-1");
        let sent = &server.hits()[0];
        assert_eq!(sent.body, r#"{"idToken":"consent"}"#);
        assert_eq!(sent.header("content-type"), Some("application/json"));
    }

    #[tokio::test]
    async fn a_refusal_names_the_status() {
        let server = serve(|_| Reply::status(403, "nope"));
        let error = create_session_at(&Client::new(), &server.url("/s"), "t").await.unwrap_err();
        assert!(error.to_string().contains("403"));
    }
}
