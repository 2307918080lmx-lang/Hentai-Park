using System.Collections.Concurrent;
using System.Net;
using System.Text.Json;
using Park.Core.Lifecycle;
using Park.Core.Configuration;

namespace Park.Engine.Network;

public sealed record StoredCookie(
    string Name,
    string Value,
    string Domain,
    string Path,
    bool Secure,
    bool HttpOnly,
    long? ExpiresAtMs,
    bool HostOnly=false);

/// <summary>
/// Strictly partitioned cookie jar per source plugin.
/// Secure cookies are never sent over plain HTTP; clear/export/import stay isolated per partition.
/// </summary>
public sealed class SourceCookieStore
{
    private readonly ConcurrentDictionary<string, List<StoredCookie>> _partitions = new(StringComparer.Ordinal);
    private readonly Lock _sync = new();
    private readonly SerialExecutor _edits = new();
    private readonly Dictionary<string, CancellationTokenSource> _sessions = new(StringComparer.Ordinal);

    internal CancellationToken Session(string partition)
    {
        lock (_sync)
        {
            if (!_sessions.TryGetValue(partition, out var session))
                _sessions[partition] = session = new CancellationTokenSource();
            return session.Token;
        }
    }

    public Task LoadAllAsync(CancellationToken ct = default) => _edits.RunAsync(async () =>
    {
        AppPaths.EnsureDirectories();
        var loaded = new Dictionary<string,List<StoredCookie>>(StringComparer.Ordinal);
        foreach (var file in Directory.EnumerateFiles(AppPaths.CookiesDir, "*.json"))
        {
            var partition = Path.GetFileNameWithoutExtension(file);
            var raw = await File.ReadAllBytesAsync(file, ct).ConfigureAwait(false);
            var json = Park.Native.Bindings.ParkFfiMethods.UnprotectSiteData(file, raw);
            var list = JsonSerializer.Deserialize<List<StoredCookie>>(json) ?? [];
            loaded[partition] = PruneExpired(list);
        }
        CancellationTokenSource[] previous;
        lock (_sync)
        {
            previous = _sessions.Values.ToArray();
            _sessions.Clear();
            _partitions.Clear();
            foreach (var (key, values) in loaded) _partitions[key] = values;
        }
        foreach (var session in previous) { session.Cancel(); session.Dispose(); }
    });

    public Dictionary<string, string> GetCookies(string partition, Uri uri)
    {
        var result = new Dictionary<string, string>(StringComparer.Ordinal);

        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var isHttps = string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase);
        var host = uri.Host.ToLowerInvariant();
        var reqPath = string.IsNullOrEmpty(uri.AbsolutePath) ? "/" : uri.AbsolutePath;

