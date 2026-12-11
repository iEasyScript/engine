use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;

use anyhow::Result;
use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use tao::event_loop::EventLoopProxy;
use tao::window::Window;
use tokio::task::spawn_blocking;
use url::Url;
use wry::http::Request;
use wry::{PageLoadEvent, WebView, WebViewBuilder};

use super::assets::UiAssets;
use super::ipc::{lock, IpcEvent, IpcState};
use crate::auth::oauth::{self, ConsentReply, ConsentRequest, PkceChallenge};
use crate::auth::types::{AuthTokens, Session};
use crate::auth::{session, user};
use crate::http_client;

const STYLESHEET_LINK: &str = r#"<link rel="stylesheet" href="style.css">"#;
const SCRIPT_TAG: &str = r#"<script src="app.js"></script>"#;
const HERO_IMAGE_URL: &str = r#"url("hero.jpg")"#;
const FAILED_PAGE: &str = "<!DOCTYPE html><html><body><p>Failed to load UI</p></body></html>";

#[derive(Debug)]
pub enum UserEvent {
    EvalScript(String),
    CloseApp,
    OpenLogin,
    AuthNavigate(String),
    AuthClose,
}

fn asset(name: &str) -> Option<String> {
    UiAssets::get(name).map(|file| String::from_utf8_lossy(&file.data).into_owned())
}

pub(crate) fn main_page() -> String {
    let css = asset("style.css").map(|css| inline_hero_image(&css, UiAssets::get("hero.jpg").map(|f| f.data.into_owned())));
    compose_page(asset("index.html"), css, asset("app.js"))
}

