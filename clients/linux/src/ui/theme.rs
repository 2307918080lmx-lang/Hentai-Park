use gtk::{gdk, prelude::*};
use std::{cell::RefCell, sync::OnceLock};

thread_local! {
    static PROVIDER: RefCell<Option<gtk::CssProvider>> = const { RefCell::new(None) };
}

static SYSTEM_DARK: OnceLock<bool> = OnceLock::new();

fn detect_system_dark(settings: &gtk::Settings) -> bool {
    *SYSTEM_DARK.get_or_init(|| {
        let prefer = settings.property::<bool>("gtk-application-prefer-dark-theme");
        let name = settings
            .property::<Option<String>>("gtk-theme-name")
            .unwrap_or_default()
            .to_ascii_lowercase();
        prefer || name.contains("dark")
    })
}

pub fn install(theme_mode: i64) {
    PROVIDER.with(|slot| {
        let mut guard = slot.borrow_mut();
        if guard.is_none() {
            let provider = gtk::CssProvider::new();
            if let Some(display) = gdk::Display::default() {
                gtk::style_context_add_provider_for_display(
                    &display,
                    &provider,
                    gtk::STYLE_PROVIDER_PRIORITY_APPLICATION,
                );
            }
            *guard = Some(provider);
        }
    });
    apply(theme_mode);
}

pub fn apply(theme_mode: i64) {
    let dark = if let Some(settings) = gtk::Settings::default() {
        let system = detect_system_dark(&settings);
        let is_dark = match theme_mode {
            1 => false,
            2 => true,
            _ => system,
        };
        settings.set_gtk_application_prefer_dark_theme(is_dark);
        is_dark
    } else {
        theme_mode != 1
    };
    let css = build_css(dark);
    PROVIDER.with(|slot| {
        if let Some(provider) = slot.borrow().as_ref() {
            provider.load_from_data(&css);
        }
    });
}

fn build_css(dark: bool) -> String {
    let (
        surface,
        workspace,
        card,
        high,
        highest,
        on_surface,
        on_variant,
        outline,
        accent,
        accent_hover,
        accent_fg,
        accent_soft,
        accent_soft_fg,
        danger,
        danger_soft,
        toast_bg,
        toast_fg,
        skeleton_bg,
        shadow,
    ) = if dark {
        (
            "#11100F",
            "#181715",
            "#1E1D1A",
            "#272522",
            "#312F2B",
            "#ECE9E3",
            "#A39E94",
            "#34322E",
            "#D97757",
            "#E38768",
            "#18120F",
            "rgba(217, 119, 87, 0.22)",
            "#F3B29B",
            "#E56B6F",
            "rgba(229, 107, 111, 0.18)",
            "#2B2926",
            "#F5F2EC",
            "#2A2825",
            "rgba(0, 0, 0, 0.45)",
        )
    } else {
        (
            "#F5F3EF",
            "#FAF9F6",
            "#FFFFFF",
            "#EAE7E1",
            "#DCD8D0",
            "#1F1E1C",
            "#625E57",
            "#E0DCD4",
            "#C96442",
            "#B85434",
            "#FFFFFF",
            "rgba(201, 100, 66, 0.14)",
            "#A34829",
            "#C63D3D",
            "rgba(198, 61, 61, 0.12)",
            "#242220",
            "#FAF8F5",
            "#E6E2DA",
            "rgba(31, 30, 28, 0.16)",
        )
    };

    format!(
        r#"
window,
.background {{
    background-color: {surface};
    color: {on_surface};
}}

headerbar {{
    background-color: {surface};
    color: {on_surface};
    border-bottom: 1px solid {outline};
    box-shadow: none;
    padding: 4px 8px;
}}

.park-nav-bar {{
    background-color: {surface};
    padding: 6px 12px;
    border-bottom: 1px solid {outline};
}}

.park-workspace {{
    background-color: {workspace};
}}

.park-onboarding progressbar text {{
    color: {on_variant};
}}

.park-onboarding progressbar progress,
.park-onboarding button.suggested-action,
.park-onboarding checkbutton check:checked {{
    background-image: none;
    background-color: {accent};
    border-color: {accent};
    color: {accent_fg};
}}

.park-onboarding button.suggested-action:hover {{
    background-color: {accent_hover};
}}

.park-onboarding checkbutton {{
    padding: 4px 0;
}}

button {{
    border-radius: 8px;
    transition: background-color 150ms ease, border-color 150ms ease;
}}

button.suggested-action {{
    background-color: {accent};
    color: {accent_fg};
    border: 1px solid {accent};
    font-weight: 600;
}}

button.suggested-action:hover {{
    background-color: {accent_hover};
    border-color: {accent_hover};
}}

button.park-pill {{
    border-radius: 999px;
    padding: 5px 14px;
    background-color: {high};
    color: {on_surface};
    border: 1px solid transparent;
    font-weight: 500;
}}

button.park-pill:hover {{
    background-color: {highest};
    border-color: {outline};
}}

button.park-tab-active {{
    background-color: {accent_soft};
    color: {accent_soft_fg};
    border: 1px solid {accent};
    font-weight: 600;
}}

button.park-tab-active:hover {{
    background-color: {accent_soft};
}}

button.park-chip {{
    border-radius: 999px;
    padding: 3px 11px;
    min-height: 26px;
    background-color: {high};
    color: {on_surface};
    border: 1px solid {outline};
    font-size: 12px;
}}

button.park-chip:hover {{
    background-color: {accent_soft};
    border-color: {accent};
    color: {accent_soft_fg};
}}

.park-badge {{
    border-radius: 6px;
    padding: 2px 7px;
    background-color: {high};
    color: {on_variant};
    font-size: 11px;
    font-weight: 600;
}}

.park-badge-accent {{
    border-radius: 6px;
    padding: 2px 8px;
    background-color: {accent_soft};
    color: {accent_soft_fg};
    font-size: 11px;
    font-weight: 600;
}}

button.park-card {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 8px;
    box-shadow: none;
}}

button.park-card:hover {{
    background-color: {high};
    border-color: {accent};
}}

.park-card-box {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 12px;
}}

