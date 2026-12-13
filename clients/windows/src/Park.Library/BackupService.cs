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

public sealed class BackupService(LibraryStore library,Func<string> registry,Func<Task> suspendSources,Action resumeSources,Func<Task> reloadSources,Func<Task>? flushSources=null)
{
    private readonly SerialExecutor writes = new();
    private bool suspended;
    private int automaticCheck;
    public bool LastAutomaticFailed {get;private set;}
    public async Task SuspendAsync() { suspended=true;await writes.Settled.ConfigureAwait(false); }
    public void Resume() => suspended=false;

    public Task<string> WriteToDirectoryAsync(string directory,BackupOptions options,string? password,CancellationToken ct=default) =>
        RunAsync(async () => {
            await AppSettings.Instance.FlushAsync(ct).ConfigureAwait(false);
            if(!options.IncludeLibrary&&!options.IncludeSettings&&!options.IncludeSources)throw new ArgumentException(nameof(options));
            var scope=options.Automatic?BackupScope.Automatic:options.IncludeSources&&options.IncludeCredentials?BackupScope.WithCredentials:BackupScope.Manual;
            var name=await library.Database.Progress.CreateBackupAsync(directory,DateTime.Now.ToString("yyyyMMdd_HHmmss",CultureInfo.InvariantCulture),
                scope,options.IncludeLibrary,options.IncludeSettings,options.IncludeSources,registry(),password,ct).ConfigureAwait(false);
            return Path.Combine(directory,name);
        },ct);

    public async Task<string?> AutomaticIfDueAsync(string directory,CancellationToken ct=default)
    {
        var s=AppSettings.Instance;
        var now=DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();var last=s.LastAutoBackup;int hours=s.AutoBackupHours;
        if(suspended||hours<=0||last>0&&last<=now&&now-last<hours*3600000L)return null;
        if(Interlocked.Exchange(ref automaticCheck,1)!=0)return null;
        try {
            var file=await RunAsync(async ()=>{
                string? name=null;
                await s.RestoreAsync(async ()=>{name=await library.Database.Progress.AutomaticBackupAsync(directory,
                    DateTime.Now.ToString("yyyyMMdd_HHmmss",CultureInfo.InvariantCulture),registry(),ct).ConfigureAwait(false);},ct).ConfigureAwait(false);
                return name==null?null:Path.Combine(directory,name);
            },ct,pauseInteractive:false).ConfigureAwait(false);
            LastAutomaticFailed=false;return file;
        }catch(OperationCanceledException){throw;}
        catch{LastAutomaticFailed=true;throw;}
        finally{Volatile.Write(ref automaticCheck,0);}
    }

    public Task RestoreAsync(string file,string? password,CancellationToken ct=default) =>
        RunAsync(async () => {
            await AppSettings.Instance.RestoreAsync(()=>library.Database.Progress.RestoreBackupAsync(file,registry(),password,ct),ct).ConfigureAwait(false);
            await reloadSources().ConfigureAwait(false);
            return true;
        },ct);

    private Task<T> RunAsync<T>(Func<Task<T>> operation,CancellationToken ct,bool pauseInteractive=true)
    {
        if(suspended)throw new InvalidOperationException("backup_suspended");
        return writes.RunAsync(async () => {
            try {
                if(pauseInteractive)await suspendSources().ConfigureAwait(false);
                else if(flushSources is not null)await flushSources().ConfigureAwait(false);
                await library.FlushAsync(ct).ConfigureAwait(false);
                return await operation().ConfigureAwait(false);
            }
            finally {if(pauseInteractive)resumeSources();}
        });
    }
}
