using System.Collections.Concurrent;
using System.ComponentModel;
using System.Runtime.InteropServices;

namespace Park.App.Services;

/// Small native tray host for the unpackaged WinUI application. The tray menu
/// always exposes both restore and explicit exit so hiding the last window is reversible.
internal sealed class WindowsTray : IDisposable
{
    private const int WmApp = 0x8000;
    private const int WmTray = WmApp + 1;
    private const int WmCommand = 0x0111;
    private const int WmNcCreate = 0x0081;
    private const int WmNcDestroy = 0x0082;
    private const int WmLButtonDblClk = 0x0203;
    private const int WmRButtonUp = 0x0205;
    private const uint NimAdd = 0;
    private const uint NimDelete = 2;
    private const uint NifMessage = 1;
    private const uint NifIcon = 2;
    private const uint NifTip = 4;
    private const uint MfString = 0;
    private const uint TpmReturnCmd = 0x0100;
    private const uint TpmRightButton = 0x0002;
    private const nint HwndMessage = -3;
    private const int OpenCommand = 1;
    private const int ExitCommand = 2;

    private static readonly WndProc WindowProcedure = WindowProc;
    private static readonly ConcurrentDictionary<nint, WindowsTray> Instances = new();
    private readonly Action _restore;
    private readonly Action _exit;
    private readonly string _openLabel;
    private readonly string _exitLabel;
    private Thread? _thread;
    private uint _threadId;
    private nint _window;
    private nint _icon;
    private bool _disposed;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct NotifyIconData
    {
        public uint CbSize;
        public nint HWnd;
        public uint Id;
        public uint Flags;
        public uint CallbackMessage;
        public nint Icon;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string Tip;
        public uint State;
        public uint StateMask;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string Info;
        public uint TimeoutOrVersion;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string InfoTitle;
        public uint InfoFlags;
        public Guid GuidItem;
        public nint BalloonIcon;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WindowClassEx
    {
        public uint Size;
        public uint Style;
        public WndProc Procedure;
        public int ClassExtra;
        public int WindowExtra;
        public nint Instance;
        public nint Icon;
        public nint Cursor;
        public nint Background;
        public string? MenuName;
        public string ClassName;
        public nint SmallIcon;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct CreateStruct
    {
        public nint CreateParams;
        public nint Instance;
        public nint Menu;
        public nint Parent;
        public int Height;
        public int Width;
        public int Y;
        public int X;
        public int Style;
        public nint Name;
        public nint Class;
        public uint ExStyle;
    }

    [StructLayout(LayoutKind.Sequential)] private struct Point { public int X; public int Y; }
    [StructLayout(LayoutKind.Sequential)] private struct Message { public nint HWnd; public uint Value; public nuint WParam; public nint LParam; public uint Time; public Point Point; }
    [UnmanagedFunctionPointer(CallingConvention.Winapi)] private delegate nint WndProc(nint hWnd, uint message, nuint wParam, nint lParam);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)] private static extern ushort RegisterClassEx(ref WindowClassEx windowClass);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)] private static extern nint CreateWindowEx(uint exStyle, string className, string windowName, uint style, int x, int y, int width, int height, nint parent, nint menu, nint instance, nint parameter);
    [DllImport("user32.dll")] private static extern nint DefWindowProc(nint hWnd, uint message, nuint wParam, nint lParam);
    [DllImport("user32.dll")] private static extern bool DestroyWindow(nint hWnd);
    [DllImport("user32.dll")] private static extern bool GetMessage(out Message message, nint hWnd, uint min, uint max);
    [DllImport("user32.dll")] private static extern bool TranslateMessage(ref Message message);
    [DllImport("user32.dll")] private static extern nint DispatchMessage(ref Message message);
    [DllImport("user32.dll")] private static extern bool PostThreadMessage(uint threadId, uint message, nuint wParam, nint lParam);
    [DllImport("user32.dll")] private static extern nint CreatePopupMenu();
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern bool AppendMenu(nint menu, uint flags, nuint id, string text);
    [DllImport("user32.dll")] private static extern uint TrackPopupMenu(nint menu, uint flags, int x, int y, int reserved, nint owner, nint rect);
    [DllImport("user32.dll")] private static extern bool DestroyMenu(nint menu);
    [DllImport("user32.dll")] private static extern bool GetCursorPos(out Point point);
    [DllImport("user32.dll")] private static extern bool SetForegroundWindow(nint hWnd);
    [DllImport("shell32.dll", CharSet = CharSet.Unicode)] private static extern bool Shell_NotifyIcon(uint message, ref NotifyIconData data);
    [DllImport("user32.dll")] private static extern nint LoadIcon(nint instance, nint name);
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();

    public WindowsTray(Action restore, Action exit, string openLabel, string exitLabel)
    {
        _restore = restore;
        _exit = exit;
        _openLabel = openLabel;
        _exitLabel = exitLabel;
        _thread = new Thread(Run) { IsBackground = true, Name = "HentaiPark tray" };
        _thread.Start();
    }

    private void Run()
    {
        _threadId = GetCurrentThreadId();
        var className = $"HentaiParkTray_{Environment.ProcessId}";
        var cls = new WindowClassEx
        {
            Size = (uint)Marshal.SizeOf<WindowClassEx>(),
            Procedure = WindowProcedure,
            ClassName = className,
        };
        RegisterClassEx(ref cls);
        var handle = GCHandle.Alloc(this);
        try
        {
            _window = CreateWindowEx(0, className, "HentaiPark", 0, 0, 0, 0, 0, HwndMessage, 0, 0, GCHandle.ToIntPtr(handle));
            if (_window == 0) throw new Win32Exception(Marshal.GetLastWin32Error());
            _icon = LoadIcon(0, (nint)32512);
            var data = NewIconData();
            Shell_NotifyIcon(NimAdd, ref data);
            while (GetMessage(out var message, 0, 0, 0))
            {
                TranslateMessage(ref message);
                DispatchMessage(ref message);
            }
            data = NewIconData();
            Shell_NotifyIcon(NimDelete, ref data);
            if (_window != 0) DestroyWindow(_window);
        }
        finally
        {
            if (handle.IsAllocated) handle.Free();
            _window = 0;
            _threadId = 0;
        }
    }

    private NotifyIconData NewIconData() => new()
    {
        CbSize = (uint)Marshal.SizeOf<NotifyIconData>(),
        HWnd = _window,
        Id = 1,
        Flags = NifMessage | NifIcon | NifTip,
        CallbackMessage = WmTray,
        Icon = _icon,
        Tip = "HentaiPark",
        Info = string.Empty,
        InfoTitle = string.Empty,
    };

    private static nint WindowProc(nint hWnd, uint message, nuint wParam, nint lParam)
    {
        if (message == WmNcCreate)
        {
            var create = Marshal.PtrToStructure<CreateStruct>(lParam);
            var handle = GCHandle.FromIntPtr(create.CreateParams);
            if (handle.Target is WindowsTray tray) Instances[hWnd] = tray;
        }
        if (!Instances.TryGetValue(hWnd, out var instance)) return DefWindowProc(hWnd, message, wParam, lParam);
        if (message == WmTray)
        {
            var action = (uint)lParam;
            if (action == WmLButtonDblClk) instance._restore();
            else if (action == WmRButtonUp) instance.ShowMenu();
        }
        else if (message == WmCommand)
        {
            switch ((int)(wParam & 0xffff))
            {
                case OpenCommand: instance._restore(); break;
                case ExitCommand: instance._exit(); break;
            }
        }
        else if (message == WmNcDestroy) Instances.TryRemove(hWnd, out _);
        return DefWindowProc(hWnd, message, wParam, lParam);
    }

    private void ShowMenu()
    {
        if (!GetCursorPos(out var point)) return;
        var menu = CreatePopupMenu();
        if (menu == 0) return;
        try
        {
            AppendMenu(menu, MfString, OpenCommand, _openLabel);
            AppendMenu(menu, MfString, ExitCommand, _exitLabel);
            SetForegroundWindow(_window);
            var command = TrackPopupMenu(menu, TpmReturnCmd | TpmRightButton, point.X, point.Y, 0, _window, 0);
            if (command == OpenCommand) _restore();
            else if (command == ExitCommand) _exit();
        }
        finally { DestroyMenu(menu); }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_threadId != 0) PostThreadMessage(_threadId, 0x0012, 0, 0);
        _thread = null;
    }
}
