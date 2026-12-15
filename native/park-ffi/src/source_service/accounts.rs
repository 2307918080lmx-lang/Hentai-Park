use super::*;
use serde_json::{json, Value};
use std::collections::HashMap;

fn source_option_value(json_value: &str) -> Result<Value> {
    if json_value.len() > 524288 {
        return Err(SourceFailure::Unsupported);
    }
    serde_json::from_str(json_value).map_err(|_| SourceFailure::Unsupported)
}

#[derive(uniffi::Record)]
pub struct SiteAccount {
    pub logged_in: bool,
    pub name: String,
    pub configured: bool,
}

#[derive(Object)]
pub struct SiteDocumentSession(pub(super) park_net::SiteWindow);
#[derive(uniffi::Record)]
pub struct SiteCookie {
    pub address: String,
    pub header: String,
}
#[uniffi::export]
impl SiteDocumentSession {
    pub fn request_headers(&self) -> Result<HashMap<String, String>> {
        self.0
            .request_headers()
            .map_err(|_| SourceFailure::Unavailable)
    }
    pub fn user_agent(&self) -> Option<String> {
        self.0.user_agent()
    }
    pub fn active(&self) -> bool {
        self.0.active()
    }
    pub fn allows(&self, address: String) -> bool {
        url::Url::parse(&address).is_ok_and(|u| self.0.allowed(&u))
    }
    pub fn for_webview(&self) -> Result<Vec<SiteCookie>> {
        Ok(self
            .0
            .seed()
            .map_err(|_| SourceFailure::Unavailable)?
            .into_iter()
            .map(|(address, header)| SiteCookie { address, header })
            .collect())
    }
    pub fn finish_verification(
        &self,
        address: String,
        cookies: Vec<String>,
        user_agent: String,
    ) -> Result<()> {
        let url = url::Url::parse(&address).map_err(|_| SourceFailure::Unsupported)?;
        self.0
            .finish_verification(&url, &cookies, &user_agent)
            .map_err(|_| SourceFailure::Unavailable)
    }
    pub fn finish_login(&self, address: String, cookies: Vec<String>) -> Result<()> {
        let url = url::Url::parse(&address).map_err(|_| SourceFailure::Unsupported)?;
        self.0
            .finish_login(&url, &cookies)
            .map_err(|_| SourceFailure::Unavailable)
    }
}
#[uniffi::export]
impl SourceService {
    pub fn site_document(
        &self,
        source: String,
        address: String,
        login: bool,
        request: Arc<Request>,
    ) -> Result<Arc<SiteDocumentSession>> {
        let url = url::Url::parse(&address).map_err(|_| SourceFailure::Unsupported)?;
        Ok(Arc::new(SiteDocumentSession(self.catalog.site_window(
            &source,
            &url,
            login,
            plugins::budget(&request),
        )?)))
    }
    pub fn source_options(&self, source: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .source_options(&source, None, false, plugins::budget(&request))?
            .to_string())
    }

    pub fn set_source_option(
        &self,
        source: String,
        name: String,
        json_value: String,
        request: Arc<Request>,
    ) -> Result<String> {
        let value = source_option_value(&json_value)?;
        Ok(self
            .catalog
            .source_options(
                &source,
                Some((&name, value)),
                false,
                plugins::budget(&request),
            )?
            .to_string())
    }

    pub fn plugin_options(&self, source: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .source_options(&source, None, true, plugins::budget(&request))?
            .to_string())
    }

    pub fn set_plugin_option(
        &self,
        source: String,
        name: String,
        json_value: String,
        request: Arc<Request>,
    ) -> Result<String> {
        let value = source_option_value(&json_value)?;
        Ok(self
            .catalog
            .source_options(
                &source,
                Some((&name, value)),
                true,
                plugins::budget(&request),
            )?
            .to_string())
    }

    pub fn site_account(&self, source: String, request: Arc<Request>) -> Result<SiteAccount> {
        let (_, raw) =
            self.catalog
                .invoke(&source, "account.status", &[], plugins::budget(&request))?;
        let status = downloads::checked(raw)?;
        let logged_in = status["loggedIn"]
            .as_bool()
            .ok_or(SourceFailure::Unsupported)?;
        Ok(SiteAccount {
            logged_in,
            name: status["name"].as_str().unwrap_or_default().into(),
            configured: status["configured"].as_bool().unwrap_or(logged_in),
        })
    }

    pub fn set_managed_account(
        &self,
        source: String,
        enabled: bool,
        request: Arc<Request>,
    ) -> Result<()> {
        downloads::checked(self.catalog.set_managed_account(
            &source,
            enabled,
            plugins::budget(&request),
        )?)?;
        Ok(())
    }

    /// 调用方显式提交后才执行一次。凭据只交给该源声明的表单，返回值只包含用户可见状态。
    pub fn sign_in(
        &self,
        source: String,
        values: HashMap<String, String>,
        request: Arc<Request>,
    ) -> Result<SiteAccount> {
        let call = plugins::budget(&request);
        let manifest = self.catalog.manifest(&source, call.clone())?;
        let fields = manifest["account"]["fields"]
            .as_array()
            .ok_or(SourceFailure::Unsupported)?;
        if values.is_empty()
            || values.len() > 32
            || fields.iter().any(|field| {
                field["optional"].as_bool() != Some(true)
                    && field["key"]
                        .as_str()
                        .and_then(|key| values.get(key))
                        .is_none_or(|value| value.trim().is_empty())
            })
            || values.iter().any(|(key, v)| {
                v.len() > 262144 || !fields.iter().any(|f| f["key"] == key.as_str())
            })
        {
            return Err(SourceFailure::Unsupported);
        }
        let (_, raw) = self
            .catalog
            .invoke(&source, "account.login", &[json!(values)], call)?;
        let result = downloads::checked(raw)?;
        if manifest["capabilities"]["status"] == true {
            let status = self.site_account(source, request)?;
            if !status.logged_in {
                return Err(SourceFailure::LoginRequired);
            }
            return Ok(status);
        }
        let name = result
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or_default();
        Ok(SiteAccount {
            logged_in: true,
            configured: true,
            name: name.into(),
        })
    }

    pub fn sign_out(&self, source: String, request: Arc<Request>) -> Result<()> {
        let (_, raw) =
            self.catalog
                .invoke(&source, "account.logout", &[], plugins::budget(&request))?;
        downloads::checked(raw)?;
        Ok(())
    }
}