.park-cover-frame {{
    background-color: {high};
    border: 1px solid {outline};
    border-radius: 10px;
}}

.park-placeholder {{
    background-color: {high};
    color: {on_variant};
    border: 1px solid {outline};
    border-radius: 10px;
    font-size: 28px;
}}

.park-card-title {{
    color: {on_surface};
    font-weight: 600;
    font-size: 13px;
}}

.park-card-meta {{
    color: {on_variant};
    font-size: 11px;
}}

.park-section {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 14px;
    padding: 14px 16px;
}}

.park-section-title {{
    color: {on_surface};
    font-size: 15px;
    font-weight: 600;
}}

.park-hero {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 14px;
    padding: 16px;
}}

.park-hero-title {{
    color: {on_surface};
    font-size: 20px;
    font-weight: 600;
}}

.park-list-row {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 10px;
    padding: 8px 12px;
}}

.park-list-row:hover {{
    background-color: {high};
    border-color: {accent};
}}

.park-skeleton {{
    background-color: {skeleton_bg};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 8px;
}}

.park-skeleton-thumb {{
    background-color: {highest};
    border-radius: 8px;
}}

.park-skeleton-line {{
    background-color: {highest};
    border-radius: 4px;
    min-height: 12px;
}}

.park-toast {{
    background-color: {toast_bg};
    color: {toast_fg};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 8px 14px;
    box-shadow: 0 6px 20px {shadow};
}}

.park-toast label {{
    color: {toast_fg};
}}

.park-toast button {{
    background-color: {accent};
    color: {accent_fg};
    border-radius: 8px;
    padding: 3px 10px;
    font-weight: 600;
}}

.park-lock-overlay {{
    background-color: {workspace};
    color: {on_surface};
    padding: 32px;
}}

.park-privacy-overlay {{
    background-color: {workspace};
    color: {on_surface};
    font-size: 22px;
    font-weight: 700;
    letter-spacing: 0.02em;
}}

.park-reader-chrome {{
    background-color: rgba(20, 19, 17, 0.88);
    color: #ECE9E3;
    border: 1px solid rgba(255, 255, 255, 0.14);
    border-radius: 14px;
    padding: 8px 12px;
    box-shadow: 0 6px 22px rgba(0, 0, 0, 0.45);
}}

.park-reader-chrome label {{
    color: #ECE9E3;
}}

.park-reader-chrome button {{
    background-color: rgba(255, 255, 255, 0.12);
    color: #ECE9E3;
    border: 1px solid rgba(255, 255, 255, 0.14);
}}

.park-reader-chrome button:hover {{
    background-color: rgba(217, 119, 87, 0.35);
    border-color: {accent};
}}

.park-canvas-dark {{
    background-color: #0D0C0B;
    color: #ECE9E3;
}}

.park-danmaku {{
    background-color: rgba(15, 14, 13, 0.72);
    color: #F4F1EA;
    border-radius: 10px;
    padding: 6px 10px;
}}

.park-danmaku label {{
    color: #F4F1EA;
    font-size: 13px;
}}

button.park-danger,
.park-danger {{
    color: {danger};
    background-color: {danger_soft};
    border: 1px solid {danger};
}}

.park-bubble-user {{
    background-color: {accent_soft};
    color: {on_surface};
    border: 1px solid {accent};
    border-radius: 14px;
    padding: 10px 14px;
}}

.park-bubble-assistant {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 14px;
    padding: 10px 14px;
}}

.park-footer {{
    padding: 12px 0;
    color: {on_variant};
}}

.park-menu-btn {{
    border-radius: 6px;
    padding: 6px 12px;
    background-color: transparent;
}}

.park-menu-btn:hover {{
    background-color: {high};
}}

entry,
searchentry,
passwordentry {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 10px;
    min-height: 34px;
}}

entry:focus-within,
searchentry:focus-within,
passwordentry:focus-within {{
    border-color: {accent};
}}

progressbar trough {{
    background-color: {highest};
    border-radius: 999px;
    min-height: 6px;
}}

progressbar progress {{
    background-color: {accent};
    border-radius: 999px;
    min-height: 6px;
}}

separator {{
    background-color: {outline};
}}

.dim-label {{
    color: {on_variant};
}}
"#
    )
}
