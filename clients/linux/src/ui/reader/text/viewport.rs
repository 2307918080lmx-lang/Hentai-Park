use super::*;
use park_ffi::{
    novel_translation_ranges, NovelTranslationRange, ProgressStore, Request, SourceService,
    TranslatedPassage,
};
use std::{
    collections::BTreeMap,
    sync::{Mutex, OnceLock},
};

pub(super) type Cache = Arc<Mutex<BTreeMap<i64, String>>>;

pub(super) struct Translation {
    pub text: Arc<String>,
    pub cache: Cache,
    pub store: Arc<ProgressStore>,
    pub service: Arc<SourceService>,
    pub locale: String,
    pub engine: String,
    units: OnceLock<Vec<u16>>,
    ranges: OnceLock<Vec<NovelTranslationRange>>,
}
impl Translation {
    pub fn new(app: &App, text: Arc<String>, cache: Cache) -> Arc<Self> {
        Arc::new(Self {
            text,
            cache,
            store: app.store.clone(),
            service: app.service.clone(),
            locale: app.locale(),
            engine: app
                .pref("translateEngine")
                .as_str()
                .unwrap_or("google")
                .into(),
            units: OnceLock::new(),
            ranges: OnceLock::new(),
        })
    }
    pub fn ranges(&self) -> &[NovelTranslationRange] {
        self.ranges
            .get_or_init(|| novel_translation_ranges(self.text.to_string()))
    }
    pub fn passage(
        &self,
        range: &NovelTranslationRange,
        fetch: bool,
        r: &Arc<Request>,
    ) -> UiResult<Option<TranslatedPassage>> {
        let (start, end) = (range.start as i64, range.end as i64);
        let saved = self
            .cache
            .lock()
            .map_err(|_| "加载失败")?
            .get(&start)
            .cloned();
        let translation = match saved {
            Some(v) => v,
            None if fetch => {
                let units = self
                    .units
                    .get_or_init(|| self.text.encode_utf16().collect());
                let original = String::from_utf16(&units[start as usize..end as usize])
                    .map_err(|_| "加载失败")?;
                let target = match self.locale.as_str() {
                    "zh-Hans" => "zh-CN",
                    "zh-Hant" => "zh-TW",
                    v => v,
                };
                let v = self
                    .service
                    .translate_text(original, target.into(), r.clone())
                    .map_err(source_error)?;
                self.store
                    .save_novel_translation(
                        self.text.to_string(),
                        self.locale.clone(),
                        self.engine.clone(),
                        vec![TranslatedPassage {
                            start,
                            end,
                            translation: v.clone(),
                        }],
                    )
                    .map_err(|_| "翻译或保存失败，已保留原文和已译内容")?;
                self.cache
                    .lock()
                    .map_err(|_| "加载失败")?
                    .insert(start, v.clone());
                v
            }
            None => return Ok(None),
        };
        Ok(Some(TranslatedPassage {
            start,
            end,
            translation,
        }))
    }
}

pub(super) fn attach(
    bar: &gtk::Box,
    view: &gtk::TextView,
    preview: gtk::Label,
    panel: gtk::ScrolledWindow,
    app: Rc<App>,
    offsets: Rc<Vec<i64>>,
    translation: Arc<Translation>,
) {
    let toggle = gtk::CheckButton::with_label(&app.tr("随滚动翻译并保存"));
    bar.append(&toggle);
    let scope = Scope::default();
    let previous = Rc::new(Cell::new(None::<(i64, i64)>));
    let (stop, reset) = (scope.clone(), previous.clone());
    toggle.connect_toggled(move |b| {
        stop.cancel();
        reset.set(None);
        panel.set_visible(b.is_active());
    });
    let stop = scope.clone();
    view.connect_unmap(move |_| stop.cancel());
    let (view, toggle) = (view.downgrade(), toggle.downgrade());
    let mut settled = None;
    glib::timeout_add_local(Duration::from_millis(220), move || {
        let Some(v) = view.upgrade().filter(|v| v.is_mapped()) else {
            return glib::ControlFlow::Break;
        };
        if !toggle.upgrade().is_some_and(|t| t.is_active()) {
            settled = None;
            return glib::ControlFlow::Continue;
        }
        let rect = v.visible_rect();
        let (first, _) = v.line_at_y(rect.y());
        let (mut last, _) = v.line_at_y(rect.y() + rect.height() - 1);
        v.forward_display_line_end(&mut last);
        let (begin, end) = (first.offset(), last.offset() + 1);
        let pos = |n: i32| {
            offsets
                .get(n as usize)
                .copied()
                .unwrap_or_else(|| *offsets.last().unwrap_or(&0))
        };
        let range = (pos(begin), pos(end));
        if settled != Some(range) {
            settled = Some(range);
            previous.set(None);
            scope.cancel();
            preview.set_text(&app.tr("加载中…"));
            return glib::ControlFlow::Continue;
        }
        if previous.replace(Some(range)) != Some(range) {
            let (t, out, app) = (translation.clone(), preview.clone(), app.clone());
            scope.run(
                move |r| {
                    let segments = t.ranges();
                    let first = segments.partition_point(|p| i64::from(p.end) <= range.0);
                    let mut result = Vec::new();
                    for p in segments[first..]
                        .iter()
                        .take_while(|p| i64::from(p.start) < range.1)
                    {
                        if let Some(p) = t.passage(p, true, &r)? {
                            result.push(p.translation);
                        }
                    }
                    Ok(result.join("\n\n"))
                },
                move |v| out.set_text(&v.unwrap_or_else(|e| app.tr(e))),
            );
        }
        glib::ControlFlow::Continue
    });
}
