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

    // 只识别明确的挑战头或挑战文档。普通限流、嵌入式组件和封禁页不能靠用户验证恢复。
    public static bool IsChallenge(int status, string? type, string? mitigation, string body)
    {
        if (status is not (200 or 403 or 429 or 503)) return false;
        var sample = body[..Math.Min(body.Length, 65536)];
        if (sample.Contains("cf-error-details", StringComparison.OrdinalIgnoreCase)) return false;
        if (string.Equals(mitigation, "challenge", StringComparison.OrdinalIgnoreCase)) return true;
        return type?.StartsWith("text/html", StringComparison.OrdinalIgnoreCase) == true &&
            Regex.IsMatch(sample, """(?:window\.)?_cf_chl_opt\s*=|<form\b[^>]*\bid\s*=\s*["']challenge-form["']""",
                RegexOptions.IgnoreCase | RegexOptions.CultureInvariant | RegexOptions.NonBacktracking);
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
