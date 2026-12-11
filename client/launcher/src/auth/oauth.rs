use std::collections::HashMap;
use std::error::Error;
use std::fmt;
use std::io::{BufRead, BufReader, ErrorKind, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, bail, Context, Result};
use base64::engine::general_purpose::{STANDARD_NO_PAD, URL_SAFE_NO_PAD};
use base64::Engine;
use rand::distr::Alphanumeric;
use rand::Rng;
use reqwest::header::ACCEPT;
use reqwest::{Client, StatusCode};
use serde_json::Value;
use sha2::{Digest, Sha256};
use url::{form_urlencoded, Url};

use super::types::{AuthTokens, TokenResponse};

const AUTHORIZE_ENDPOINT: &str = "https://account.jagex.com/oauth2/auth";
pub const TOKEN_ENDPOINT: &str = "https://account.jagex.com/oauth2/token";
pub const REVOKE_ENDPOINT: &str = "https://account.jagex.com/oauth2/revoke";
const LAUNCHER_CLIENT_ID: &str = "com_jagex_auth_desktop_launcher";
const LAUNCHER_REDIRECT: &str = "https://secure.runescape.com/m=weblogin/launcher-redirect";
const LAUNCHER_SCOPE: &str = "openid offline gamesso.token.create user.profile.read";
const CONSENT_CLIENT_ID: &str = "1fddee4e-b100-4f4e-b2b0-097f9088f9d2";
const CONSENT_REDIRECT: &str = "http://localhost";
const CONSENT_SCOPE: &str = "openid offline";
const VERIFIER_LENGTH: usize = 43;
const RANDOM_TOKEN_LENGTH: usize = 16;
const CALLBACK_IO_TIMEOUT: Duration = Duration::from_secs(5);
const CALLBACK_POLL: Duration = Duration::from_millis(50);

pub const CONSENT_CANCELLED: &str = "consent wait cancelled";
pub const CONSENT_WAIT: Duration = Duration::from_secs(120);

#[derive(Debug, Clone)]
pub struct PkceChallenge {
    pub verifier: String,
    pub challenge: String,
    pub state: String,
}

#[derive(Debug, Clone)]
pub struct ConsentRequest {
    pub url: String,
    pub nonce: String,
    pub state: String,
}

impl ConsentRequest {
    pub fn new(launcher_id_token: &str) -> ConsentRequest {
        let nonce = generate_nonce();
        let state = random_token(RANDOM_TOKEN_LENGTH);
        ConsentRequest { url: build_consent_url(launcher_id_token, &nonce, &state), nonce, state }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConsentReply {
    pub id_token: String,
    pub state: Option<String>,
}

#[derive(Debug)]
pub struct TokenRejected {
    pub status: StatusCode,
    pub body: String,
}

impl fmt::Display for TokenRejected {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Jagex rejected the token request ({}): {}", self.status, self.body.trim())
    }
}

impl Error for TokenRejected {}

pub fn is_rejection(error: &anyhow::Error) -> bool {
    error.downcast_ref::<TokenRejected>().is_some()
}

pub fn generate_pkce() -> PkceChallenge {
    let verifier = random_token(VERIFIER_LENGTH);
    let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()));
    PkceChallenge { verifier, challenge, state: random_token(RANDOM_TOKEN_LENGTH) }
}

pub fn generate_nonce() -> String {
    random_token(RANDOM_TOKEN_LENGTH)
}

fn random_token(length: usize) -> String {
    rand::rng().sample_iter(&Alphanumeric).take(length).map(char::from).collect()
}

pub fn build_login_url(pkce: &PkceChallenge) -> String {
    with_query(
        AUTHORIZE_ENDPOINT,
        &[
            ("auth_method", ""),
            ("login_type", ""),
            ("flow", "launcher"),
            ("response_type", "code"),
            ("client_id", LAUNCHER_CLIENT_ID),
            ("redirect_uri", LAUNCHER_REDIRECT),
            ("code_challenge", &pkce.challenge),
            ("code_challenge_method", "S256"),
            ("prompt", "login"),
            ("scope", LAUNCHER_SCOPE),
            ("state", &pkce.state),
        ],
    )
}

