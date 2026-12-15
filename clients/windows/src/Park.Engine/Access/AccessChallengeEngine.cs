using System.Diagnostics;
using System.Drawing;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Park.Core.Configuration;
using Park.Core.Models;

namespace Park.Engine.Access;

public sealed record AgeGateRule(
    string Selector,
    string ReadySelector,
    IReadOnlyList<string> RequiredCookies,
    string? ClickSelector,
    string? CheckSelector,
    string? DateSelector,
    string? RawRuleJson = null,
    bool HasAuto = false,
    bool IsMultiStage = false);

/// <summary>
/// Browser interaction & challenge-detection engine aligned across Android, Apple, Windows, and Web:
/// - Shares the exact single-source-of-truth declarative confirmation script (native/park-ffi/src/confirmation.js)
///   with multi-stage state machine (click, checkbox, single/split birthDate, questionnaire), 4-submission cap,
///   same-document re-entry lock, 500ms READY stability, and requiredCookies verification.
/// - Shares identical Cloudflare firewall (1006/1009/1020), full-page challenge (with 10-language titles),
///   and zero-false-positive embedded Turnstile detection rules.
/// - Preserves bounded offscreen CoreWebView2CompositionController.SendMouseInput handling on Windows.
/// </summary>
public static class AccessChallengeEngine
{
    public const string FixedAdultBirthDate = "1999-12-31";
    private const string EmbeddedConfirmationResource = "Park.Engine.Resources.confirmation.js";

    private static readonly Lazy<string> ConfirmationScriptLazy = new(() =>
    {
        var assembly = typeof(AccessChallengeEngine).Assembly;
        using var stream = assembly.GetManifestResourceStream(EmbeddedConfirmationResource)
            ?? throw new InvalidOperationException($"Missing embedded resource {EmbeddedConfirmationResource}");
        using var reader = new StreamReader(stream);
        return reader.ReadToEnd();
    });

    /// <summary>Shared declarative confirmation script embedded from native/park-ffi/src/confirmation.js.</summary>
    public static string DocumentConfirmationScript => ConfirmationScriptLazy.Value;

    /// <summary>
    /// Live-DOM readiness check for VerificationView, aligned with Android/Apple/Web:
    /// checks readyState, non-empty body, CF firewall/challenge (10 languages), zero-FP embedded Turnstile,
    /// and hidden-gate visibility semantics.
    /// </summary>
    public const string PageReadyCheckScript = """
        rule => {
          if (document.readyState !== 'complete') return false;
          const html = document.documentElement?.outerHTML || '';
          const bodyText = (document.body && (document.body.innerText || document.body.textContent) || '').replace(/\s+/g, ' ').trim();
          if (!bodyText) return false;
          const plain = html.replace(/<[^>]+>/g, ' ');
          const cfBlocked = /cf-error-details/i.test(html) &&
            /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(plain);
          if (cfBlocked) return false;
          const title = (document.title || '').trim();
          const verifyTitle = /^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)/i.test(title) ||
            (/cloudflare/i.test(html) && /^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$/i.test(title));
          if (verifyTitle || /(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html) ||
              document.querySelector('#challenge-form, #cf-challenge-running, #cf-error-details')) return false;
          const view = document.defaultView;
          const hiddenEl = el => {
            if (!el || el.closest('[hidden]') || el.style?.display === 'none') return true;
            if (view && typeof view.getComputedStyle === 'function') {
              const style = view.getComputedStyle(el);
              if (style && (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0)) return true;
            }
            if (view && typeof el.getClientRects === 'function') {
              const rects = el.getClientRects();
              if (rects && rects.length === 0) return true;
            }
            return false;
          };
          const readySelector = rule && rule.ready ? rule.ready : '';
          const hasReady = !!(readySelector && document.querySelector(readySelector));
          if (!hasReady) {
            const tsSel = 'iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
            const hasTs = /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(html) ||
              !!document.querySelector(tsSel);
            if (hasTs) {
              const widgets = [...document.querySelectorAll(tsSel)];
              const anyVisible = widgets.length === 0 || widgets.some(el => (el.tagName === 'INPUT' && el.type === 'hidden') || !hiddenEl(el));
              if (anyVisible && bodyText.length < 1500 &&
                  document.querySelectorAll('article, video, audio').length === 0 &&
                  document.querySelectorAll('a[href]').length < 25) return false;
            }
          }
          if (!rule) return true;
          if (readySelector && !hasReady) return false;
          if (rule.gate) {
            const gates = [...document.querySelectorAll(rule.gate)];
            if (gates.length > 0) {
              if (!readySelector) return false;
              if (gates.some(el => !hiddenEl(el))) return false;
            }
          }
          return true;
        }
        """;