        lock (_sync)
        {
            if (!_partitions.TryGetValue(partition, out var list)) return result;
            foreach (var c in list)
            {
                if (c.ExpiresAtMs is { } exp && exp <= now) continue;
                if (c.Secure && !isHttps) continue;
                if (c.HostOnly ? !string.Equals(host,c.Domain,StringComparison.OrdinalIgnoreCase) : !DomainMatches(host,c.Domain)) continue;
                if (!reqPath.StartsWith(c.Path,StringComparison.Ordinal) ||
                    (reqPath.Length>c.Path.Length && !c.Path.EndsWith('/') && reqPath[c.Path.Length]!='/')) continue;
                result[c.Name] = c.Value;
            }
        }
        return result;
    }

    public string BuildCookieHeader(string partition, Uri uri)
    {
        var map = GetCookies(partition, uri);
        return map.Count == 0 ? string.Empty : string.Join("; ", map.Select(kv => $"{kv.Key}={kv.Value}"));
    }

    // 验证页需要保留路径、主机范围及 HttpOnly 等属性。只允许本站能使用的 Cookie，
    // 不把登录授权域、验证组件域或同一分区下的其他独立站点交给浏览器。
    private static bool InScope(StoredCookie cookie, Uri page, IReadOnlyList<string> domains) =>
        PublicAddressValidator.HostInDomains(cookie.Domain, domains) &&
        (cookie.HostOnly ? page.IdnHost == cookie.Domain : DomainMatches(page.IdnHost, cookie.Domain));

    public IReadOnlyList<StoredCookie> VerificationCookies(string partition, Uri page, IReadOnlyList<string> domains)
    {
        lock (_sync)
        {
            if (!_partitions.TryGetValue(partition, out var list)) return [];
            return PruneExpired(list.Where(cookie => InScope(cookie, page, domains)));
        }
    }

    // 用打开时的快照做差量合并。其他请求已更新的条目不覆盖，清除会话后不接收迟到结果。
    public Task CompleteVerificationAsync(string partition, Uri page, IReadOnlyList<string> domains,
        IReadOnlyList<StoredCookie> before, IReadOnlyList<StoredCookie> after, CancellationToken ct) =>
        _edits.RunAsync(async () =>
        {
            ct.ThrowIfCancellationRequested();
            List<StoredCookie> next;
            lock (_sync) next = _partitions.TryGetValue(partition, out var current) ? PruneExpired(current) : [];
            static (string, string, string) Key(StoredCookie cookie) => (cookie.Name, cookie.Domain, cookie.Path);
            var original = before.Where(cookie => InScope(cookie, page, domains)).ToDictionary(Key);
            var result = PruneExpired(after.Where(cookie => InScope(cookie, page, domains))).ToDictionary(Key);
            foreach (var key in original.Keys.Union(result.Keys))
            {
                var initial = original.GetValueOrDefault(key);
                var updated = result.GetValueOrDefault(key);
                if (initial == updated || next.FirstOrDefault(cookie => Key(cookie) == key) != initial) continue;
                if (initial != null) next.Remove(initial);
                if (updated != null) next.Add(updated);
            }
            ct.ThrowIfCancellationRequested();
            await PersistPartitionAsync(partition, next, ct).ConfigureAwait(false);
            lock (_sync) _partitions[partition] = next;
        });

    public Task SetCookiesAsync(string partition, Uri uri, IReadOnlyDictionary<string, string> values, bool? forceSecure = null, CancellationToken ct = default) => _edits.RunAsync(async () =>
    {
        ct.ThrowIfCancellationRequested();
        var isHttps = forceSecure ?? string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase);
        var host = uri.Host.ToLowerInvariant();
        List<StoredCookie> snapshot;

        lock (_sync)
        {
            var list = _partitions.GetOrAdd(partition, _ => []);
            foreach (var (name, val) in values)
            {
                if (string.IsNullOrWhiteSpace(name)) continue;
                list.RemoveAll(c => string.Equals(c.Name, name, StringComparison.Ordinal) && DomainMatches(host, c.Domain));
                list.Add(new StoredCookie(name.Trim(), val ?? string.Empty, host, "/", isHttps, false, null,true));
            }
            snapshot = PruneExpired(list);
            _partitions[partition] = snapshot;
        }

        await PersistPartitionAsync(partition, snapshot, CancellationToken.None).ConfigureAwait(false);
    });

    public Task ImportCookiesAsync(string partition, Uri uri, IReadOnlyDictionary<string,string> values) =>
        _edits.RunAsync(async () =>
        {
            var host = uri.IdnHost.ToLowerInvariant();
            List<StoredCookie> next;
            lock (_sync)
            {
                next = _partitions.TryGetValue(partition, out var current) ? current.ToList() : [];
            }
            next.RemoveAll(cookie => cookie.Domain == host && cookie.Path == "/" && values.ContainsKey(cookie.Name));
            next.AddRange(values.Select(pair => new StoredCookie(pair.Key,pair.Value,host,"/",true,false,null,true)));
            next = PruneExpired(next);
            await PersistPartitionAsync(partition,next,CancellationToken.None).ConfigureAwait(false);
            lock (_sync) _partitions[partition] = next;
        });

    public Task CaptureSetCookieHeadersAsync(string partition, Uri uri, IEnumerable<string> setCookieHeaders, CancellationToken ct = default) => _edits.RunAsync(async () =>
    {
        ct.ThrowIfCancellationRequested();
        var container = new CookieContainer();
        foreach (var header in setCookieHeaders)
        {
            try { container.SetCookies(uri, header); } catch { /* ignore malformed upstream cookie */ }
        }

        var parsed = container.GetCookies(uri);
        if (parsed.Count == 0) return;

        List<StoredCookie> snapshot;
        lock (_sync)
        {
            var list = _partitions.GetOrAdd(partition, _ => []);
            foreach (Cookie c in parsed)
            {
                var domain = string.IsNullOrEmpty(c.Domain) ? uri.Host.ToLowerInvariant() : c.Domain.TrimStart('.').ToLowerInvariant();
                var path = string.IsNullOrEmpty(c.Path) ? "/" : c.Path;
                long? exp = c.Expires != DateTime.MinValue ? new DateTimeOffset(c.Expires.ToUniversalTime()).ToUnixTimeMilliseconds() : null;

                list.RemoveAll(existing =>
                    string.Equals(existing.Name, c.Name, StringComparison.Ordinal) &&
                    string.Equals(existing.Domain, domain, StringComparison.OrdinalIgnoreCase) &&
                    string.Equals(existing.Path, path, StringComparison.Ordinal));

                if (!c.Expired)
                {
                    list.Add(new StoredCookie(c.Name, c.Value, domain, path, c.Secure, c.HttpOnly, exp));
                }
            }
            snapshot = PruneExpired(list);
            _partitions[partition] = snapshot;
        }

        await PersistPartitionAsync(partition, snapshot, CancellationToken.None).ConfigureAwait(false);
    });

    public Task ClearAsync(string partition, Uri? uri = null, CancellationToken ct = default) => _edits.RunAsync(async () =>
    {
        ct.ThrowIfCancellationRequested();
        CancellationTokenSource? previous;
        List<StoredCookie>? snapshot = null;
        lock (_sync)
        {
            _sessions.Remove(partition, out previous);
            if (uri is null)
            {
                _partitions.TryRemove(partition, out _);
            }
            else if (_partitions.TryGetValue(partition, out var list))
            {
                var host = uri.Host.ToLowerInvariant();
                list.RemoveAll(c => DomainMatches(host, c.Domain));
                snapshot = [.. list];
            }
        }

        previous?.Cancel();
        previous?.Dispose();
        var path = GetPartitionPath(partition);
        if (uri is null)
        {
            if (File.Exists(path)) File.Delete(path);
        }
        else if (snapshot is not null)
        {
            await PersistPartitionAsync(partition, snapshot, CancellationToken.None).ConfigureAwait(false);
        }
    });

    private static List<StoredCookie> PruneExpired(IEnumerable<StoredCookie> items)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return items.Where(c => c.ExpiresAtMs is null || c.ExpiresAtMs.Value > now).ToList();
    }

    private static bool DomainMatches(string requestHost, string cookieDomain)
    {
        var d = cookieDomain.TrimStart('.').ToLowerInvariant();
        return requestHost == d || requestHost.EndsWith("." + d, StringComparison.Ordinal);
    }

    private static string GetPartitionPath(string partition)
    {
        var safe = string.Concat(partition.Where(c => char.IsAsciiLetterOrDigit(c) || c is '_' or '-'));
        if (string.IsNullOrEmpty(safe)) safe = "_default";
        return Path.Combine(AppPaths.CookiesDir, $"{safe}.json");
    }

    private static Task PersistPartitionAsync(string partition, List<StoredCookie> cookies, CancellationToken ct)
    {
        var path = GetPartitionPath(partition);
        var json = JsonSerializer.SerializeToUtf8Bytes(cookies);
        var encrypted = Park.Native.Bindings.ParkFfiMethods.ProtectSiteData(path, json);
        return AppPaths.WriteFileAtomicAsync(path, encrypted, ct);
    }
}
