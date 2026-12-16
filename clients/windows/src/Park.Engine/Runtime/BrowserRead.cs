// 仅为清单声明的公开页面和图片执行同源 GET。宿主拦截空白文档，
// 在独立的无痕环境中用 fetch 收取限长响应，远端内容不作为脚本或文档执行。
// 先检查站点授权，再由 UI 线程创建并释放 WebView2，结果回到原有验证和图片处理流程。
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
// 使用插件的域名与网络声明，仅向调用方返回受控的站点错误。
using Park.Core.Models;
// 沿用图片体积上限与图片域声明校验。
using Park.Engine.Images;
// 复用 DNS 校验、分区 Cookie 和公开读取的响应结构。
using Park.Engine.Network;

namespace Park.Engine.Runtime;

internal static class BrowserRead
{
    // 一屏封面同时加载时限制无痕控制器数量，避免为每张图片同时创建一个浏览器进程。
    private static readonly SemaphoreSlim Slots = new(3, 3);

    // 仅为同时声明浏览器取图和浏览器目录的站点提供无自定义头的同源公开页面读取。
    // 跨域 API、账号凭据、指定连接、写操作、专用请求头仍由原网络层处理。
    internal static bool IsPublicPage(SourceManifest source, Uri target, JsonElement request) =>
        source.NetworkMode == "browser" && source.RawManifest["imageNetwork"]?["mode"]?.ToString() == "browser" &&
        target.Scheme == "https" && target.IsDefaultPort && target.HostNameType == UriHostNameType.Dns &&
        target.UserInfo.Length == 0 && target.Fragment.Length == 0 &&
        PublicAddressValidator.HostInDomains(target.IdnHost, source.Domains) &&
        source.RawManifest["network"]?["origin"]?.ToString() == target.GetLeftPart(UriPartial.Authority) &&
        request.TryGetProperty("origin", out var origin) && origin.GetString() == target.GetLeftPart(UriPartial.Authority) &&
        request.TryGetProperty("mode", out var mode) && mode.GetString() == "browser" &&
        (!request.TryGetProperty("headers", out var headers) || !headers.EnumerateObject().Any()) &&
        (!request.TryGetProperty("followRedirects", out var redirects) || redirects.ValueKind == JsonValueKind.True) &&
        (!request.TryGetProperty("responseType", out var type) || type.GetString() == "text");

