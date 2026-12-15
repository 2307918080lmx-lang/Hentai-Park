// WinUI 只把本次公开读取中可核实的验证页交给用户。地址、请求身份和会话只在当前错误中保留，
// 不写入诊断、存储或插件返回值。导航和完成后的单次重读分别检查来源和请求身份。
using System.Text.RegularExpressions;

namespace Park.Core.Models;

public sealed class SiteVerification(string source, string operation, Uri original, string method, Uri page,
    string? userAgent, bool declaredGate, CancellationToken session, string scriptIdentity)
{
    public string Source { get; } = source;
    public Uri Page { get; } = page;
    public string? UserAgent { get; } = userAgent;
    public bool DeclaredGate { get; } = declaredGate;
    public CancellationToken Session { get; } = session;
    public string ScriptIdentity { get; } = scriptIdentity;

    // 身份来自发起读取的运行时，防止从旧错误页面进入已替换的插件。
    public bool CanOpen(string key, string currentScript, bool enabled, bool adultConfirmed) =>
        enabled && adultConfirmed && !Session.IsCancellationRequested && key == Source && currentScript == ScriptIdentity;

    public static bool IsPublicRead(string operation) =>
        operation is "feed" or "search" or "searchLink" or "metadataSearch" or "detail" or "metadataDetail";

    public static bool IsFirewallBlocked(int status, string body)
    {
        if (status != 403 || string.IsNullOrEmpty(body) || !body.Contains("cf-error-details", StringComparison.OrdinalIgnoreCase))
            return false;
        var sample = body[..Math.Min(body.Length, 65536)];
        var plain = Regex.Replace(sample, "<[^>]+>", " ");
        return Regex.IsMatch(plain, """you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b""",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    }

    public static bool IsVerificationTitle(string title, string html)
    {
        if (string.IsNullOrWhiteSpace(title) || IsFirewallBlocked(403, html)) return false;
        var trimmed = title.Trim();
        if (Regex.IsMatch(trimmed, """^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)""",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant))
            return true;
        return html.Contains("cloudflare", StringComparison.OrdinalIgnoreCase) &&
            Regex.IsMatch(trimmed, """^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$""",
                RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    }

    public static bool IsEmbeddedTurnstileHtml(string body)
    {
        if (string.IsNullOrEmpty(body)) return false;
        var sample = body[..Math.Min(body.Length, 65536)];
        if (!Regex.IsMatch(sample, """challenges\.cloudflare\.com/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']""",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant))
            return false;
        if (Regex.IsMatch(sample, """<(?:article|video|audio)\b""", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant))
            return false;
        if (Regex.Matches(sample, """<a\b[^>]*\bhref\s*=""", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant).Count >= 25)
            return false;
        var withoutScripts = Regex.Replace(sample, """<(?:script|style)\b[^>]*>[\s\S]*?</(?:script|style)>""", " ",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
        var plain = Regex.Replace(withoutScripts, "<[^>]+>", " ");
        var compactLength = 0;
        var prevSpace = true;
        foreach (var ch in plain)
        {
            if (char.IsWhiteSpace(ch))
            {
                if (!prevSpace) { compactLength++; prevSpace = true; }
            }
            else
            {
                compactLength++;
                prevSpace = false;
            }
            if (compactLength >= 1500) return false;
        }
        return true;
    }

    // 只识别明确的挑战头、挑战文档或极简内嵌 Turnstile 拦截页。普通页面侧边组件、认证/付费页和明确封禁页不触发。
    public static bool IsChallenge(int status, string? type, string? mitigation, string body)
    {
        if (status is not (200 or 403 or 429 or 503)) return false;
        var sample = body[..Math.Min(body.Length, 65536)];
        if (IsFirewallBlocked(status, sample) || sample.Contains("cf-error-details", StringComparison.OrdinalIgnoreCase))
            return false;
        if (string.Equals(mitigation?.Trim(), "challenge", StringComparison.OrdinalIgnoreCase)) return true;
        if (type?.Contains("text/html", StringComparison.OrdinalIgnoreCase) != true) return false;
        if (Regex.IsMatch(sample, """(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']""",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant | RegexOptions.NonBacktracking))
            return true;
        if (status is 403 or 429 or 503)
        {
            var titleMatch = Regex.Match(sample, """<title[^>]*>([^<]*)</title>""", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
            if (titleMatch.Success && IsVerificationTitle(titleMatch.Groups[1].Value, sample)) return true;
        }
        return IsEmbeddedTurnstileHtml(sample);
    }

    public bool Allows(string address, bool subresource) =>
        Uri.TryCreate(address, UriKind.Absolute, out var target) &&
        target.Scheme == Uri.UriSchemeHttps && target.IsDefaultPort && target.UserInfo.Length == 0 &&
        target.HostNameType == UriHostNameType.Dns &&
        (target.IdnHost == Page.IdnHost || subresource && target.IdnHost == "challenges.cloudflare.com");

    public bool CanReplay(string key, string action, string? verb, Uri? address, int requests, bool bodyless) =>
        !Session.IsCancellationRequested && key == Source && action == operation && IsPublicRead(action) &&
        requests == 1 && bodyless && verb is "GET" or "HEAD" && verb == method && address == original;
}