pub fn build_consent_url(id_token: &str, nonce: &str, state: &str) -> String {
    with_query(
        AUTHORIZE_ENDPOINT,
        &[
            ("id_token_hint", id_token),
            ("nonce", nonce),
            ("prompt", "consent"),
            ("redirect_uri", CONSENT_REDIRECT),
            ("response_type", "id_token code"),
            ("state", state),
            ("client_id", CONSENT_CLIENT_ID),
            ("scope", CONSENT_SCOPE),
        ],
    )
}

fn with_query(base: &str, pairs: &[(&str, &str)]) -> String {
    let query: Vec<String> = pairs.iter().map(|(k, v)| format!("{}={}", percent_encode(k), percent_encode(v))).collect();
    format!("{base}?{}", query.join("&"))
}

fn percent_encode(text: &str) -> String {
    text.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => (b as char).to_string(),
            other => format!("%{other:02X}"),
        })
        .collect()
}

pub fn is_login_redirect(url: &str) -> bool {
    url.starts_with(LAUNCHER_REDIRECT)
}

pub fn is_consent_redirect(url: &str) -> bool {
    url.starts_with(CONSENT_REDIRECT)
}

pub fn extract_auth_code(url: &str, expected_state: &str) -> Result<String> {
    let parsed = Url::parse(url).context("the sign-in redirect is not a valid address")?;
    let params: HashMap<String, String> = parsed.query_pairs().into_owned().collect();
    if let Some(error) = params.get("error") {
        bail!("Jagex reported {error}");
    }
    match params.get("state") {
        None => bail!("the sign-in redirect carried no state"),
        Some(state) if state != expected_state => bail!("the sign-in redirect's state does not match this window"),
        Some(_) => {}
    }
    params
        .get("code")
        .filter(|code| !code.is_empty())
        .cloned()
        .ok_or_else(|| anyhow!("the sign-in redirect carried no code"))
}

pub fn consent_reply_from_url(url: &str) -> Option<ConsentReply> {
    let (_, fragment) = url.split_once('#')?;
    consent_reply_from_params(fragment)
}

fn consent_reply_from_params(encoded: &str) -> Option<ConsentReply> {
    let params = decode_params(encoded);
    let id_token = params.get("id_token").filter(|t| !t.is_empty())?.clone();
    Some(ConsentReply { id_token, state: params.get("state").cloned() })
}

fn decode_params(encoded: &str) -> HashMap<String, String> {
    form_urlencoded::parse(encoded.as_bytes()).into_owned().collect()
}

pub fn verify_consent_state(reply: &ConsentReply, expected_state: &str) -> Result<()> {
    match reply.state.as_deref() {
        None => bail!("the consent reply carried no state"),
        Some(state) if state != expected_state => bail!("the consent reply's state does not match this window"),
        Some(_) => Ok(()),
    }
}

pub fn verify_consent_nonce(id_token: &str, expected_nonce: &str) -> Result<()> {
    let claims = jwt_claims(id_token)?;
    match claims.get("nonce").and_then(Value::as_str) {
        None => bail!("the consent token carries no nonce"),
        Some(nonce) if nonce != expected_nonce => bail!("the consent token's nonce does not match this sign-in"),
        Some(_) => Ok(()),
    }
}

fn jwt_claims(token: &str) -> Result<Value> {
    let parts: Vec<&str> = token.split('.').collect();
    if parts.len() != 3 {
        bail!("the token is malformed");
    }
    let payload = parts[1].trim_end_matches('=');
    let bytes = URL_SAFE_NO_PAD
        .decode(payload)
        .or_else(|_| STANDARD_NO_PAD.decode(payload))
        .context("the token's payload is not base64")?;
    serde_json::from_slice(&bytes).context("the token's payload is not JSON")
}

fn subject_of(id_token: &str) -> Result<String> {
    jwt_claims(id_token)?
        .get("sub")
        .and_then(Value::as_str)
        .map(str::to_string)
        .ok_or_else(|| anyhow!("the id token names no user"))
}

