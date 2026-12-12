using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Park.Core.Configuration;
using Park.Core.Diagnostics;
using Park.Core.Models;
// 仅解析声明式访问确认规则，交互由用户在独立窗口层完成。
using Park.Engine.Access;
using Park.Engine.Network;
using Park.Engine.Security;

namespace Park.Engine.Runtime;

public delegate Task<bool> ReviewSitePage(Uri page, bool canReadAgain, CancellationToken cancellation);

public sealed record ScriptProbeResult(string Key, SourceManifest Manifest);

/// <summary>
/// Hosts each source plugin in its own isolated headless WebView2 instance with:
/// - Strict CSP (default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval')
/// - Unique virtual origin https://&lt;source&gt;.source.park.invalid/
/// - Zero direct browser network loads (all WebResourceRequested aborted except initial sandbox document)
/// - Attributed Park.__native postMessage bridge
/// - Pool cap of 6 active runtimes and 5-minute idle LRU eviction per SOURCE_API.md
/// - Multi-profile isolation helper for WebGames (park_game_&lt;sha256&gt;) and WebVideo (InPrivate)
/// </summary>
public sealed class WebViewJsEngine : IAsyncDisposable
{
    private const int MaxPoolSize = 6;
    private static readonly TimeSpan IdleTimeout = TimeSpan.FromMinutes(5);

    private readonly ParkHttpService _http;
    private readonly SourceCookieStore _cookies;
    private readonly Func<string, JsonObject, bool, Task>? _onPersist;
    private readonly SemaphoreSlim _envLock = new(1, 1);
    private CoreWebView2Environment? _environment;
    private string? _runtimeJs;
    private string? _runtimeSha256;
    private bool _suspended;
    private bool _disposed;
    private readonly int _ownerThread = Environment.CurrentManagedThreadId;
    private readonly TaskFactory? _ui = SynchronizationContext.Current is null ? null
        : new TaskFactory(CancellationToken.None, TaskCreationOptions.DenyChildAttach, TaskContinuationOptions.None,
            TaskScheduler.FromCurrentSynchronizationContext());
    // 图片控制器独立于插件池。UI 线程登记正在创建、排队及读取的任务，退出时等控制器释放。
    private readonly Dictionary<CancellationTokenSource, TaskCompletionSource> _browserImages = new();
    private nint _parent;
    private bool NeedsDispatch => _ui is not null && Environment.CurrentManagedThreadId != _ownerThread;

    public void ChangeParent(nint parent)
    {
        _parent = parent;
        _ = CancelBrowserImagesAsync();
        foreach (var runtime in _pool.Values) runtime.ChangeParent(parent);
    }

    private Task CancelBrowserImagesAsync()
    {
        var pending = _browserImages.ToArray();
        foreach (var (lifetime, _) in pending) lifetime.Cancel();
        return Task.WhenAll(pending.Select(pair => pair.Value.Task));
    }

    private readonly ConcurrentDictionary<string, IsolatedSourceRuntime> _pool = new(StringComparer.Ordinal);

    public WebViewJsEngine(
        ParkHttpService http,
        SourceCookieStore cookies,
        Func<string, JsonObject, bool, Task>? onPersist = null)
    {
        _http = http;
        _cookies = cookies;
        _onPersist = onPersist;
    }

