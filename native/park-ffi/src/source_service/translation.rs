use super::*;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::sync::Weak;
use std::time::Instant;
use tokio::sync::Mutex;

type TranslationKey = (String, String);

#[derive(Default)]
pub(super) struct TranslationState {
    ready: VecDeque<(TranslationKey, String)>,
    pending: HashMap<TranslationKey, Weak<Mutex<()>>>,
    limited_until: Option<Instant>,
}

impl TranslationState {
    fn lookup(&mut self, key: &TranslationKey) -> Result<Option<String>> {
        if let Some(index) = self.ready.iter().position(|(cached, _)| cached == key) {
            let entry = self.ready.remove(index).unwrap();
            let text = entry.1.clone();
            self.ready.push_back(entry);
            return Ok(Some(text));
        }
        if self
            .limited_until
            .is_some_and(|deadline| deadline > Instant::now())
        {
            return Err(SourceFailure::Limit);
        }
        Ok(None)
    }

    fn gate(&mut self, key: &TranslationKey) -> Arc<Mutex<()>> {
        self.pending.retain(|_, gate| gate.strong_count() > 0);
        if let Some(gate) = self.pending.get(key).and_then(Weak::upgrade) {
            return gate;
        }
        let gate = Arc::new(Mutex::new(()));
        self.pending.insert(key.clone(), Arc::downgrade(&gate));
        gate
    }
}

#[uniffi::export]
impl SourceService {
    pub fn translate_text(
        &self,
        text: String,
        target: String,
        request: Arc<Request>,
    ) -> Result<String> {
        if text.trim().is_empty()
            || text.encode_utf16().count() > 1000
            || !park_domain::settings::valid("translateTargets", &json!([target]))
        {
            return Err(SourceFailure::Unsupported);
        }
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        let key = (target, text);
        let state = || {
            self.translations
                .lock()
                .map_err(|_| SourceFailure::Unavailable)
        };
        let gate = {
            let mut cache = state()?;
            if let Some(hit) = cache.lookup(&key)? {
                return Ok(hit);
            }
            cache.gate(&key)
        };
        // The next caller can take over immediately if the one doing the network read is cancelled.
        let _leader = self.routes.runtime.block_on(async {
            tokio::select! {
                biased;
                _ = request.cancelled.cancelled() => Err(SourceFailure::Cancelled),
                guard = gate.lock() => Ok(guard),
            }
        })?;
        if let Some(hit) = state()?.lookup(&key)? {
            return Ok(hit);
        }
        let (target, text) = &key;
        let host = "translate.googleapis.com";
        let mut url = Url::parse("https://translate.googleapis.com/translate_a/single").unwrap();
        url.query_pairs_mut().extend_pairs([
            ("client", "gtx"),
            ("sl", "auto"),
            ("tl", target),
            ("dt", "t"),
            ("q", text),
        ]);
        let session = self
            .routes
            .sessions
            .partition("_translation", Purpose::Translation)
            .map_err(|_| SourceFailure::Storage)?;
        let response = self
            .routes
            .runtime
            .block_on(self.routes.transport.execute(
                &session,
                &[host.to_owned()],
                park_net::Request {
                    url,
                    method: "GET".parse().unwrap(),
                    headers: Default::default(),
                    body: None,
                    connect_address: None,
                    follow_redirects: false,
                },
                512_000,
                Duration::from_secs(12),
                &request.cancelled,
            ))
            .map_err(|err| match err {
                park_net::Error::Cancelled => SourceFailure::Cancelled,
                _ => SourceFailure::Unavailable,
            })?;
        if response.status.as_u16() == 429 {
            let wait = response
                .headers
                .get("retry-after")
                .and_then(|header| header.to_str().ok())
                .and_then(|text| text.trim().parse::<u64>().ok())
                .unwrap_or(30)
                .clamp(30, 86_400);
            let mut cache = state()?;
            let deadline = Instant::now() + Duration::from_secs(wait);
            cache.limited_until = Some(
                cache
                    .limited_until
                    .map_or(deadline, |old| old.max(deadline)),
            );
            return Err(SourceFailure::Limit);
        }
        if !response.status.is_success() {
            return Err(SourceFailure::Unavailable);
        }
        let body: Value =
            serde_json::from_slice(&response.body).map_err(|_| SourceFailure::Unavailable)?;
        let sections = body[0].as_array().ok_or(SourceFailure::Unavailable)?;
        let mut translated = String::new();
        for section in sections {
            // The service can append metadata-only rows to a sentence list.
            if let Some(part) = section[0].as_str() {
                translated.push_str(part);
            }
        }
        let translated = translated.trim();
        if translated.is_empty() {
            return Err(SourceFailure::Unavailable);
        }
        if translated.len() <= 16_384 {
            let mut cache = state()?;
            cache.ready.push_back((key, translated.to_owned()));
            if cache.ready.len() > 512 {
                cache.ready.pop_front();
            }
        }
        Ok(translated.to_owned())
    }
}
