use super::*;
use park_net::ReadScope;
use serde_json::Value;
use std::sync::Mutex;

const MAX_RETRIES: u8 = 2;

/// One page, pinned to the same installed plugin. The UI schedules attempts,
/// but only the network trace can authorize another one.
#[derive(Object)]
pub struct HomeFeedPage {
    catalog: Arc<SourceCatalog>,
    source: String,
    args: Vec<Value>,
    digest: String,
    next: Mutex<Option<(ReadScope, u8)>>,
}

#[uniffi::export]
impl SourceService {
    pub fn home_feed_page(
        &self,
        source: String,
        arguments: String,
        request: Arc<Request>,
    ) -> Result<Arc<HomeFeedPage>> {
        let args = BrowseMethod::Feed.arguments(&arguments)?;
        let (_, digest) = self
            .catalog
            .manifest_with_digest(&source, plugins::budget(&request))?;
        Ok(Arc::new(HomeFeedPage {
            catalog: self.catalog.clone(),
            source,
            args,
            digest,
            next: Mutex::new(Some((ReadScope::observe_home_feed(), MAX_RETRIES))),
        }))
    }
}

#[uniffi::export]
impl HomeFeedPage {
    pub fn can_retry(&self) -> bool {
        self.next.lock().is_ok_and(|next| {
            next.as_ref()
                .is_some_and(|(scope, left)| *left < MAX_RETRIES && scope.active())
        })
    }

    pub fn read(&self, request: Arc<Request>) -> Result<BrowseResult> {
        let (scope, left) = self
            .next
            .lock()
            .map_err(|_| SourceFailure::Storage)?
            .take()
            .ok_or(SourceFailure::Cancelled)?;
        if !scope.active() {
            return Err(SourceFailure::Cancelled);
        }
        let trace = Arc::new(scope);
        let output = self.catalog.invoke_identified(
            &self.source,
            "feed",
            &self.args,
            plugins::browse_budget("feed", &request).with_read_scope(trace.clone()),
            Some(&self.digest),
        );
        let transient_http = output.as_ref().is_ok_and(|(_, response, _)| {
            response["ok"] == false
                && response["error"]["code"] == "HTTP"
                && matches!(
                    response["error"]["status"].as_u64(),
                    Some(408 | 500 | 502 | 503 | 504)
                )
        });
        let result = output.map_err(SourceFailure::from).and_then(|response| {
            BrowseResult::from_response(
                &self.catalog,
                &self.source,
                "feed",
                &self.args,
                &trace,
                response,
            )
        });
        if left > 0
            && !request.cancelled.is_cancelled()
            && (transient_http
                || matches!(
                    result,
                    Err(SourceFailure::Network
                        | SourceFailure::Connection
                        | SourceFailure::Dns
                        | SourceFailure::Timeout
                        | SourceFailure::ReceiveTimeout)
                ))
        {
            if let Some(retry) = trace.feed_retry() {
                *self.next.lock().map_err(|_| SourceFailure::Storage)? = Some((retry, left - 1));
            }
        }
        result
    }
}