pub fn start_consent_callback_server(cancel: Arc<AtomicBool>) -> Result<JoinHandle<Result<ConsentReply>>> {
    start_callback_server(SocketAddr::from(([127, 0, 0, 1], 80)), cancel, CONSENT_WAIT)
}

pub(crate) fn start_callback_server(
    address: SocketAddr,
    cancel: Arc<AtomicBool>,
    wait: Duration,
) -> Result<JoinHandle<Result<ConsentReply>>> {
    let listener = TcpListener::bind(address).with_context(|| format!("could not listen on {address}"))?;
    listener.set_nonblocking(true)?;
    let handle = thread::Builder::new()
        .name("consent-callback".into())
        .spawn(move || wait_for_consent(listener, &cancel, Instant::now() + wait))?;
    Ok(handle)
}

enum CallbackOutcome {
    Received(ConsentReply),
    Refused(String),
    KeepWaiting,
}

fn wait_for_consent(listener: TcpListener, cancel: &AtomicBool, deadline: Instant) -> Result<ConsentReply> {
    loop {
        if cancel.load(Ordering::SeqCst) {
            bail!(CONSENT_CANCELLED);
        }
        if Instant::now() >= deadline {
            bail!("Jagex's consent page did not answer within {} seconds", CONSENT_WAIT.as_secs());
        }
        match listener.accept() {
            Ok((stream, _)) => match answer_callback(stream) {
                CallbackOutcome::Received(reply) => return Ok(reply),
                CallbackOutcome::Refused(reason) => bail!(reason),
                CallbackOutcome::KeepWaiting => {}
            },
            Err(e) if e.kind() == ErrorKind::WouldBlock => thread::sleep(CALLBACK_POLL),
            Err(e) => bail!("the consent listener failed: {e}"),
        }
    }
}

fn answer_callback(mut stream: TcpStream) -> CallbackOutcome {
    if stream.set_nonblocking(false).is_err()
        || stream.set_read_timeout(Some(CALLBACK_IO_TIMEOUT)).is_err()
        || stream.set_write_timeout(Some(CALLBACK_IO_TIMEOUT)).is_err()
    {
        return CallbackOutcome::KeepWaiting;
    }
    let Some(target) = request_target(&stream) else { return CallbackOutcome::KeepWaiting };
    let Some(query) = target.strip_prefix("/callback?") else {
        respond(&mut stream, "200 OK", "text/html; charset=utf-8", FORWARDING_PAGE);
        return CallbackOutcome::KeepWaiting;
    };
    if let Some(reply) = consent_reply_from_params(query) {
        respond(&mut stream, "200 OK", "text/plain", "");
        return CallbackOutcome::Received(reply);
    }
    let params = decode_params(query);
    if let Some(error) = params.get("error") {
        respond(&mut stream, "200 OK", "text/plain", "");
        let detail = params.get("error_description").map(|d| format!(": {d}")).unwrap_or_default();
        return CallbackOutcome::Refused(format!("Jagex refused the consent ({error}{detail})"));
    }
    respond(&mut stream, "400 Bad Request", "text/plain", "");
    CallbackOutcome::KeepWaiting
}

fn request_target(stream: &TcpStream) -> Option<String> {
    let mut reader = BufReader::new(stream.try_clone().ok()?);
    let mut line = String::new();
    reader.read_line(&mut line).ok()?;
    let mut parts = line.split_whitespace();
    if parts.next()? != "GET" {
        return None;
    }
    let target = parts.next()?.to_string();
    loop {
        let mut header = String::new();
        match reader.read_line(&mut header) {
            Ok(0) => break,
            Ok(_) if header.trim().is_empty() => break,
            Ok(_) => {}
            Err(_) => break,
        }
    }
    Some(target)
}

fn respond(stream: &mut TcpStream, status: &str, content_type: &str, body: &str) {
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        body.len()
    );
    let _ = stream.write_all(head.as_bytes()).and_then(|_| stream.write_all(body.as_bytes()));
}

