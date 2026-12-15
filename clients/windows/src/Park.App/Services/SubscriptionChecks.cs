using System.Text.Json.Nodes;
using Park.Core.Configuration;
using Park.Core.Models;
using Park.Engine.Sources;
using Park.Library;
using Park.Native.Bindings;

namespace Park.App.Services;

public sealed class SubscriptionChecks(ParkDatabase database, SourceManager sources)
{
    private readonly object gate = new();
    private readonly Dictionary<string, Task<bool>> pending = [];
    public event Action? Changed;
    public event Action? ExplicitChanged;
    private CancellationTokenSource? lifetime;
    private Task? worker;

    private sealed class Reader(SourceManager sources, string source, CancellationToken token) : SubscriptionReader
    {
        public string Context()
        {
            try { return sources.SubscriptionContext(source); }
            catch { return ""; }
        }

        public string Page(string dimension, string target, string? cursor)
        {
            try { return sources.SubscriptionPageAsync(source, dimension, target, cursor, token).GetAwaiter().GetResult(); }
            catch (OperationCanceledException) { return """{"ok":false,"error":{"code":"CANCELLED"}}"""; }
            catch { return """{"ok":false,"error":{"code":"NETWORK"}}"""; }
        }
    }

    public void Start()
    {
        lock (gate)
        {
            if (lifetime != null) return;
            lifetime = new CancellationTokenSource();
            worker = TickAsync(lifetime.Token);
        }
    }

    public async Task StopAsync()
    {
        CancellationTokenSource? owner;
        Task[] calls;
        lock (gate)
        {
            owner = lifetime;
            lifetime = null;
            calls = worker == null ? [..pending.Values] : [..pending.Values, worker];
            worker = null;
        }
        if (owner == null) return;
        await owner.CancelAsync();
        try { await Task.WhenAll(calls); }
        catch (Exception) when (owner.IsCancellationRequested) { }
        finally { owner.Dispose(); }
    }

    public Task<bool> CheckAsync(string id, string source, bool force, CancellationToken ct, bool notify = false)
    {
        lock (gate)
        {
            ct.ThrowIfCancellationRequested();
            if (lifetime == null) throw new OperationCanceledException();
            if (pending.TryGetValue(id, out var existing)) return existing.WaitAsync(ct);
            var call = CheckCoreAsync(id, source, force, lifetime.Token, notify);
            pending.Add(id, call);
            _ = call.ContinueWith(done => {
                _ = done.Exception;
                lock (gate) pending.Remove(id);
                if (!done.IsCanceled) Changed?.Invoke();
            },
                CancellationToken.None, TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
            return call.WaitAsync(ct);
        }
    }

    private async Task<bool> CheckCoreAsync(string id, string source, bool force, CancellationToken shutdown, bool notify)
    {
        using var token = CancellationTokenSource.CreateLinkedTokenSource(shutdown);
        token.CancelAfter(TimeSpan.FromMinutes(3));
        var changed = await database.CheckSubscriptionAsync(id, AppSettings.Instance.SubscriptionUpdateHours, force,
            new Reader(sources, source, token.Token), token.Token);
        if (notify && changed && !token.IsCancellationRequested)
            ExplicitChanged?.Invoke();
        return changed;
    }

    private async Task TickAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMinutes(1));
        while (await timer.WaitForNextTickAsync(ct))
        {
            if (sources.HostWindowHandle == 0 || !AppSettings.Instance.AdultConfirmed ||
                AppSettings.Instance.Incognito || AppSettings.Instance.SubscriptionUpdateHours <= 0) continue;
            try
            {
                if (JsonNode.Parse(await database.DueSubscriptionsAsync(ct)) is not JsonArray targets) continue;
                foreach (var target in targets.OfType<JsonObject>())
                {
                    if (AppSettings.Instance.Incognito) break;
                    await CheckAsync(target["id"]!.GetValue<string>(), target["source"]!.GetValue<string>(), false, ct);
                }
            }
            catch (Exception) when (!ct.IsCancellationRequested) { /* 独占租约和下次检查时间由核心管理。 */ }
        }
    }
}