    public static bool IsFirewallBlocked(int status, string body) =>
        SiteVerification.IsFirewallBlocked(status, body);

    public static bool IsVerificationTitle(string title, string html) =>
        SiteVerification.IsVerificationTitle(title, html);

    public static bool IsEmbeddedTurnstileHtml(string body) =>
        SiteVerification.IsEmbeddedTurnstileHtml(body);

    public static bool IsCloudflareChallenge(int status, IReadOnlyDictionary<string, string> headers, string body)
    {
        headers.TryGetValue("content-type", out var contentType);
        headers.TryGetValue("cf-mitigated", out var mitigated);
        return SiteVerification.IsChallenge(status, contentType ?? "text/html", mitigated, body);
    }

    public static AgeGateRule? ParseConfirmation(JsonObject? networkNode)
    {
        if (networkNode?["confirmation"] is not JsonObject conf) return null;
        var selector = conf["selector"]?.GetValue<string>()?.Trim() ?? string.Empty;
        var ready = conf["readySelector"]?.GetValue<string>()?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(selector) || selector.Length > 1024 || selector.Contains('\r') || selector.Contains('\n'))
            return null;
        if (ready.Length > 1024 || ready.Contains('\r') || ready.Contains('\n'))
            return null;

        var reqCookies = new List<string>();
        if (conf["requiredCookies"] is JsonArray rc)
        {
            foreach (var c in rc)
                if (c is JsonValue v && v.TryGetValue<string>(out var s) && !string.IsNullOrWhiteSpace(s))
                    reqCookies.Add(s.Trim());
        }