const FORWARDING_PAGE: &str = r#"<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>Project X</title></head>
<body style="font-family:system-ui,sans-serif;background:#0c1118;color:#ece4d4;text-align:center;padding-top:22vh">
<p id="m">Finishing sign-in...</p>
<script>
var m = document.getElementById("m");
var reply = location.hash.substring(1);
function done(ok) { m.textContent = ok ? "Login complete. You can close this window." : "Sign-in did not finish. Close this window and try again."; }
if (!reply) { done(false); } else { fetch("/callback?" + reply).then(function (r) { done(r.ok); }, function () { done(false); }); }
</script>
</body></html>"#;

pub async fn exchange_code(client: &Client, code: &str, verifier: &str) -> Result<AuthTokens> {
    exchange_code_at(client, TOKEN_ENDPOINT, code, verifier).await
}

pub(crate) async fn exchange_code_at(client: &Client, endpoint: &str, code: &str, verifier: &str) -> Result<AuthTokens> {
    let form = [
        ("grant_type", "authorization_code"),
        ("client_id", LAUNCHER_CLIENT_ID),
        ("code", code),
        ("code_verifier", verifier),
        ("redirect_uri", LAUNCHER_REDIRECT),
    ];
    token_request(client, endpoint, &form).await
}

pub async fn refresh_token_at(client: &Client, endpoint: &str, refresh_tok: &str) -> Result<AuthTokens> {
    let form = [("grant_type", "refresh_token"), ("client_id", LAUNCHER_CLIENT_ID), ("refresh_token", refresh_tok)];
    token_request(client, endpoint, &form).await
}

pub async fn revoke_token_at(client: &Client, endpoint: &str, access_token: &str) -> Result<()> {
    client
        .post(endpoint)
        .form(&[("token", access_token), ("client_id", LAUNCHER_CLIENT_ID)])
        .send()
        .await
        .context("could not reach Jagex to revoke the sign-in")?;
    Ok(())
}

async fn token_request(client: &Client, endpoint: &str, form: &[(&str, &str)]) -> Result<AuthTokens> {
    let response = client
        .post(endpoint)
        .header(ACCEPT, "application/json")
        .form(form)
        .send()
        .await
        .context("could not reach Jagex's sign-in service")?;
    let status = response.status();
    if !status.is_success() {
        let body = response.text().await.unwrap_or_default();
        if matches!(status, StatusCode::BAD_REQUEST | StatusCode::UNAUTHORIZED) {
            return Err(TokenRejected { status, body }.into());
        }
        bail!("Jagex's sign-in service answered {status}: {}", body.trim());
    }
    let tokens: TokenResponse = response.json().await.context("Jagex's token reply was not understood")?;
    tokens_from(tokens)
}

fn tokens_from(response: TokenResponse) -> Result<AuthTokens> {
    let sub = subject_of(&response.id_token)?;
    Ok(AuthTokens {
        expiry: unix_millis().saturating_add(response.expires_in.saturating_mul(1000)),
        access_token: response.access_token,
        id_token: response.id_token,
        refresh_token: response.refresh_token,
        sub,
    })
}

pub fn unix_millis() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

