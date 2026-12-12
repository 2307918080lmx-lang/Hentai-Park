using System.Globalization;
using Park.Core.Configuration;
using Park.Core.Lifecycle;
using Park.Native.Bindings;

namespace Park.Library;

public sealed record BackupOptions(
    bool IncludeLibrary = true,
    bool IncludeSettings = true,
    bool IncludeSources = true,
    bool IncludeCredentials = false,
    bool Automatic = false);

public sealed class BackupService(LibraryStore library,Func<string> registry,Func<Task> suspendSources,Action resumeSources,Func<Task> reloadSources)
{
    private readonly SerialExecutor writes = new();
    private bool suspended;
    public async Task SuspendAsync() { suspended=true;await writes.Settled.ConfigureAwait(false); }
    public void Resume() => suspended=false;

    public Task<string> WriteToDirectoryAsync(string directory,BackupOptions options,string? password,CancellationToken ct=default) =>
        RunAsync(async () => {
            await AppSettings.Instance.FlushAsync(ct).ConfigureAwait(false);
            var scope=options.Automatic?BackupScope.Automatic:options.IncludeCredentials?BackupScope.WithCredentials:BackupScope.Manual;
            var name=await library.Database.Progress.CreateBackupAsync(directory,DateTime.Now.ToString("yyyyMMdd_HHmmss",CultureInfo.InvariantCulture),
                scope,options.IncludeLibrary,options.IncludeSettings,options.IncludeSources,registry(),password,ct).ConfigureAwait(false);
            return Path.Combine(directory,name);
        },ct);

    public Task RestoreAsync(string file,string? password,CancellationToken ct=default) =>
        RunAsync(async () => {
            await AppSettings.Instance.RestoreAsync(()=>library.Database.Progress.RestoreBackupAsync(file,registry(),password,ct),ct).ConfigureAwait(false);
            await reloadSources().ConfigureAwait(false);
            return true;
        },ct);

    private Task<T> RunAsync<T>(Func<Task<T>> operation,CancellationToken ct)
    {
        if(suspended)throw new InvalidOperationException("backup_suspended");
        return writes.RunAsync(async () => {
            try {
                await suspendSources().ConfigureAwait(false);
                await library.FlushAsync(ct).ConfigureAwait(false);
                return await operation().ConfigureAwait(false);
            }
            finally {resumeSources();}
        });
    }
}