fn inline_hero_image(css: &str, image: Option<Vec<u8>>) -> String {
    let replacement = match image {
        Some(bytes) => format!(r#"url("data:image/jpeg;base64,{}")"#, STANDARD.encode(bytes)),
        None => "none".to_string(),
    };
    css.replace(HERO_IMAGE_URL, &replacement)
}

fn compose_page(index: Option<String>, css: Option<String>, js: Option<String>) -> String {
    let Some(index) = index else { return FAILED_PAGE.to_string() };
    let style = format!("<style>{}</style>", css.unwrap_or_default());
    let script = format!("<script>{}</script>", js.unwrap_or_default());
    let (head, rest) = index.split_once(STYLESHEET_LINK).unwrap_or((&index, ""));
    let (body, tail) = rest.split_once(SCRIPT_TAG).unwrap_or((rest, ""));
    let mut page = String::with_capacity(index.len() + style.len() + script.len());
    page.push_str(head);
    page.push_str(&style);
    page.push_str(body);
    page.push_str(&script);
    page.push_str(tail);
    page
}

fn build(builder: WebViewBuilder<'_>, window: &Window) -> Result<WebView> {
    #[cfg(any(target_os = "linux", target_os = "dragonfly", target_os = "freebsd", target_os = "netbsd", target_os = "openbsd"))]
    {
        use anyhow::anyhow;
        use tao::platform::unix::WindowExtUnix;
        use wry::WebViewBuilderExtUnix;
        let vbox = window.default_vbox().ok_or_else(|| anyhow!("No default vbox on tao window"))?;
        Ok(builder.build_gtk(vbox)?)
    }
    #[cfg(not(any(target_os = "linux", target_os = "dragonfly", target_os = "freebsd", target_os = "netbsd", target_os = "openbsd")))]
    {
        Ok(builder.build(window)?)
    }
}

pub fn create_main_webview(window: &Window, state: Arc<IpcState>, _proxy: EventLoopProxy<UserEvent>) -> Result<WebView> {
    let builder = WebViewBuilder::new()
        .with_html(main_page())
        .with_devtools(cfg!(debug_assertions))
        .with_ipc_handler(move |request: Request<String>| {
            if let Err(e) = state.handle_message(request.body()) {
                log::error!("Dropped a message from the page: {e:#}");
            }
        });
    build(builder, window)
}

#[cfg(windows)]
pub fn fit_to_window(webview: &WebView, window: &Window) {
    use wry::dpi::{PhysicalPosition, PhysicalSize};
    use wry::Rect;
    let size = window.inner_size();
    let bounds = Rect { position: PhysicalPosition::new(0, 0).into(), size: PhysicalSize::new(size.width, size.height).into() };
    if let Err(e) = webview.set_bounds(bounds) {
        log::warn!("Could not fit the page to the window: {e}");
    }
}

#[cfg(not(windows))]
pub fn fit_to_window(_webview: &WebView, _window: &Window) {}

pub(crate) fn redact(url: &str) -> String {
    match Url::parse(url) {
        Ok(parsed) => format!("{}://{}{}", parsed.scheme(), parsed.host_str().unwrap_or(""), parsed.path()),
        Err(_) => "<unreadable address>".to_string(),
    }
}

#[derive(Default)]
struct RedirectGate(AtomicBool);

impl RedirectGate {
    fn accept(&self, url: &str, expected_state: &str) -> Option<Result<String>> {
        if self.0.swap(true, Ordering::SeqCst) {
            return None;
        }
        let code = oauth::extract_auth_code(url, expected_state);
        if code.is_err() {
            self.0.store(false, Ordering::SeqCst);
        }
        Some(code)
    }
}

struct ParkedConsent {
    tokens: AuthTokens,
    request: ConsentRequest,
}

#[derive(Default)]
struct ConsentParking(Mutex<Option<ParkedConsent>>);

impl ConsentParking {
    fn park(&self, parked: ParkedConsent) {
        *lock(&self.0) = Some(parked);
    }

    fn is_parked(&self) -> bool {
        lock(&self.0).is_some()
    }

    fn take_for(&self, url: &str) -> Option<(ParkedConsent, ConsentReply)> {
        let mut slot = lock(&self.0);
        slot.as_ref()?;
        let Some(reply) = oauth::consent_reply_from_url(url) else {
            log::warn!("The consent redirect to {} carried no id_token", redact(url));
            return None;
        };
        slot.take().map(|parked| (parked, reply))
    }
}

fn check_consent(reply: &ConsentReply, request: &ConsentRequest) -> Result<(), String> {
    oauth::verify_consent_state(reply, &request.state)
        .and_then(|()| oauth::verify_consent_nonce(&reply.id_token, &request.nonce))
        .map_err(|e| format!("Consent token rejected: {e:#}"))
}

enum ConsentOutcome {
    Reply(ConsentReply),
    Cancelled,
    Failed(String),
}

fn consent_outcome(joined: thread::Result<Result<ConsentReply>>, cancelled: bool) -> ConsentOutcome {
    match joined {
        Ok(Ok(reply)) => ConsentOutcome::Reply(reply),
        Ok(Err(_)) if cancelled => ConsentOutcome::Cancelled,
        Ok(Err(e)) => ConsentOutcome::Failed(format!("Consent callback failed: {e:#}")),
        Err(_) => ConsentOutcome::Failed("Consent callback failed unexpectedly".to_string()),
    }
}

struct AuthFlow {
    state: Arc<IpcState>,
    proxy: Mutex<EventLoopProxy<UserEvent>>,
    pkce: PkceChallenge,
    gate: RedirectGate,
    parking: ConsentParking,
}

impl AuthFlow {
    fn send(&self, event: UserEvent) {
        if lock(&self.proxy).send_event(event).is_err() {
            log::warn!("The window loop has closed; dropped a sign-in window command");
        }
    }

    fn login_error(&self, message: String) {
        log::warn!("Sign-in failed: {message}");
        self.state.send_event(&IpcEvent::LoginError { message });
    }

    fn on_navigation(self: &Arc<Self>, url: &str) -> bool {
        if oauth::is_login_redirect(url) {
            self.take_login_redirect(url);
            return false;
        }
        if oauth::is_consent_redirect(url) && self.parking.is_parked() {
            self.take_consent_redirect(url);
            return false;
        }
        true
    }

    fn take_login_redirect(self: &Arc<Self>, url: &str) {
        match self.gate.accept(url, &self.pkce.state) {
            None => log::debug!("Ignored a repeated login redirect"),
            Some(Err(e)) => self.login_error(format!("Login redirect rejected: {e:#}")),
            Some(Ok(code)) => {
                let flow = self.clone();
                self.state.runtime().spawn(async move { flow.exchange_and_consent(code).await });
            }
        }
    }

    fn take_consent_redirect(self: &Arc<Self>, url: &str) {
        let Some((parked, reply)) = self.parking.take_for(url) else { return };
        let flow = self.clone();
        self.state.runtime().spawn(async move { flow.complete(parked.tokens, &parked.request, reply).await });
    }

    async fn exchange_and_consent(self: Arc<Self>, code: String) {
        let tokens = match oauth::exchange_code(&http_client(), &code, &self.pkce.verifier).await {
            Ok(tokens) => tokens,
            Err(e) => return self.login_error(format!("Token exchange failed: {e:#}")),
        };
        let request = ConsentRequest::new(&tokens.id_token);
        let cancel = self.state.begin_consent_wait();
        let server = match oauth::start_consent_callback_server(cancel.clone()) {
            Ok(server) => server,
            Err(e) => return self.consent_through_window(tokens, request, e),
        };
        self.send(UserEvent::AuthNavigate(request.url.clone()));
        let joined = spawn_blocking(move || server.join()).await;
        let joined = joined.unwrap_or_else(|_| Err(Box::new("the consent wait stopped")));
        match consent_outcome(joined, cancel.load(Ordering::SeqCst)) {
            ConsentOutcome::Reply(reply) => self.complete(tokens, &request, reply).await,
            ConsentOutcome::Cancelled => log::info!("The sign-in window was closed before consent finished"),
            ConsentOutcome::Failed(message) => self.login_error(message),
        }
    }

    fn consent_through_window(&self, tokens: AuthTokens, request: ConsentRequest, bind_error: anyhow::Error) {
        log::warn!(
            "Could not listen on 127.0.0.1:80 for the consent reply ({bind_error:#}). Give the launcher CAP_NET_BIND_SERVICE \
             or lower net.ipv4.ip_unprivileged_port_start to 80 to fix this; reading the reply from the sign-in window instead"
        );
        let url = request.url.clone();
        self.parking.park(ParkedConsent { tokens, request });
        self.send(UserEvent::AuthNavigate(url));
    }

    async fn complete(&self, tokens: AuthTokens, request: &ConsentRequest, reply: ConsentReply) {
        if let Err(message) = check_consent(&reply, request) {
            return self.login_error(message);
        }
        match finish_session(tokens, reply.id_token).await {
            Ok(session) => {
                self.state.add_session(session);
                self.send(UserEvent::AuthClose);
            }
            Err(message) => self.login_error(message),
        }
    }
}

async fn finish_session(tokens: AuthTokens, consent_id_token: String) -> Result<Session, String> {
    let client = http_client();
    let session_id = session::create_session(&client, &consent_id_token).await.map_err(|e| format!("Session creation failed: {e:#}"))?;
    let user = user::get_user(&client, &tokens.sub, &tokens.access_token).await.map_err(|e| format!("User fetch failed: {e:#}"))?;
    let accounts = user::get_accounts(&client, &session_id).await.map_err(|e| format!("Accounts fetch failed: {e:#}"))?;
    Ok(Session { user, accounts, tokens, session_id, consent_id_token: Some(consent_id_token) })
}

pub fn create_auth_webview(
    window: &Window,
    login_url: &str,
    state: Arc<IpcState>,
    proxy: EventLoopProxy<UserEvent>,
    pkce: PkceChallenge,
) -> Result<WebView> {
    let flow = Arc::new(AuthFlow {
        state,
        proxy: Mutex::new(proxy),
        pkce,
        gate: RedirectGate::default(),
        parking: ConsentParking::default(),
    });
    let navigating = flow.clone();
    let loading = flow;
    let builder = WebViewBuilder::new()
        .with_url(login_url)
        .with_devtools(cfg!(debug_assertions))
        .with_navigation_handler(move |url: String| navigating.on_navigation(&url))
        .with_on_page_load_handler(move |event: PageLoadEvent, url: String| {
            let stage = match event {
                PageLoadEvent::Started => "started",
                PageLoadEvent::Finished => "finished",
            };
            log::info!("Sign-in page load {stage}: {}", redact(&url));
            if matches!(event, PageLoadEvent::Started) {
                loading.on_navigation(&url);
            }
        });
    build(builder, window)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::oauth::fake_jwt;
    use anyhow::anyhow;

    #[test]
    fn the_hero_image_is_inlined_as_a_data_url() {
        let css = r#".hero-art { background: url("hero.jpg") right / cover; }"#;
        let out = inline_hero_image(css, Some(vec![0xFF, 0xD8, 0xFF]));
        assert!(out.contains(r#"url("data:image/jpeg;base64,/9j/")"#), "{out}");
        assert!(!out.contains("hero.jpg"));
    }

    #[test]
    fn a_missing_hero_image_leaves_no_broken_url() {
        let out = inline_hero_image(r#"a { background: url("hero.jpg"); }"#, None);
        assert_eq!(out, "a { background: none; }");
    }

    #[test]
    fn the_main_page_carries_the_hero_image() {
        let page = main_page();
        assert!(page.contains("data:image/jpeg;base64,"));
        assert!(!page.contains(HERO_IMAGE_URL));
    }
    use serde_json::json;

    const LOGIN: &str = "https://secure.runescape.com/m=weblogin/launcher-redirect";

    fn tokens() -> AuthTokens {
        AuthTokens { access_token: "a".into(), id_token: "i".into(), refresh_token: "r".into(), sub: "s".into(), expiry: 0 }
    }

    fn request() -> ConsentRequest {
        ConsentRequest { url: "https://account.jagex.com/consent".into(), nonce: "n0nce".into(), state: "st8".into() }
    }

    #[test]
    fn the_page_inlines_the_stylesheet_and_script() {
        let index = format!("<head>{STYLESHEET_LINK}</head><body><main></main>{SCRIPT_TAG}</body>");
        let page = compose_page(Some(index), Some("body{}".into()), Some("go()".into()));
        assert_eq!(page, "<head><style>body{}</style></head><body><main></main><script>go()</script></body>");
        let empty = compose_page(Some(format!("{STYLESHEET_LINK}{SCRIPT_TAG}")), None, None);
        assert_eq!(empty, "<style></style><script></script>");
        assert!(compose_page(None, None, None).contains("Failed to load UI"));
    }

    #[test]
    fn the_shipped_page_references_resolve_inline() {
        let page = main_page();
        assert!(!page.contains(STYLESHEET_LINK));
        assert!(!page.contains(SCRIPT_TAG));
        assert!(page.contains("window.__projectx_callback"));
    }

    #[test]
    fn redacted_addresses_keep_no_query_or_fragment() {
        assert_eq!(redact("http://localhost/#id_token=secret"), "http://localhost/");
        assert_eq!(redact(&format!("{LOGIN}?code=c&state=s")), LOGIN);
        assert_eq!(redact("not a url"), "<unreadable address>");
    }

    #[test]
    fn a_second_login_redirect_is_ignored() {
        let gate = RedirectGate::default();
        let url = format!("{LOGIN}?code=c1&state=good");
        assert_eq!(gate.accept(&url, "good").unwrap().unwrap(), "c1");
        assert!(gate.accept(&url, "good").is_none());
    }

    #[test]
    fn a_rejected_state_lets_a_later_valid_redirect_through() {
        let gate = RedirectGate::default();
        assert!(gate.accept(&format!("{LOGIN}?code=c1&state=evil"), "good").unwrap().is_err());
        assert!(gate.accept(&format!("{LOGIN}?code=c1"), "good").unwrap().is_err());
        assert_eq!(gate.accept(&format!("{LOGIN}?code=c2&state=good"), "good").unwrap().unwrap(), "c2");
    }

    #[test]
    fn the_fallback_completes_only_when_the_redirect_carries_an_id_token() {
        let parking = ConsentParking::default();
        assert!(parking.take_for("http://localhost/#id_token=t&state=st8").is_none());
        parking.park(ParkedConsent { tokens: tokens(), request: request() });
        assert!(parking.take_for("http://localhost/#error=denied").is_none());
        assert!(parking.is_parked());
        let (parked, reply) = parking.take_for("http://localhost/#id_token=t&state=st8").unwrap();
        assert_eq!(reply.id_token, "t");
        assert_eq!(parked.request.nonce, "n0nce");
        assert!(!parking.is_parked());
        assert!(parking.take_for("http://localhost/#id_token=t&state=st8").is_none());
    }

    #[test]
    fn a_cancelled_consent_wait_is_silent() {
        assert!(matches!(consent_outcome(Ok(Err(anyhow!(oauth::CONSENT_CANCELLED))), true), ConsentOutcome::Cancelled));
        match consent_outcome(Ok(Err(anyhow!("refused"))), false) {
            ConsentOutcome::Failed(message) => assert_eq!(message, "Consent callback failed: refused"),
            _ => panic!("a real failure must be reported"),
        }
        match consent_outcome(Err(Box::new("boom")), false) {
            ConsentOutcome::Failed(message) => assert_eq!(message, "Consent callback failed unexpectedly"),
            _ => panic!("a panic must be reported"),
        }
    }

    #[test]
    fn consent_needs_the_matching_state_and_nonce() {
        let good = fake_jwt(&json!({"nonce": "n0nce"}));
        let ok = ConsentReply { id_token: good.clone(), state: Some("st8".into()) };
        assert!(check_consent(&ok, &request()).is_ok());
        let wrong_nonce = ConsentReply { id_token: fake_jwt(&json!({"nonce": "other"})), state: Some("st8".into()) };
        assert!(check_consent(&wrong_nonce, &request()).unwrap_err().starts_with("Consent token rejected: "));
        let no_nonce = ConsentReply { id_token: fake_jwt(&json!({})), state: Some("st8".into()) };
        assert!(check_consent(&no_nonce, &request()).is_err());
        let wrong_state = ConsentReply { id_token: good.clone(), state: Some("evil".into()) };
        assert!(check_consent(&wrong_state, &request()).unwrap_err().starts_with("Consent token rejected: "));
        let no_state = ConsentReply { id_token: good, state: None };
        assert!(check_consent(&no_state, &request()).is_err());
    }
}
