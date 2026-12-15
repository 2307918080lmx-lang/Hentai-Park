using Park.Core.Configuration;
using Park.Native.Bindings;

namespace Park.App.Services;

/// Owns the native, network-only model transport used by the desktop Tavern.
/// It does not load site plugins and never persists a model key itself.
public sealed class TavernModelService : IDisposable
{
    private readonly SourceService? _service;

    public TavernModelService()
    {
        try
        {
            var polyfillsPath = Path.Combine(AppPaths.AssetsRoot, "runtime", "polyfills.js");
            var polyfills = File.Exists(polyfillsPath) ? File.ReadAllText(polyfillsPath) : string.Empty;
            _service = new SourceService(
                AppPaths.DataRoot,
                AppPaths.CacheDir,
                polyfills,
                AppSettings.Instance.Proxy,
                Park.Native.WindowsTrust.Roots());
        }
        catch
        {
            _service = null;
        }
    }

    public bool IsAvailable => _service is not null;

    public Task<string[]> ModelsAsync(string endpoint, string key, CancellationToken ct = default) =>
        Task.Run(() =>
        {
            var service = _service ?? throw new InvalidOperationException("model_service_unavailable");
            using var request = new Request();
            using var registration = ct.Register(request.Cancel);
            ct.ThrowIfCancellationRequested();
            return service.TavernModels(endpoint, key, request);
        }, ct);

    public Task GenerateAsync(string endpoint, string model, string key, string messages,
        double temperature, uint maxTokens, Action<string> delta, CancellationToken ct = default) =>
        Task.Run(() =>
        {
            var service = _service ?? throw new InvalidOperationException("model_service_unavailable");
            using var request = new Request();
            using var registration = ct.Register(request.Cancel);
            ct.ThrowIfCancellationRequested();
            service.GenerateTavern(endpoint, model, key, messages, temperature, maxTokens, request,
                new Callback(delta));
        }, ct);

    private sealed class Callback(Action<string> delta) : TavernOutput
    {
        public void Delta(string text) => delta(text);
    }

    public void Dispose() => _service?.Dispose();
}