    // 外部图片域永远不使用源站 Cookie。只在请求与声明完全同源时复制当前站点可用的条目。
    public static async Task<ParkHttpResponse> GetAsync(CoreWebView2Environment env, nint parent,
        SourceCookieStore cookies, SourceManifest source, Uri target, int timeoutMs,
        IReadOnlyDictionary<string, string>? imageHeaders, CancellationToken ct)
    {
        using var session = CancellationTokenSource.CreateLinkedTokenSource(ct, cookies.Session(source.Key));
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(session.Token);
        if (imageHeaders == null) timeout.CancelAfter(timeoutMs);
        var token = timeout.Token;
        CoreWebView2Controller? controller = null;
        bool entered = false;
        try
        {
            var image = imageHeaders != null;
            if (parent == 0 || target.Scheme != "https" || !target.IsDefaultPort || target.UserInfo.Length != 0 ||
                target.HostNameType != UriHostNameType.Dns || (image && !ImagePipeline.AllowsBrowserImage(source, target)))
                throw new SourceError("CONFIG", "无效的请求地址");
            var site = PublicAddressValidator.HostInDomains(target.IdnHost, source.Domains);
            if (!site && !image) throw new SourceError("BLOCKED", "访问受限");
            await Slots.WaitAsync(token);
            entered = true;
            // 整屏封面可能分多批进入。排队时响应调用方和会话取消，单图超时从实际读取开始。
            if (image) timeout.CancelAfter(timeoutMs);
            await PublicAddressValidator.ResolveValidatedAddressesAsync(target.IdnHost, allowFakeIp: true, token);
            var options = env.CreateCoreWebView2ControllerOptions();
            options.ProfileName = "read_" + Guid.NewGuid().ToString("N");
            options.IsInPrivateModeEnabled = true;
            controller = await env.CreateCoreWebView2ControllerAsync(parent, options);
            controller.IsVisible = false;
            controller.Bounds = System.Drawing.Rectangle.Empty;
            token.ThrowIfCancellationRequested();
            var web = controller.CoreWebView2;
            if (!web.Profile.IsInPrivateModeEnabled || web.Profile.ProfileName != options.ProfileName)
                throw new SourceError("CONFIG", "站点运行环境初始化失败");

            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.IsGeneralAutofillEnabled = false;
            web.Settings.IsPasswordAutosaveEnabled = false;
            web.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            web.NewWindowRequested += (_, e) => e.Handled = true;
            web.DownloadStarting += (_, e) => e.Cancel = true;
            web.BasicAuthenticationRequested += (_, e) => e.Cancel = true;
            web.ServerCertificateErrorDetected += (_, e) => e.Action = CoreWebView2ServerCertificateErrorAction.Cancel;
            if (site)
            {
                foreach (var item in cookies.VerificationCookies(source.Key, target, source.Domains))
                {
                    var cookie = web.CookieManager.CreateCookie(item.Name, item.Value, item.HostOnly ? item.Domain : "." + item.Domain, item.Path);
                    cookie.IsHttpOnly = item.HttpOnly;
                    cookie.IsSecure = item.Secure;
                    if (item.ExpiresAtMs is long expiry) cookie.Expires = DateTimeOffset.FromUnixTimeMilliseconds(expiry).UtcDateTime;
                    web.CookieManager.AddOrUpdateCookie(cookie);
                }
            }
            // 文档只在本地生成。只放行一个指定地址，不允许重定向、新文档或其它子资源。
            var document = target.GetLeftPart(UriPartial.Authority) + "/.park-read";
            bool sent = false;
            web.NavigationStarting += (_, e) => e.Cancel = e.Uri != document;
            web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
            web.WebResourceRequested += (_, e) =>
            {
                if (e.ResourceContext == CoreWebView2WebResourceContext.Document && e.Request.Uri == document)
                {
                    e.Response = env.CreateWebResourceResponse(new MemoryStream("<!doctype html><title></title>"u8.ToArray()),
                        200, "OK", "Content-Type: text/html\r\nContent-Security-Policy: default-src 'none'; connect-src 'self'");
                    return;
                }
                if (!sent && !token.IsCancellationRequested && e.Request.Method == "GET" && e.Request.Uri == target.AbsoluteUri)
                {
                    sent = true;
                    if (imageHeaders != null)
                        foreach (var (name, value) in imageHeaders)
                            if (name is "referer" or "origin" or "accept" or "accept-language" or "user-agent")
                                e.Request.Headers.SetHeader(name, value);
                    return;
                }
                e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
            };
            var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            var result = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            web.NavigationCompleted += (_, e) => ready.TrySetResult(e.IsSuccess && web.Source == document);
            web.WebMessageReceived += (_, e) =>
            {
                if (e.Source == document) result.TrySetResult(e.WebMessageAsJson);
            };
            web.Navigate(document);
            if (!await ready.Task.WaitAsync(token)) throw new SourceError("NETWORK", "网络请求失败");
            var args = JsonSerializer.Serialize(new
            {
                url = target.AbsoluteUri, site, image, limit = image ? ImagePipeline.MaxImageBytes : 24 * 1024 * 1024
            });
            await web.ExecuteScriptAsync($"({ReadScript})({args})").WaitAsync(token);
            using var json = JsonDocument.Parse(await result.Task.WaitAsync(token));
            var data = json.RootElement;
            if (data.TryGetProperty("oversized", out _)) throw new SourceError("BLOCKED", "响应体积超过安全上限");
            if (!sent || !data.TryGetProperty("status", out var status)) throw new SourceError("NETWORK", "网络请求失败");
            var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
            {
                ["content-type"] = data.GetProperty("type").GetString() ?? "",
                ["cf-mitigated"] = data.GetProperty("challenge").GetString() ?? ""
            };
            return new ParkHttpResponse(status.GetInt32(), headers, data.GetProperty("body").GetString() ?? "", target.AbsoluteUri)
            {
                UserAgent = web.Settings.UserAgent
            };
        }
        catch (OperationCanceledException) when (!session.IsCancellationRequested)
        {
            throw new SourceError("TIMEOUT", "网络请求超时");
        }
        finally
        {
            try { controller?.Close(); }
            finally { if (entered) Slots.Release(); }
        }
    }

    // 按解压后的流式字节数限制响应，不依赖可能缺失或不准确的 Content-Length。
    private const string ReadScript = """
        async ({url,site,image,limit}) => {
          const reply = value => window.chrome.webview.postMessage(value);
          try {
            const r = await fetch(url, {credentials: site ? 'same-origin' : 'omit', redirect:'error', cache:'no-store'});
            const reader = r.body?.getReader(), chunks = [];
            let size = 0;
            while (reader) {
              const {value,done} = await reader.read();
              if (done) break;
              size += value.length;
              if (size > limit) { reader.cancel(); reply({oversized:true}); return; }
              chunks.push(value);
            }
            const blob = new Blob(chunks);
            const send = body => reply({status:r.status, type:r.headers.get('content-type'), challenge:r.headers.get('cf-mitigated'), body});
            if (!image) { send(await blob.text()); return; }
            if (!r.ok) { send(''); return; }
            const file = new FileReader();
            file.onload = () => send(file.result.split(',')[1]);
            file.onerror = () => reply({});
            file.readAsDataURL(blob);
          } catch { reply({}); }
        }
        """;
}
