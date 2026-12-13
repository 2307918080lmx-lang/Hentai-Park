using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.Core.Configuration;
using Park.Core.Models;
using Windows.Graphics.Imaging;
using Windows.Storage.Streams;

namespace Park.App.Controls;

/// <summary>仅用于封面和缩略预览，不改变正文、导出或缓存的文件。</summary>
internal static class PrivatePreview
{
    internal static readonly SemaphoreSlim LoadGate = new(6, 6);

    public static Action<bool> Bind(Image target,Func<bool,CancellationToken,Task<byte[]>> fetch,bool forced=false,
        UIElement? placeholder=null,BitmapBounds? crop=null,Action<bool>? failed=null,int decodePixelWidth=0)
    {
        var settings=AppSettings.Instance;bool subscribed=false;
        void Clear(){target.Source=null;if(placeholder!=null)placeholder.Visibility=Visibility.Visible;}
        var loader=new CoverPrivacyLoader<ImageSource>(forced,()=>settings.BlurCovers,()=>subscribed&&target.IsLoaded,
            async (refresh,blurred,ct)=>{
                await LoadGate.WaitAsync(ct);
                try
                {
                    ct.ThrowIfCancellationRequested();
                    var bytes=await fetch(refresh,ct);
                    ct.ThrowIfCancellationRequested();
                    return await Decode(bytes,blurred,crop,ct,decodePixelWidth);
                }
                finally { LoadGate.Release(); }
            },
            Clear,bitmap=>{target.Source=bitmap;if(placeholder!=null)placeholder.Visibility=Visibility.Collapsed;},value=>failed?.Invoke(value));
        void Privacy(){
            // 来自主 UI 的开关立即撤下旧图；从后台恢复设置则排进最高优先级 UI 工作。
            if(forced)return;loader.Invalidate();
            void Run(){if(subscribed)_=loader.LoadAsync(false);}
            if(target.DispatcherQueue.HasThreadAccess)Run();else target.DispatcherQueue.TryEnqueue(DispatcherQueuePriority.High,Run);
        }
        void Start(){if(subscribed)return;subscribed=true;settings.CoverPrivacyChanged+=Privacy;_=loader.LoadAsync(false);}
        target.Loaded+=(_,_)=>Start();
        target.Unloaded+=(_,_)=>{settings.CoverPrivacyChanged-=Privacy;subscribed=false;loader.Unload();};
        if(target.IsLoaded)Start();else Clear();
        return refresh=>{if(target.IsLoaded)_=loader.LoadAsync(refresh);};
    }

    internal static async Task<ImageSource> Decode(byte[] bytes,bool blur,BitmapBounds? crop,CancellationToken ct,int decodePixelWidth=0){
        using var stream=new InMemoryRandomAccessStream();await stream.WriteAsync(bytes.AsBuffer());stream.Seek(0);
        ct.ThrowIfCancellationRequested();
        if(!blur&&crop==null){
            var original=new BitmapImage();
            if(decodePixelWidth>0){original.DecodePixelType=DecodePixelType.Logical;original.DecodePixelWidth=decodePixelWidth;}
            await original.SetSourceAsync(stream);
            return original;
        }
        using var output=await DecodePixelsAsync(stream,blur,crop,ct);
        var source=new SoftwareBitmapSource();await source.SetBitmapAsync(output);return source;
    }

    internal static async Task<SoftwareBitmap> DecodePixelsAsync(IRandomAccessStream stream,bool blur,BitmapBounds? crop,CancellationToken ct){
        var decoder=await BitmapDecoder.CreateAsync(stream);ct.ThrowIfCancellationRequested();
        var transform=new BitmapTransform();
        if(crop is {} box){
            if(box.Width==0||box.Height==0||(ulong)box.X+box.Width>decoder.PixelWidth||(ulong)box.Y+box.Height>decoder.PixelHeight||
                (ulong)box.Width*box.Height>4_194_304)throw new InvalidDataException();
            transform.Bounds=box;
        }else if(blur){
            var (w,h)=CoverPrivacy.Size(checked((int)decoder.PixelWidth),checked((int)decoder.PixelHeight));
            transform.ScaledWidth=(uint)w;transform.ScaledHeight=(uint)h;transform.InterpolationMode=BitmapInterpolationMode.Fant;
        }
        var image=await decoder.GetSoftwareBitmapAsync(BitmapPixelFormat.Bgra8,BitmapAlphaMode.Premultiplied,transform,
            crop==null?ExifOrientationMode.RespectExifOrientation:ExifOrientationMode.IgnoreExifOrientation,ColorManagementMode.DoNotColorManage);
        if(!blur&&!ct.IsCancellationRequested)return image;
        using var owned=image;
        ct.ThrowIfCancellationRequested();
        var input=new byte[checked(image.PixelWidth*image.PixelHeight*4)];image.CopyToBuffer(input.AsBuffer());
        int pixelWidth=image.PixelWidth,pixelHeight=image.PixelHeight;
        var filtered=input.Length<=1024?CoverPrivacy.Filter(input,pixelWidth,pixelHeight):
            await Task.Run(()=>CoverPrivacy.Filter(input,pixelWidth,pixelHeight),ct);
        ct.ThrowIfCancellationRequested();
        return SoftwareBitmap.CreateCopyFromBuffer(filtered.Pixels.AsBuffer(),BitmapPixelFormat.Bgra8,filtered.Width,filtered.Height,BitmapAlphaMode.Premultiplied);
    }
}