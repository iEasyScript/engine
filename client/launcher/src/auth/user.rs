use anyhow::{bail, Context, Result};
use reqwest::header::ACCEPT;
use reqwest::Client;

use super::types::{Account, User};

const USERS_BASE: &str = "https://api.jagex.com/v1/users";
pub(crate) const ACCOUNTS_ENDPOINT: &str = "https://auth.jagex.com/game-session/v1/accounts";

pub async fn get_user(client: &Client, user_id: &str, access_token: &str) -> Result<User> {
    get_user_at(client, USERS_BASE, user_id, access_token).await
}

pub(crate) async fn get_user_at(client: &Client, base: &str, user_id: &str, access_token: &str) -> Result<User> {
    let response = client
        .get(format!("{base}/{user_id}/displayName"))
        .bearer_auth(access_token)
        .send()
        .await
        .context("could not reach Jagex's profile service")?;
    if !response.status().is_success() {
        bail!("Jagex would not share the account's name ({})", response.status());
    }
    response.json().await.context("Jagex's profile reply was not understood")
}

pub async fn get_accounts(client: &Client, session_id: &str) -> Result<Vec<Account>> {
    get_accounts_at(client, ACCOUNTS_ENDPOINT, session_id).await
}

pub(crate) async fn get_accounts_at(client: &Client, endpoint: &str, session_id: &str) -> Result<Vec<Account>> {
    let response = client
        .get(endpoint)
        .bearer_auth(session_id)
        .header(ACCEPT, "application/json")
        .send()
        .await
        .context("could not reach Jagex's character list")?;
    if !response.status().is_success() {
        bail!("Jagex would not list the characters ({})", response.status());
    }
    response.json().await.context("Jagex's character list was not understood")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{serve, Reply};

    #[tokio::test]
    async fn characters_parse_with_and_without_names() {
        let server = serve(|_| {
            Reply::ok(r#"[{"accountId":"1","displayName":"Zezima","userHash":"h1"},{"accountId":"2","userHash":"h2"}]"#)
        });
        let accounts = get_accounts_at(&Client::new(), &server.url("/a"), "SID").await.unwrap();
        assert_eq!(accounts.len(), 2);
        assert_eq!(accounts[0].display_name.as_deref(), Some("Zezima"));
        assert_eq!(accounts[1].display_name, None);
        assert_eq!(server.hits()[0].header("authorization"), Some("Bearer SID"));
    }

    #[tokio::test]
    async fn the_profile_is_read_from_the_display_name_endpoint() {
        let server = serve(|_| Reply::ok(r#"{"userId":"u1","displayName":"Name"}"#));
        let user = get_user_at(&Client::new(), &server.url("/users"), "u1", "AT").await.unwrap();
        assert_eq!(user.display_name, "Name");
        assert!(user.suffix.is_empty() && user.id.is_none());
        assert_eq!(server.hits()[0].path, "/users/u1/displayName");
    }

    #[tokio::test]
    async fn a_refused_character_list_names_the_status() {
        let server = serve(|_| Reply::status(401, "secret body"));
        let error = get_accounts_at(&Client::new(), &server.url("/a"), "SID").await.unwrap_err().to_string();
        assert!(error.contains("401") && !error.contains("secret"));
    }
}
