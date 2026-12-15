use super::accounts::SiteDocumentSession;
use super::*;
use serde_json::Value;
use std::sync::atomic::{AtomicBool, Ordering};

pub(super) fn confirmation_page(manifest: &Value, raw: &Value) -> Option<Url> {
    let text = raw
        .as_str()
        .filter(|s| s.len() <= 8192 && !s.chars().any(char::is_control))?;
    let page = Url::parse(text).ok()?;
    let domains = SourceService::declared_domains(manifest);
    (park_net::public_https(&page) && park_net::authorize(&page, &domains).is_ok()).then_some(page)
}

#[derive(Record)]
pub struct BrowseResult {
    pub content: Option<String>,
    pub confirmation: Option<Arc<ManualRead>>,
}

impl BrowseResult {
    pub(super) fn from_response(
        catalog: &Arc<SourceCatalog>,
        source: &str,
        method: &'static str,
        args: &[Value],
        trace: &park_net::ReadScope,
        (manifest, response, digest): (Value, Value, String),
    ) -> Result<Self> {
        if response["ok"] == false
            && matches!(
                response["error"]["code"].as_str(),
                Some("CONFIRM_REQUIRED" | "VERIFICATION_REQUIRED" | "CLOUDFLARE")
            )
        {
            if let Some(page) = confirmation_page(&manifest, &response["error"]["url"]) {
                let scope = trace.replay(&page).map(Arc::new);
                return Ok(Self {
                    content: None,
                    confirmation: Some(Arc::new(ManualRead {
                        page,
                        source: source.to_owned(),
                        digest,
                        method,
                        args: args.to_vec(),
                        catalog: catalog.clone(),
                        scope,
                        consumed: AtomicBool::new(false),
                    })),
                });
            }
        }
        Ok(Self {
            content: Some(downloads::checked(response)?.to_string()),
            confirmation: None,
        })
    }
}

#[derive(Record)]
pub struct PlaybackConfirmation {
    pub url: String,
    pub session: Arc<SiteDocumentSession>,
}

impl SourceService {
    pub(super) fn playback_value(
        &self,
        source: &str,
        manifest: &Value,
        digest: &str,
        output: Value,
        request: &Request,
    ) -> Result<Value> {
        let target = confirmation_page(manifest, &output["error"]["url"]);
        let result = downloads::checked(output);
        if let (Err(SourceFailure::ConfirmationRequired), Some(page)) = (&result, target) {
            let window = self.catalog.manual_read_window(
                source,
                digest,
                &page,
                &plugins::budget(request),
            )?;
            *request
                .playback_page
                .lock()
                .map_err(|_| SourceFailure::Storage)? = Some(PlaybackConfirmation {
                url: page.to_string(),
                session: Arc::new(SiteDocumentSession(window)),
            });
        }
        result
    }
}

#[uniffi::export]
impl SourceService {
    pub fn playback_confirmation(
        &self,
        source: String,
        request: Arc<Request>,
    ) -> Result<PlaybackConfirmation> {
        let budget = plugins::budget(&request);
        let (manifest, digest) = self.catalog.manifest_with_digest(&source, budget.clone())?;
        let page = [
            &manifest["media"]["origin"],
            &manifest["network"]["origin"],
            &manifest["homepage"],
        ]
        .into_iter()
        .find_map(|raw| confirmation_page(&manifest, raw))
        .ok_or(SourceFailure::Configuration)?;
        let window = self
            .catalog
            .manual_read_window(&source, &digest, &page, &budget)?;
        Ok(PlaybackConfirmation {
            url: page.to_string(),
            session: Arc::new(SiteDocumentSession(window)),
        })
    }
}

#[derive(Object)]
pub struct ManualRead {
    pub(super) page: Url,
    pub(super) source: String,
    pub(super) digest: String,
    pub(super) method: &'static str,
    pub(super) args: Vec<Value>,
    pub(super) catalog: Arc<SourceCatalog>,
    pub(super) scope: Option<Arc<park_net::ReadScope>>,
    pub(super) consumed: AtomicBool,
}

#[uniffi::export]
impl ManualRead {
    pub fn url(&self) -> String {
        self.page.to_string()
    }

    pub fn can_read_again(&self) -> bool {
        self.scope.as_ref().is_some_and(|scope| scope.active())
            && !self.consumed.load(Ordering::Acquire)
    }

    pub fn session(&self, request: Arc<Request>) -> Result<Arc<SiteDocumentSession>> {
        if !self.can_read_again() {
            return Err(SourceFailure::Cancelled);
        }
        Ok(Arc::new(SiteDocumentSession(
            self.catalog.manual_read_window(
                &self.source,
                &self.digest,
                &self.page,
                &plugins::budget(&request),
            )?,
        )))
    }

    /// 只对原来真实发过同源 GET/HEAD 或已声明只读且内容相同的文本查询提供一次恢复。用户关闭页面不触发调用。
    pub fn read_again(&self, request: Arc<Request>) -> Result<String> {
        let scope = self.scope.as_ref().ok_or(SourceFailure::Unsupported)?;
        if !scope.active() || self.consumed.swap(true, Ordering::AcqRel) {
            return Err(SourceFailure::Cancelled);
        }
        let (_, output) = self.catalog.invoke_installed(
            &self.source,
            self.method,
            &self.args,
            plugins::browse_budget(self.method, &request).with_read_scope(scope.clone()),
            Some(&self.digest),
        )?;
        Ok(downloads::checked(output)?.to_string())
    }
}