#[cfg(test)]
pub(crate) fn fake_jwt(claims: &Value) -> String {
    format!("e30.{}.c2ln", URL_SAFE_NO_PAD.encode(claims.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{closed_port, serve, Reply};
    use base64::engine::general_purpose::STANDARD;
    use serde_json::json;

    #[test]
    fn pkce_verifier_and_challenge_follow_rfc_7636() {
        let a = generate_pkce();
        let b = generate_pkce();
        assert_eq!(a.verifier.len(), 43);
        assert!(a.verifier.chars().all(|c| c.is_ascii_alphanumeric()));
        assert_eq!(a.state.len(), 16);
        assert_eq!(a.challenge, URL_SAFE_NO_PAD.encode(Sha256::digest(a.verifier.as_bytes())));
        assert!(!a.challenge.contains('='));
        assert_ne!(a.verifier, b.verifier);
        assert_ne!(a.state, b.state);
    }

    #[test]
    fn the_login_url_carries_every_parameter_encoded() {
        let pkce = PkceChallenge { verifier: "v".into(), challenge: "abc-_".into(), state: "STATE123".into() };
        let url = build_login_url(&pkce);
        assert!(url.starts_with("https://account.jagex.com/oauth2/auth?"));
        for part in [
            "auth_method=&",
            "login_type=&",
            "flow=launcher",
            "response_type=code",
            "client_id=com_jagex_auth_desktop_launcher",
            "redirect_uri=https%3A%2F%2Fsecure.runescape.com%2Fm%3Dweblogin%2Flauncher-redirect",
            "code_challenge=abc-_",
            "code_challenge_method=S256",
            "prompt=login",
            "scope=openid%20offline%20gamesso.token.create%20user.profile.read",
            "state=STATE123",
        ] {
            assert!(url.contains(part), "{part} missing from {url}");
        }
        let parsed = Url::parse(&url).unwrap();
        let scope = parsed.query_pairs().find(|(k, _)| k == "scope").unwrap().1.into_owned();
        assert_eq!(scope, LAUNCHER_SCOPE);
    }

    #[test]
    fn the_consent_request_carries_its_own_nonce_and_state() {
        let request = ConsentRequest::new("hint");
        let parsed = Url::parse(&request.url).unwrap();
        let params: HashMap<String, String> = parsed.query_pairs().into_owned().collect();
        assert_eq!(params["nonce"], request.nonce);
        assert_eq!(params["state"], request.state);
        assert_eq!(params["response_type"], "id_token code");
        assert_eq!(params["client_id"], CONSENT_CLIENT_ID);
        assert_eq!(params["redirect_uri"], "http://localhost");
        assert_eq!(params["id_token_hint"], "hint");
    }

    #[test]
    fn the_login_redirect_needs_the_matching_state_and_a_code() {
        let base = "https://secure.runescape.com/m=weblogin/launcher-redirect";
        assert_eq!(extract_auth_code(&format!("{base}?code=C&state=S"), "S").unwrap(), "C");
        assert!(extract_auth_code(&format!("{base}?code=C&state=X"), "S").is_err());
        assert!(extract_auth_code(&format!("{base}?code=C"), "S").is_err());
        assert!(extract_auth_code(&format!("{base}?state=S"), "S").is_err());
        assert!(extract_auth_code("not a url", "S").is_err());
        assert!(is_login_redirect(&format!("{base}?code=C")));
        assert!(!is_login_redirect("https://account.jagex.com/"));
    }

    #[test]
    fn the_consent_fragment_gives_its_token_and_state() {
        let reply = consent_reply_from_url("http://localhost/#id_token=T&code=c").unwrap();
        assert_eq!(reply, ConsentReply { id_token: "T".into(), state: None });
        assert_eq!(consent_reply_from_url("http://localhost/#code=c"), None);
        assert_eq!(consent_reply_from_url("http://localhost/?id_token=T"), None);
        let reply = consent_reply_from_url("http://localhost#state=S&id_token=T").unwrap();
        assert!(verify_consent_state(&reply, "S").is_ok());
        assert!(verify_consent_state(&reply, "Z").is_err());
        let stateless = ConsentReply { id_token: "T".into(), state: None };
        assert!(verify_consent_state(&stateless, "S").is_err());
        assert!(is_consent_redirect("http://localhost/#id_token=T"));
    }

    #[test]
    fn the_consent_nonce_must_be_present_and_match() {
        assert!(verify_consent_nonce(&fake_jwt(&json!({"nonce": "N"})), "N").is_ok());
        assert!(verify_consent_nonce(&fake_jwt(&json!({"nonce": "M"})), "N").is_err());
        assert!(verify_consent_nonce(&fake_jwt(&json!({"sub": "x"})), "N").is_err());
        assert!(verify_consent_nonce("only.two", "N").is_err());
        let standard = format!("e30.{}.sig", STANDARD.encode(json!({"nonce": "N", "pad": "??>>"}).to_string()));
        assert!(verify_consent_nonce(&standard, "N").is_ok());
    }

    fn token_body(id_token: &str) -> String {
        json!({"access_token": "A", "id_token": id_token, "refresh_token": "R", "expires_in": 3600}).to_string()
    }

    #[tokio::test]
    async fn an_exchange_computes_expiry_and_reads_the_user() {
        let id_token = fake_jwt(&json!({"sub": "user-1"}));
        let body = token_body(&id_token);
        let server = serve(move |_| Reply::ok(body.clone()));
        let before = unix_millis();
        let tokens = exchange_code_at(&Client::new(), &server.url("/token"), "code", "verifier").await.unwrap();
        assert_eq!(tokens.sub, "user-1");
        assert!(tokens.expiry >= before + 3_600_000 && tokens.expiry <= unix_millis() + 3_600_000);
        let sent = &server.hits()[0];
        assert!(sent.body.contains("grant_type=authorization_code"));
        assert!(sent.body.contains("code_verifier=verifier"));
        assert_eq!(sent.header("content-type"), Some("application/x-www-form-urlencoded"));
    }

    #[tokio::test]
    async fn a_token_without_a_user_is_an_error() {
        let body = token_body(&fake_jwt(&json!({"nonce": "n"})));
        let server = serve(move |_| Reply::ok(body.clone()));
        assert!(refresh_token_at(&Client::new(), &server.url("/t"), "r").await.is_err());
    }

    #[tokio::test]
    async fn only_a_refusal_counts_as_a_rejected_token() {
        let refused = serve(|_| Reply::status(400, r#"{"error":"invalid_grant"}"#));
        let error = refresh_token_at(&Client::new(), &refused.url("/t"), "r").await.unwrap_err();
        assert!(is_rejection(&error));
        assert!(error.to_string().contains("400"));

        let broken = serve(|_| Reply::status(503, "down"));
        let error = refresh_token_at(&Client::new(), &broken.url("/t"), "r").await.unwrap_err();
        assert!(!is_rejection(&error));
        assert!(error.to_string().contains("503"));

        let unreachable = format!("http://127.0.0.1:{}/t", closed_port());
        let error = refresh_token_at(&Client::new(), &unreachable, "r").await.unwrap_err();
        assert!(!is_rejection(&error));
    }

    fn get(port: u16, target: &str) -> String {
        use std::io::Read;
        let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
        stream.write_all(format!("GET {target} HTTP/1.1\r\nHost: localhost\r\n\r\n").as_bytes()).unwrap();
        let mut reply = String::new();
        let _ = stream.read_to_string(&mut reply);
        reply
    }

    fn callback_server(wait: Duration) -> (u16, Arc<AtomicBool>, JoinHandle<Result<ConsentReply>>) {
        let port = closed_port();
        let cancel = Arc::new(AtomicBool::new(false));
        let handle = start_callback_server(SocketAddr::from(([127, 0, 0, 1], port)), cancel.clone(), wait).unwrap();
        (port, cancel, handle)
    }

    #[test]
    fn the_callback_server_forwards_the_fragment_and_returns_the_token() {
        let (port, _cancel, handle) = callback_server(Duration::from_secs(10));
        assert!(get(port, "/").contains("/callback?"));
        assert!(get(port, "/callback?code=c").starts_with("HTTP/1.1 400"));
        assert!(get(port, "/callback?id_token=TOKEN&state=S").starts_with("HTTP/1.1 200"));
        let reply = handle.join().unwrap().unwrap();
        assert_eq!(reply, ConsentReply { id_token: "TOKEN".into(), state: Some("S".into()) });
        assert!(TcpListener::bind(("127.0.0.1", port)).is_ok());
    }

    #[test]
    fn the_callback_server_stops_when_cancelled_or_out_of_time() {
        let (port, cancel, handle) = callback_server(Duration::from_secs(10));
        cancel.store(true, Ordering::SeqCst);
        assert_eq!(handle.join().unwrap().unwrap_err().to_string(), CONSENT_CANCELLED);
        assert!(TcpListener::bind(("127.0.0.1", port)).is_ok());

        let (_, _, handle) = callback_server(Duration::from_millis(100));
        let error = handle.join().unwrap().unwrap_err().to_string();
        assert_ne!(error, CONSENT_CANCELLED);
    }

    #[test]
    fn a_consent_refusal_ends_the_wait_with_jagexs_reason() {
        let (port, _cancel, handle) = callback_server(Duration::from_secs(10));
        get(port, "/callback?error=access_denied&error_description=no");
        let error = handle.join().unwrap().unwrap_err().to_string();
        assert!(error.contains("access_denied"), "{error}");
    }
}