    // 图片缓存未命中时可能来自后台线程。离屏浏览器与插件控制器共用同一 UI 线程和环境。
    public async Task<byte[]> ReadBrowserImageAsync(SourceManifest source, Uri address,
        IReadOnlyDictionary<string, string> headers, nint parent, CancellationToken ct)
    {
        if (NeedsDispatch)
            return await _ui!.StartNew(() => ReadBrowserImageAsync(source, address, headers, parent, ct), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var released = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        _browserImages.Add(lifetime, released);
        try
        {
            var env = await EnsureEnvironmentAsync();
            lifetime.Token.ThrowIfCancellationRequested();
            var response = await BrowserRead.GetAsync(env, _parent == 0 ? parent : _parent, _cookies, source,
                address, 20_000, headers, lifetime.Token);
            if (response.Status is < 200 or >= 300)
                throw new SourceError("HTTP", "站点返回 HTTP {status}",
                    new Dictionary<string, string> { ["status"] = response.Status.ToString() }, status: response.Status);
            return Convert.FromBase64String(response.Body);
        }
        finally
        {
            _browserImages.Remove(lifetime);
            released.TrySetResult();
        }
    }

    public async Task<string> GetRuntimeHashAsync(CancellationToken ct = default)
    {
        if (_runtimeSha256 is not null) return _runtimeSha256;
        var code = await GetRuntimeCodeAsync(ct).ConfigureAwait(false);
        _runtimeSha256 = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(code)));
        return _runtimeSha256;
    }

    public async Task<string> GetRuntimeCodeAsync(CancellationToken ct = default)
    {
        if (_runtimeJs is not null) return _runtimeJs;
        var path = Path.Combine(AppPaths.AssetsRoot, "runtime", "park_runtime.js");
        _runtimeJs = await File.ReadAllTextAsync(path, Encoding.UTF8, ct).ConfigureAwait(false);
        return _runtimeJs;
    }

    public async Task<CoreWebView2Environment> EnsureEnvironmentAsync()
    {
        if (_environment is not null) return _environment;
        await _envLock.WaitAsync();
        try
        {
            if (_environment is not null) return _environment;
            AppPaths.EnsureDirectories();
            var opts = new CoreWebView2EnvironmentOptions
            {
                AreBrowserExtensionsEnabled = false,
            };
            var proxy = AppSettings.Instance.Proxy;
            if (!string.IsNullOrWhiteSpace(proxy))
            {
                var normalized = proxy.Contains("://", StringComparison.Ordinal) ? proxy : $"http://{proxy}";
                opts.AdditionalBrowserArguments = $"--proxy-server=\"{normalized}\"";
            }
            _environment = await CoreWebView2Environment.CreateAsync(
                browserExecutableFolder: null,
                userDataFolder: AppPaths.WebViewProfilesDir,
                options: opts);
            return _environment;
        }
        finally
        {
            _envLock.Release();
        }
    }

    /// <summary>
    /// Creates a verified persistent profile name for an online game per DEVELOPMENT.md:
    /// Caller must verify CoreWebView2.Profile.ProfileName == ExpectedGameProfileName before navigating!
    /// </summary>
    public static string BuildGameProfileName(string sourceKey, string storageId)
    {
        var digest = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"{sourceKey}:{storageId}")));
        // WebView2 limits the complete profile name to 64 ASCII characters.
        return $"park_game_{digest[..54]}";
    }

    /// <summary>
    /// Evaluates an untrusted plugin script inside a throwaway sandboxed WebView2 that refuses all bridge calls.
    /// Must be invoked on the UI DispatcherQueue thread.
    /// </summary>
    public async Task<ScriptProbeResult> ProbeScriptAsync(string scriptCode, nint hostWindowHandle, CancellationToken ct = default)
    {
        if (NeedsDispatch) return await _ui!.StartNew(() => ProbeScriptAsync(scriptCode, hostWindowHandle, ct), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        var env = await EnsureEnvironmentAsync();
        var runtimeJs = await GetRuntimeCodeAsync(ct);

        await using var sandbox = new IsolatedSourceRuntime(string.Empty, sandboxed: true, env, runtimeJs, _http, _cookies, _onPersist);
        return await sandbox.LoadAndProbeAsync(scriptCode, hostWindowHandle, ct);
    }

    public async Task<JsonNode?> InvokeAsync(
        string sourceKey,
        string scriptCode,
        JsonObject initialState,
        string method,
        object?[] args,
        nint hostWindowHandle,
        CancellationToken ct = default,
        Action<SourceManifest>? loaded = null, ReviewSitePage? review = null, bool requireCurrentScript = false,
        SiteVerification? resume = null, bool manualVerification = false)
    {
        if (NeedsDispatch) return await _ui!.StartNew(() => InvokeAsync(sourceKey, scriptCode, initialState, method, args, hostWindowHandle, ct, loaded, review, requireCurrentScript, resume, manualVerification), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        await EvictIdleOrOverflowAsync();

        var env = await EnsureEnvironmentAsync();
        var runtimeJs = await GetRuntimeCodeAsync(ct);

        if (!_pool.TryGetValue(sourceKey, out var runtime))
        {
            runtime = new IsolatedSourceRuntime(sourceKey, sandboxed: false, env, runtimeJs, _http, _cookies, _onPersist);
            try
            {
                await runtime.LoadAndSetupAsync(scriptCode, initialState, _parent == 0 ? hostWindowHandle : _parent, ct);
                if (_parent != 0) runtime.ChangeParent(_parent);
            }
            catch { await runtime.DisposeAsync(); throw; }
            _pool[sourceKey] = runtime;
        }
        else if (initialState["settings"] is JsonObject settings)
        {
            await runtime.ApplySettingsAsync(settings, ct);
        }

        if (requireCurrentScript && !runtime.MatchesScript(scriptCode))
            throw new SourceError("CONFIG", "站点脚本已更改，请重新打开资源");
        loaded?.Invoke(runtime.Manifest);
        return await runtime.InvokeMethodAsync(method, args, ct, review, resume, manualVerification);
    }

    public async Task SuspendAsync()
    {
        if (NeedsDispatch) { await _ui!.StartNew(SuspendAsync).Unwrap(); return; }
        _suspended = true;
        await CancelBrowserImagesAsync();
        foreach (var rt in _pool.Values)
            await rt.WaitPendingBridgeCallsAsync();
    }

    public void Resume() => _suspended = false;

    public async Task DisposeRuntimeAsync(string sourceKey)
    {
        if (NeedsDispatch) { await _ui!.StartNew(() => DisposeRuntimeAsync(sourceKey)).Unwrap(); return; }
        if (_pool.TryRemove(sourceKey, out var rt))
            await rt.DisposeAsync();
    }

    private async Task EvictIdleOrOverflowAsync()
    {
        var now = DateTimeOffset.UtcNow;
        foreach (var (k, rt) in _pool)
        {
            if (now - rt.LastUsedUtc > IdleTimeout && _pool.TryRemove(k, out var stale))
            {
                await stale.DisposeAsync();
            }
        }

        while (_pool.Count >= MaxPoolSize)
        {
            var oldest = _pool.OrderBy(kv => kv.Value.LastUsedUtc).FirstOrDefault();
            if (oldest.Key is null) break;
            if (_pool.TryRemove(oldest.Key, out var victim))
                await victim.DisposeAsync();
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (NeedsDispatch) { await _ui!.StartNew(() => DisposeAsync().AsTask()).Unwrap(); return; }
        _disposed = true;
        await CancelBrowserImagesAsync();
        foreach (var (key, runtime) in _pool.ToArray())
        {
            await runtime.DisposeAsync();
            _pool.TryRemove(key, out _);
        }
    }
}

internal sealed class IsolatedSourceRuntime : IAsyncDisposable
{
    private const string BootstrapJs = """
        (function () {
          let seq = 0;
          const pending = new Map();
          window.chrome.webview.addEventListener('message', (ev) => {
            const msg = typeof ev.data === 'string' ? JSON.parse(ev.data) : ev.data;
            if (!msg || !msg.id) return;
            const entry = pending.get(msg.id);
            if (!entry) return;
            pending.delete(msg.id);
            if (msg.__error) entry.reject(msg.__error);
            else entry.resolve(msg.__value ?? null);
          });
          function call(name, payload) {
            return new Promise((resolve, reject) => {
              const id = String(++seq);
              pending.set(id, { resolve, reject });
              window.chrome.webview.postMessage(JSON.stringify({ id, name, payload }));
            });
          }
          function post(name, payload) {
            window.chrome.webview.postMessage(JSON.stringify({ id: '', name, payload }));
          }
          window.Park = { __native: {
            request: (o) => call('park_request', o),
            chatRequest: (o) => call('park_chat_request', o),
            crypto: (op, args) => call('park_crypto', { op, args }),
            cookies: (op, args) => call('park_cookies', { op, args }),
            persist: (key, data, flush = false) => call('park_persist', { data, flush }),
            log: (key, level, message) => post('park_log', { level, message }),
          } };
        })();
        """;

    private readonly string _sourceKey;
    private readonly bool _sandboxed;
    private readonly CoreWebView2Environment _env;
    private readonly string _runtimeJs;
    private readonly ParkHttpService _http;
    private readonly SourceCookieStore _cookies;
    private readonly Func<string, JsonObject, bool, Task>? _onPersist;
    private readonly ConcurrentDictionary<Task, byte> _bridgeTasks = new();

    private sealed class Invocation(CancellationToken token, string operation, SiteVerification? resume)
    {
        public CancellationToken Token { get; } = token;
        public string Operation { get; } = operation;
        public bool ManualVerification { get; init; }
        public SiteVerification? Resume { get; } = resume;
        public Uri? FinalPage { get; set; }
        public bool Challenge { get; set; }
        public bool SuccessfulPage { get; set; }
        public string? UserAgent { get; set; }
        public Uri? ReadAddress { get; set; }
        public string? ReadMethod { get; set; }
        public int Requests { get; set; }
        public bool Replaying { get; set; }
    }

    private readonly Dictionary<string, Invocation> _invocations = new(StringComparer.Ordinal);
    private readonly CancellationTokenSource _lifetime = new();

    private CoreWebView2Controller? _controller;
    internal void ChangeParent(nint window)
    {
        if (_controller is not null) _controller.ParentWindow = window;
    }
    private CoreWebView2? _webView;
    private SourceManifest? _manifest;
    internal SourceManifest Manifest => _manifest ?? throw new SourceError("CONFIG", "站点未加载");
    private byte[]? _scriptDigest;
    internal bool MatchesScript(string code) => _scriptDigest is not null &&
        _scriptDigest.AsSpan().SequenceEqual(SHA256.HashData(Encoding.UTF8.GetBytes(code)));
    private bool _disposed;

    public DateTimeOffset LastUsedUtc { get; private set; } = DateTimeOffset.UtcNow;

    public IsolatedSourceRuntime(
        string sourceKey,
        bool sandboxed,
        CoreWebView2Environment env,
        string runtimeJs,
        ParkHttpService http,
        SourceCookieStore cookies,
        Func<string, JsonObject, bool, Task>? onPersist)
    {
        _sourceKey = sourceKey;
        _sandboxed = sandboxed;
        _env = env;
        _runtimeJs = runtimeJs;
        _http = http;
        _cookies = cookies;
        _onPersist = onPersist;
    }

    private async Task EnsureWebViewAsync(nint hostHwnd, CancellationToken ct)
    {
        if (_webView is not null) return;
        var opts = _env.CreateCoreWebView2ControllerOptions();
        // InPrivate 仅控制持久化。同一环境下的不同控制器仍可共享具名 Profile。
        opts.ProfileName = _sandboxed ? "park_probe" :
            Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"runtime\0{_sourceKey}")));
        opts.IsInPrivateModeEnabled = true;

        _controller = await _env.CreateCoreWebView2ControllerAsync(hostHwnd, opts);
        _controller.IsVisible = false;
        _webView = _controller.CoreWebView2;
        if (!_webView.Profile.IsInPrivateModeEnabled ||
            !string.Equals(_webView.Profile.ProfileName, opts.ProfileName, StringComparison.OrdinalIgnoreCase))
            throw new SourceError("CONFIG", "站点运行环境初始化失败");

        // Sync real system WebView2 User-Agent to native HTTP client
        var ua = _webView.Settings.UserAgent;
        if (!string.IsNullOrWhiteSpace(ua))
            _http.DefaultUserAgent = ua;

        _webView.Settings.AreDevToolsEnabled = false;
        _webView.Settings.AreDefaultContextMenusEnabled = false;
        _webView.Settings.IsStatusBarEnabled = false;
        _webView.Settings.IsWebMessageEnabled = true;

        var safeHost = string.IsNullOrEmpty(_sourceKey) ? "probe" : _sourceKey.ToLowerInvariant();
        var originHtml = "<!doctype html><html><head><meta charset=\"utf-8\">" +
                         "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'; connect-src 'none'; img-src 'none'; frame-src 'none'; worker-src 'none'\">" +
                         "</head><body></body></html>";

        // Block all external network loads from JS sandbox WebView
        _webView.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
        var initialServed = false;
        var virtualOrigin = $"https://{safeHost}.source.park.invalid/";

        _webView.WebResourceRequested += (_, e) =>
        {
            if (!initialServed && string.Equals(e.Request.Uri, virtualOrigin, StringComparison.OrdinalIgnoreCase))
            {
                initialServed = true;
                var stream = new MemoryStream(Encoding.UTF8.GetBytes(originHtml));
                e.Response = _env.CreateWebResourceResponse(stream, 200, "OK", "Content-Type: text/html; charset=utf-8");
                return;
            }
            e.Response = _env.CreateWebResourceResponse(Stream.Null, 403, "Blocked", string.Empty);
        };

        _webView.NavigationStarting += (_, e) =>
        {
            if (!string.Equals(e.Uri, virtualOrigin, StringComparison.OrdinalIgnoreCase))
                e.Cancel = true;
        };

        _webView.WebMessageReceived += OnWebMessageReceived;

        var navDone = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        void Handler(object? s, CoreWebView2NavigationCompletedEventArgs args)
        {
            _webView.NavigationCompleted -= Handler;
            if (args.IsSuccess) navDone.TrySetResult();
            else navDone.TrySetException(new SourceError("CONFIG", "站点运行环境初始化失败"));
        }
        _webView.NavigationCompleted += Handler;
        _webView.Navigate(virtualOrigin);
        await navDone.Task.WaitAsync(ct);

        await _webView.ExecuteScriptAsync(BootstrapJs).WaitAsync(ct);
        await _webView.ExecuteScriptAsync(_runtimeJs).WaitAsync(ct);
    }

    public async Task<ScriptProbeResult> LoadAndProbeAsync(string scriptCode, nint hostHwnd, CancellationToken ct)
    {
        await EnsureWebViewAsync(hostHwnd, ct);
        var evalExpr = $$"""
            (() => {
              Park.__pending = null;
              (0, eval)({{JsonSerializer.Serialize(scriptCode)}});
              const def = Park.__pending;
              return def ? { key: def.key, manifest: Park.manifest(def.key) } : null;
            })()
            """;
        var raw = await _webView!.ExecuteScriptAsync(evalExpr).WaitAsync(ct);
        var node = JsonNode.Parse(raw) as JsonObject
                   ?? throw new SourceError("CONFIG", "脚本没有调用 Park.register");

        var key = node["key"]?.GetValue<string>() ?? string.Empty;
        var manifestObj = node["manifest"] as JsonObject ?? throw new SourceError("CONFIG", "站点清单无效");
        var manifest = SourceManifest.FromJson(manifestObj);
        _manifest = manifest;
        return new ScriptProbeResult(key, manifest);
    }

    public async Task<SourceManifest> LoadAndSetupAsync(string scriptCode, JsonObject state, nint hostHwnd, CancellationToken ct)
    {
        var probed = await LoadAndProbeAsync(scriptCode, hostHwnd, ct);
        _scriptDigest = SHA256.HashData(Encoding.UTF8.GetBytes(scriptCode));
        if (!string.IsNullOrEmpty(_sourceKey) && !string.Equals(probed.Key, _sourceKey, StringComparison.Ordinal))
        {
            throw new SourceError("CONFIG", "脚本注册的标识与安装记录不一致");
        }

        var setupScript = $$"""
            Park.setup({{JsonSerializer.Serialize(_sourceKey)}}, {{state.ToJsonString()}}, { waitForInit: true })
            """;
        // Execute async setup via Promise wrapper into WebMessage or polling helper
        var raw = await EvaluateAsyncPromiseAsync(setupScript, ct);
        if (raw is JsonObject updatedManifest)
            _manifest = SourceManifest.FromJson(updatedManifest);

        _appliedSettings = state["settings"]?.ToJsonString() ?? "{}";
        return _manifest!;
    }

    private string _appliedSettings = "{}";

    internal async Task ApplySettingsAsync(JsonObject settings, CancellationToken ct)
    {
        var json = settings.ToJsonString();
        if (_appliedSettings == json) return;
        await EvaluateAsyncPromiseAsync($"Park.updateSettings({JsonSerializer.Serialize(_sourceKey)}, {json})", ct);
        _appliedSettings = json;
    }

    public async Task<JsonNode?> InvokeMethodAsync(string method, object?[] args, CancellationToken ct, ReviewSitePage? review, SiteVerification? resume, bool manualVerification)
    {
        LastUsedUtc = DateTimeOffset.UtcNow;
        var session = _cookies.Session(_sourceKey);
        if (resume != null && resume.Session != session) throw new SourceError("CANCELLED", "已取消");
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(ct, _lifetime.Token, session);
        operation.Token.ThrowIfCancellationRequested();
        var invocation = Guid.NewGuid().ToString("N");
        var scope = new Invocation(operation.Token, method, resume) {
            Replaying = resume != null,
            ManualVerification = manualVerification && SiteVerification.IsPublicRead(method)
        };
        _invocations.Add(invocation, scope);
        try
        {
            var argsJson = JsonSerializer.Serialize(args);
            var expr = $"Park.invoke({JsonSerializer.Serialize(_sourceKey)}, {JsonSerializer.Serialize(method)}, {argsJson}, {JsonSerializer.Serialize(invocation)})";
            async Task<JsonNode?> Evaluate()
            {
                var envelope = await EvaluateAsyncPromiseAsync(expr, operation.Token) as JsonObject
                    ?? throw new SourceError("PARSE", "站点返回了无效结果");
                if (envelope["ok"]?.GetValue<bool>() == true) return envelope["value"];
                using var errDoc = JsonDocument.Parse(envelope["error"]?.ToJsonString() ?? "{}");
                throw SourceError.FromJson(errDoc.RootElement);
            }

            try { return await Evaluate(); }
            // 让调用先结束，聚合搜索的其他站点无需等待用户。仅接受本次真实请求的同源页面。
            catch (SourceError error) when (scope.ManualVerification && resume == null && _scriptDigest != null &&
                scope.Requests == 1 && scope.ReadAddress is {} originalRead && scope.FinalPage is {} finalPage &&
                error.Code is "CONFIRM_REQUIRED" or "CLOUDFLARE" &&
                (scope.Challenge || (scope.SuccessfulPage && Uri.TryCreate(error.Url, UriKind.Absolute, out var gate) &&
                    (gate == finalPage || gate == originalRead) &&
                    AccessChallengeEngine.ParseConfirmation(Manifest.RawManifest["network"] as JsonObject) != null)))
            {
                operation.Token.ThrowIfCancellationRequested();
                throw new SourceError(error.Code, error.RawMessage, error.Params, error.Status, diagnostics: error.Diagnostics)
                {
                    Verification = new SiteVerification(_sourceKey, method, originalRead, scope.ReadMethod!, finalPage,
                        scope.UserAgent, !scope.Challenge, session, Convert.ToHexStringLower(_scriptDigest))
                };
            }
            catch (SourceError error) when (resume == null && review != null && error.Code == "CONFIRM_REQUIRED" &&
                Uri.TryCreate(error.Url, UriKind.Absolute, out var page) && page.Scheme == "https" &&
                page.IsDefaultPort && page.UserInfo.Length == 0 && PublicAddressValidator.HostInDomains(page.IdnHost, Manifest.Domains))
            {
                var canRead = scope.Requests == 1 && scope.ReadAddress is { } original &&
                    original.GetLeftPart(UriPartial.Authority) == page.GetLeftPart(UriPartial.Authority);
                var accepted = await review(page, canRead, operation.Token);
                operation.Token.ThrowIfCancellationRequested();
                if (!accepted || !canRead) throw new SourceError("CANCELLED", "已取消");
                scope.Replaying = true;
                scope.Requests = 0;
                return await Evaluate();
            }
        }
        finally
        {
            _invocations.Remove(invocation);
            operation.Cancel();
        }
    }

    private async Task<JsonNode?> EvaluateAsyncPromiseAsync(string promiseExpression, CancellationToken ct)
    {
        var callId = $"__eval_{Guid.NewGuid():N}";
        var slotScript = $$"""
            (() => {
              window.__parkEvalSlots = window.__parkEvalSlots || {};
              const slot = window.__parkEvalSlots[{{JsonSerializer.Serialize(callId)}}] = { done: false };
              Promise.resolve({{promiseExpression}}).then(
                v => Object.assign(slot, { done: true, ok: true, value: v ?? null }),
                e => Object.assign(slot, { done: true, ok: false, error: String(e && e.message || e) })
              );
            })()
            """;
        try
        {
            await _webView!.ExecuteScriptAsync(slotScript).WaitAsync(ct);

            var pollExpr = $$"""
                (() => {
                  const s = window.__parkEvalSlots && window.__parkEvalSlots[{{JsonSerializer.Serialize(callId)}}];
                  if (!s || !s.done) return null;
                  delete window.__parkEvalSlots[{{JsonSerializer.Serialize(callId)}}];
                  return s;
                })()
                """;

            while (true)
            {
                ct.ThrowIfCancellationRequested();
                var raw = await _webView.ExecuteScriptAsync(pollExpr).WaitAsync(ct);
                if (!string.IsNullOrEmpty(raw) && raw != "null")
                {
                    var res = JsonNode.Parse(raw) as JsonObject;
                    if (res?["ok"]?.GetValue<bool>() == true)
                        return res["value"];
                    throw new SourceError("PARSE", res?["error"]?.GetValue<string>() ?? "站点调用失败");
                }
                await Task.Delay(16, ct);
            }
        }
        finally
        {
            if (ct.IsCancellationRequested && !_disposed && _webView is not null)
                await _webView.ExecuteScriptAsync($"delete window.__parkEvalSlots?.[{JsonSerializer.Serialize(callId)}]");
        }
    }

    private void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs args)
    {
        if (sender is not CoreWebView2 wv) return;
        var json = args.TryGetWebMessageAsString();
        if (string.IsNullOrEmpty(json)) return;

        var task = HandleBridgeMessageAsync(wv, json);
        _bridgeTasks[task] = 0;
        _ = task.ContinueWith(t => _bridgeTasks.TryRemove(t, out _), TaskScheduler.Default);
    }

    private async Task HandleBridgeMessageAsync(CoreWebView2 sender, string rawJson)
    {
        using var doc = JsonDocument.Parse(rawJson);
        var root = doc.RootElement;
        var id = root.TryGetProperty("id", out var idEl) ? idEl.GetString() ?? string.Empty : string.Empty;
        var name = root.GetProperty("name").GetString() ?? string.Empty;
        var payload = root.TryGetProperty("payload", out var pEl) ? pEl : default;

        if (name == "park_log")
        {
            if (payload.ValueKind == JsonValueKind.Object &&
                payload.TryGetProperty("message", out var msgObj) &&
                msgObj.ValueKind == JsonValueKind.Object)
            {
                var dict = new Dictionary<string, object?>(StringComparer.Ordinal)
                {
                    ["event"] = "plugin",
                    ["site"] = string.IsNullOrEmpty(_sourceKey) ? "probe" : _sourceKey,
                };
                foreach (var p in msgObj.EnumerateObject())
                    if (DiagnosticsSanitizer.IsPluginField(p.Name) &&
                        p.Value.ValueKind is JsonValueKind.String or JsonValueKind.Number)
                        dict[p.Name] = p.Value.ToString();
                AppLog.Instance.Record(dict);
            }
            return;
        }

        if (string.IsNullOrEmpty(id)) return;

        try
        {
            if (_disposed) throw new SourceError("CONFIG", "站点运行环境已关闭");
            if (_sandboxed) throw new SourceError("CONFIG", "安装前预览时不允许访问网络与存储");

            object? result = name switch
            {
                "park_crypto" => CryptoBridge.Invoke(
                    payload.GetProperty("op").GetString() ?? string.Empty,
                    payload.TryGetProperty("args", out var ca) ? ca : default),
                "park_cookies" => await HandleCookiesAsync(payload),
                "park_persist" => await HandlePersistAsync(payload),
                "park_request" or "park_chat_request" => await HandleHttpAsync(payload),
                _ => throw new SourceError("UNSUPPORTED", $"Unknown bridge handler {name}"),
            };

            var reply = JsonSerializer.Serialize(new { id, __value = result });
            sender.PostWebMessageAsJson(reply);
        }
        catch (SourceError se)
        {
            var errReply = JsonSerializer.Serialize(new
            {
                id,
                __error = new
                {
                    code = se.Code,
                    message = se.RawMessage,
                    @params = se.Params,
                    status = se.Status,
                    url = se.Url,
                    diagnostics = se.Diagnostics,
                },
            });
            sender.PostWebMessageAsJson(errReply);
        }
        catch (Exception ex)
        {
            var errReply = JsonSerializer.Serialize(new
            {
                id,
                __error = new { code = "NETWORK", message = ex.Message },
            });
            sender.PostWebMessageAsJson(errReply);
        }
    }

    private async Task<object?> HandleHttpAsync(JsonElement payload)
    {
        var domains = _manifest?.Domains ?? [];
        var mode = _manifest?.NetworkMode ?? "auto";
        Invocation? scope = null;
        if (payload.TryGetProperty("invocation", out var id) &&
            (id.ValueKind != JsonValueKind.String || !_invocations.TryGetValue(id.GetString()!, out scope)))
            throw new SourceError("CANCELLED", "请求已取消");
        if (scope == null && _invocations.Values.Any(active => active.Replaying))
            throw new SourceError("BLOCKED", "访问受限");
        var cancellation = scope?.Token ?? _lifetime.Token;
        cancellation.ThrowIfCancellationRequested();
        Uri? originalRead = null, browserTarget = null;
        if (scope != null)
        {
            var method = payload.TryGetProperty("method", out var verb) ? verb.GetString()?.ToUpperInvariant() : "GET";
            var readOnly = method is "GET" or "HEAD" && !new[] { "body", "json", "form", "multipart", "bodyBase64", "connectAddress" }
                .Any(k => payload.TryGetProperty(k, out var value) && value.ValueKind != JsonValueKind.Null);
            Uri.TryCreate(payload.GetProperty("url").GetString(), UriKind.Absolute, out var address);
            scope.Requests++;
            if (scope.Resume is { } verified &&
                !verified.CanReplay(_sourceKey, scope.Operation, method, address, scope.Requests, readOnly))
                throw new SourceError("BLOCKED", "访问受限");
            if (scope.Replaying && scope.Resume == null && (!readOnly || scope.Requests != 1 || address != scope.ReadAddress || method != scope.ReadMethod))
                throw new SourceError("BLOCKED", "访问受限");
            if (readOnly && method == "GET") browserTarget = address;
            if (!scope.Replaying)
            {
                originalRead = readOnly ? address : null;
                scope.ReadMethod = method;
            }
        }
        // 只在公开读取上下文内接收显式的浏览器 GET。验证重放继续受上面的次数和地址校验约束。
        ParkHttpResponse resp;
        if (scope != null && SiteVerification.IsPublicRead(scope.Operation) &&
            browserTarget != null && BrowserRead.IsPublicPage(Manifest, browserTarget, payload) &&
            _http.SiteRequestHeaders?.Invoke(_sourceKey).Count is not > 0)
        {
            var timeout = payload.TryGetProperty("timeout", out var ms) && ms.TryGetInt32(out int value)
                ? Math.Clamp(value, 1000, 120_000) : 20_000;
            resp = await BrowserRead.GetAsync(_env, _controller!.ParentWindow, _cookies, Manifest, browserTarget, timeout, null, cancellation);
        }
        else
            resp = await _http.SendSourceRequestAsync(_sourceKey, domains, mode, payload, cancellation,
                replay: scope?.Replaying == true);
        // 最多恢复一次。再次遇到挑战时直接报告，避免共享运行时对 403 再请求一次。
        if (scope?.Resume != null && SiteVerification.IsChallenge(resp.Status,
            resp.Headers.GetValueOrDefault("content-type"), resp.Headers.GetValueOrDefault("cf-mitigated"), resp.Body))
            throw new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成", status: resp.Status);
        if (scope != null && originalRead != null && Uri.TryCreate(resp.FinalUrl, UriKind.Absolute, out var final) &&
            originalRead.GetLeftPart(UriPartial.Authority) == final.GetLeftPart(UriPartial.Authority))
        {
            scope.ReadAddress = originalRead;
            if (scope.ManualVerification && !resp.CrossedOrigin && scope.Requests == 1 &&
                originalRead.Scheme == "https" && originalRead.IsDefaultPort && originalRead.UserInfo.Length == 0 &&
                final.UserInfo.Length == 0 && final.HostNameType == UriHostNameType.Dns &&
                PublicAddressValidator.HostInDomains(final.IdnHost, domains))
            {
                scope.FinalPage = final;
                scope.SuccessfulPage = resp.Status is >= 200 and < 300;
                scope.UserAgent = resp.UserAgent;
                scope.Challenge = SiteVerification.IsChallenge(resp.Status,
                    resp.Headers.GetValueOrDefault("content-type"), resp.Headers.GetValueOrDefault("cf-mitigated"), resp.Body);
                // 已确认的验证页直接交回界面，避免共享运行时二次请求占用重读次数。
                if (scope.Challenge)
                    throw new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成", status: resp.Status, url: resp.FinalUrl);
            }
        }
        return new
        {
            status = resp.Status,
            headers = resp.Headers,
            body = resp.Body,
            url = resp.FinalUrl,
        };
    }

    private async Task<object?> HandleCookiesAsync(JsonElement payload)
    {
        var op = payload.GetProperty("op").GetString();
        var args = payload.GetProperty("args");
        var uri = new Uri(args.GetProperty("url").GetString()!);

        switch (op)
        {
            case "get":
                return _cookies.GetCookies(_sourceKey, uri);
            case "set":
            {
                var map = new Dictionary<string, string>(StringComparer.Ordinal);
                if (args.TryGetProperty("cookies", out var cObj) && cObj.ValueKind == JsonValueKind.Object)
                {
                    foreach (var kv in cObj.EnumerateObject())
                        map[kv.Name] = kv.Value.ToString();
                }
                await _cookies.SetCookiesAsync(_sourceKey, uri, map);
                return true;
            }
            case "clear":
                await _cookies.ClearAsync(_sourceKey, uri);
                return true;
            default:
                return null;
        }
    }

    private async Task<object?> HandlePersistAsync(JsonElement payload)
    {
        if (_onPersist is null) return null;
        var flush = payload.TryGetProperty("flush", out var f) && f.ValueKind == JsonValueKind.True;
        var dataNode = payload.TryGetProperty("data", out var d)
            ? JsonNode.Parse(d.GetRawText()) as JsonObject ?? []
            : [];
        await _onPersist(_sourceKey, dataNode, flush);
        return null;
    }

    public Task WaitPendingBridgeCallsAsync() => Task.WhenAll(_bridgeTasks.Keys);

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;
        _lifetime.Cancel();
        await WaitPendingBridgeCallsAsync();
        if (_webView is not null)
        {
            _webView.WebMessageReceived -= OnWebMessageReceived;
            _webView = null;
        }
        _controller?.Close();
        _controller = null;
        _lifetime.Dispose();
    }
}