        var auto = conf["auto"] as JsonObject;
        var click = auto?["clickSelector"]?.GetValue<string>();
        var check = auto?["checkSelector"]?.GetValue<string>();
        var birth = auto?["birthDate"] as JsonObject;
        var dateSel = birth?["dateSelector"]?.GetValue<string>();
        var isMultiStage = auto?["questionnaire"] is JsonObject;
        return new AgeGateRule(
            selector, ready, reqCookies, click, check, dateSel,
            RawRuleJson: conf.ToJsonString(),
            HasAuto: auto is not null,
            IsMultiStage: isMultiStage);
    }

    public static async Task<bool> HasRequiredCookiesAsync(
        CoreWebView2 webView,
        string url,
        IReadOnlyList<string> requiredCookies,
        CancellationToken ct)
    {
        if (requiredCookies.Count == 0) return true;
        var cookies = await webView.CookieManager.GetCookiesAsync(url).WaitAsync(ct);
        var present = new HashSet<string>(StringComparer.Ordinal);
        foreach (var cookie in cookies)
        {
            if (!string.IsNullOrEmpty(cookie.Name) && !string.IsNullOrEmpty(cookie.Value))
                present.Add(cookie.Name);
        }
        return requiredCookies.All(present.Contains);
    }

    /// <summary>
    /// Runs the shared native/park-ffi/src/confirmation.js state machine inside WebView2.
    /// Supports single/multi-stage age gates, split birthDate, questionnaire, requiredCookies,
    /// same-document re-entry locking, 4-submission cap, and 500ms READY stability.
    /// </summary>
    public static async Task<bool> TryHandleAgeGateAsync(
        CoreWebView2 webView,
        AgeGateRule rule,
        CancellationToken ct,
        TimeSpan? timeout = null)
    {
        if (!AppSettings.Instance.AdultConfirmed || !rule.HasAuto) return false;

        var ruleJson = !string.IsNullOrWhiteSpace(rule.RawRuleJson)
            ? rule.RawRuleJson
            : JsonSerializer.Serialize(new
            {
                selector = rule.Selector,
                readySelector = rule.ReadySelector,
                requiredCookies = rule.RequiredCookies,
                auto = new
                {
                    clickSelector = rule.ClickSelector,
                    checkSelector = rule.CheckSelector,
                    birthDate = rule.DateSelector is { Length: > 0 } ? new { dateSelector = rule.DateSelector } : null,
                },
            });

        var targetUrl = webView.Source;
        if (!Uri.TryCreate(targetUrl, UriKind.Absolute, out var targetUri) || targetUri.Scheme != Uri.UriSchemeHttps)
            return false;

        var budget = timeout ?? (rule.IsMultiStage ? TimeSpan.FromSeconds(24) : TimeSpan.FromSeconds(18));
        var sw = Stopwatch.StartNew();
        long generation = 0;
        var navigating = false;
        long? submittedGeneration = null;
        var submissions = 0;
        const int maxSubmissions = 4;
        string? stableMarker = null;
        long stableSinceMs = 0;

        void OnStarting(object? _, CoreWebView2NavigationStartingEventArgs __)
        {
            Interlocked.Increment(ref generation);
            Volatile.Write(ref navigating, true);
        }
        void OnCompleted(object? _, CoreWebView2NavigationCompletedEventArgs e)
        {
            Volatile.Write(ref navigating, false);
        }

        webView.NavigationStarting += OnStarting;
        webView.NavigationCompleted += OnCompleted;
        try
        {
            var scriptBody = DocumentConfirmationScript;
            var quotedRule = JsonSerializer.Serialize(ruleJson);
            var quotedTarget = JsonSerializer.Serialize(targetUrl);

            while (!ct.IsCancellationRequested && sw.Elapsed < budget)
            {
                if (Volatile.Read(ref navigating))
                {
                    stableMarker = null;
                    await Task.Delay(250, ct);
                    continue;
                }

                var currentGen = Interlocked.Read(ref generation);
                var currentUrl = webView.Source;
                if (!Uri.TryCreate(currentUrl, UriKind.Absolute, out var curUri) || curUri.Scheme != Uri.UriSchemeHttps)
                {
                    stableMarker = null;
                    await Task.Delay(250, ct);
                    continue;
                }

                var alreadySubmitted = submittedGeneration == currentGen || submissions >= maxSubmissions;
                var evalScript = $"{scriptBody}(JSON.parse({quotedRule}), {quotedTarget}, {(alreadySubmitted ? "true" : "false")})";
                var raw = await webView.ExecuteScriptAsync(evalScript).WaitAsync(ct);
                var state = raw is null or "null" ? null : JsonSerializer.Deserialize<string>(raw);
                var changed = currentGen != Interlocked.Read(ref generation) || !string.Equals(webView.Source, currentUrl, StringComparison.Ordinal);

                if (state == "SUBMITTED")
                {
                    submittedGeneration = currentGen;
                    submissions++;
                }
                else if (state is null || changed)
                {
                    submittedGeneration = currentGen;
                }

                if (!changed && state is not null && state.StartsWith("READY:", StringComparison.Ordinal) &&
                    await HasRequiredCookiesAsync(webView, currentUrl, rule.RequiredCookies, ct))
                {
                    var marker = $"{currentGen}:{currentUrl}:{state}";
                    if (stableMarker != marker)
                    {
                        stableMarker = marker;
                        stableSinceMs = sw.ElapsedMilliseconds;
                    }
                    if (sw.ElapsedMilliseconds - stableSinceMs >= 500)
                        return true;
                }
                else
                {
                    stableMarker = null;
                }

                await Task.Delay(state == "SUBMITTED" ? 350 : 250, ct);
            }
            return false;
        }
        finally
        {
            webView.NavigationStarting -= OnStarting;
            webView.NavigationCompleted -= OnCompleted;
        }
    }

    public static async Task<bool> TrySolveTurnstileOffscreenAsync(
        CoreWebView2CompositionController compositionController,
        string expectedUrl,
        int viewportWidth,
        int viewportHeight,
        CancellationToken ct)
    {
        var webView = compositionController.CoreWebView2;

        // Maximum 3 attempts on the same document, spaced at least 8 seconds apart per DEVELOPMENT.md
        for (var attempt = 0; attempt < 3; attempt++)
        {
            if (attempt > 0)
            {
                await Task.Delay(TimeSpan.FromSeconds(8.2), ct);
            }

            if (!string.Equals(webView.Source, expectedUrl, StringComparison.Ordinal))
                return true; // Navigated past challenge page

            var oneTimeToken = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(20));
            var snapshotScript = $$"""
                (() => {
                  const token = {{JsonSerializer.Serialize(oneTimeToken)}};
                  const frames = [...document.querySelectorAll('iframe[src^="https://challenges.cloudflare.com/"]')];
                  if (frames.length !== 1) return null;
                  const rect = frames[0].getBoundingClientRect();
                  if (rect.width < 40 || rect.height < 24) return null;
                  const x = rect.left + Math.min(34, rect.width * 0.18);
                  const y = rect.top + rect.height * 0.5;
                  const hit = document.elementFromPoint(x, y);
                  if (hit !== frames[0]) return null;
                  return {
                    token,
                    url: location.href,
                    frame: frames[0].src,
                    width: window.innerWidth,
                    height: window.innerHeight,
                    x,
                    y
                  };
                })()
                """;

            var raw = await webView.ExecuteScriptAsync(snapshotScript).WaitAsync(ct);
            if (string.IsNullOrEmpty(raw) || raw == "null") continue;

            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            if (root.GetProperty("token").GetString() != oneTimeToken ||
                root.GetProperty("url").GetString() != expectedUrl)
                continue;

            var frameSrc = root.GetProperty("frame").GetString() ?? string.Empty;
            if (!Uri.TryCreate(frameSrc, UriKind.Absolute, out var frameUri) ||
                frameUri.Scheme != Uri.UriSchemeHttps ||
                frameUri.Host != "challenges.cloudflare.com")
                continue;

            var cssW = root.GetProperty("width").GetDouble();
            var cssH = root.GetProperty("height").GetDouble();
            var cssX = root.GetProperty("x").GetDouble();
            var cssY = root.GetProperty("y").GetDouble();
            if (cssW <= 0 || cssH <= 0 || cssX <= 0 || cssX >= cssW || cssY <= 0 || cssY >= cssH)
                continue;

            var scale = viewportWidth / cssW;
            var pt = new Point((int)Math.Round(cssX * scale), (int)Math.Round(cssY * scale));

            // Dispatch trusted pointer input strictly inside the offscreen CompositionController
            compositionController.SendMouseInput(
                CoreWebView2MouseEventKind.Move,
                CoreWebView2MouseEventVirtualKeys.None,
                0,
                pt);
            compositionController.SendMouseInput(
                CoreWebView2MouseEventKind.LeftButtonDown,
                CoreWebView2MouseEventVirtualKeys.LeftButton,
                0,
                pt);
            await Task.Delay(45, ct);
            compositionController.SendMouseInput(
                CoreWebView2MouseEventKind.LeftButtonUp,
                CoreWebView2MouseEventVirtualKeys.None,
                0,
                pt);

            // Wait to verify whether challenge document disappeared (never treat click dispatch alone as success)
            for (var check = 0; check < 14; check++)
            {
                await Task.Delay(500, ct);
                var stillChallenge = await webView.ExecuteScriptAsync(
                    "Boolean(document.querySelector('iframe[src^=\"https://challenges.cloudflare.com/\"]') || window._cf_chl_opt)").WaitAsync(ct);
                if (stillChallenge == "false")
                    return true;
            }
        }

        return false;
    }
}
