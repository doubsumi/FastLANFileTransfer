using Microsoft.Win32;
using Qingzhou.Windows.Application;
using Qingzhou.Windows.Domain.Contracts;
using Qingzhou.Windows.Infrastructure.Networking;
using Qingzhou.Windows.Infrastructure.Transfers;
using Qingzhou.Windows.Presentation.Wpf.Settings;
using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Net.Http.Json;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace Qingzhou.Windows.Presentation.Wpf;

public partial class MainWindow : Window
{
    private readonly SessionState session;
    private readonly UdpDiscoveryService discovery;
    private readonly LocalHttpHost httpHost;
    private readonly HttpClient httpClient = LanHttpClientFactory.Create(TimeSpan.FromMinutes(10));
    private readonly WindowsFileStore fileStore = new();
    private readonly AppSettings settings = SettingsStore.Load();

    private readonly HashSet<Guid> selectedPublished = [];
    private readonly HashSet<string> selectedPublic = [];
    private readonly HashSet<Guid> selectedDeviceFiles = [];

    private readonly ObservableCollection<PublishedItem> publishedItems = [];
    private readonly ObservableCollection<DeviceItem> deviceItems = [];
    private readonly ObservableCollection<PublicItem> publicItems = [];
    private readonly ObservableCollection<DeviceFileItem> deviceFiles = [];
    private readonly ObservableCollection<OfferOptionItem> offerOptions = [];
    private readonly ObservableCollection<DownloadHistoryItem> downloadHistoryItems = [];

    private readonly Dictionary<Guid, List<RemoteFileDto>> remotePublicCache = new();
    private readonly Queue<ReceiveOffer> offerQueue = new();
    private readonly Queue<DownloadRequestRecord> downloadRequestQueue = new();
    private readonly DispatcherTimer publicPollTimer = new() { Interval = TimeSpan.FromSeconds(3) };
    private readonly DispatcherTimer toastTimer = new();
    private readonly DispatcherTimer statusEllipsisTimer = new() { Interval = TimeSpan.FromMilliseconds(420) };
    private readonly DispatcherTimer manualSearchTimer = new() { Interval = TimeSpan.FromSeconds(4) };
    private bool switchingDiscovery;
    private int discoveryGeneration;
    private int statusEllipsisTicks;

    private string publishedSignature = "";
    private string devicesSignature = "";
    private string publicSignature = "";

    private ModalKind currentModal = ModalKind.None;
    private ReceiveOffer? currentOffer;
    private DownloadRequestRecord? currentDownloadRequest;
    private NearbyDevice? deviceFilesTarget;
    private NearbyDevice? offerPickerDevice;
    private List<PublishedFile> offerPickerFiles = [];
    private HashSet<Guid> selectedOfferFileIds = [];
    private bool publicPollBusy;
    private bool discoveryPaused;
    private bool sendingOffer;
    private CancellationTokenSource? downloadCts;
    private Func<Task>? toastAction;

    private enum ModalKind { None, Offer, DownloadRequest, DeviceFiles, OfferPicker }

    public MainWindow(SessionState session, UdpDiscoveryService discovery, LocalHttpHost httpHost)
    {
        InitializeComponent();
        this.session = session;
        this.discovery = discovery;
        this.httpHost = httpHost;

        PublishedFilesList.ItemsSource = publishedItems;
        DevicesList.ItemsSource = deviceItems;
        PublicChannelList.ItemsSource = publicItems;
        DeviceFilesList.ItemsSource = deviceFiles;
        OfferFileOptions.ItemsSource = offerOptions;
        DownloadHistoryList.ItemsSource = downloadHistoryItems;

        session.Changed += Session_Changed;
        session.OfferReceived += Session_OfferReceived;
        session.DownloadRequestReceived += Session_DownloadRequestReceived;
        httpHost.RelayHub.Changed += RelayHub_Changed;
        discovery.DeviceSeen += Discovery_DeviceSeen;
        discovery.DeviceOffline += Discovery_DeviceOffline;
        toastTimer.Tick += (_, _) => HideToast();
        statusEllipsisTimer.Tick += (_, _) =>
        {
            statusEllipsisTicks++;
            StatusText.Text = StatusRunningText();
        };
        manualSearchTimer.Tick += async (_, _) =>
        {
            manualSearchTimer.Stop();
            switchingDiscovery = true;
            await discovery.StopAsync(CancellationToken.None);
            switchingDiscovery = false;
            UpdateStatusPill();
        };
        ApplySettingsToUi();
        RefreshDownloadHistory();
    }

    // ============================================================================================
    // Window chrome, lifecycle and window commands
    // ============================================================================================

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        var handle = new WindowInteropHelper(this).Handle;
        var source = HwndSource.FromHwnd(handle);
        source?.AddHook(WndProc);
        try
        {
            var preference = 2; // DWMWCP_ROUND: rounded window corners on Windows 11
            DwmSetWindowAttribute(handle, 33, ref preference, sizeof(int));
        }
        catch
        {
            // Older Windows versions ignore the corner preference.
        }
    }

    private void Window_Loaded(object sender, RoutedEventArgs e)
    {
        RefreshAll();
        publicPollTimer.Tick += PublicPollTimer_Tick;
        publicPollTimer.Start();
        _ = RefreshRemotePublicAsync();
    }

    private void Window_Closed(object? sender, EventArgs e)
    {
        session.Changed -= Session_Changed;
        session.OfferReceived -= Session_OfferReceived;
        session.DownloadRequestReceived -= Session_DownloadRequestReceived;
        discovery.DeviceSeen -= Discovery_DeviceSeen;
        discovery.DeviceOffline -= Discovery_DeviceOffline;
        publicPollTimer.Stop();
        toastTimer.Stop();
        statusEllipsisTimer.Stop();
        manualSearchTimer.Stop();
        StopWaves();
        downloadCts?.Cancel();
        downloadCts?.Dispose();
        httpClient.Dispose();
    }

    private void Window_StateChanged(object? sender, EventArgs e)
    {
        if (MaximizeButton is null) return;
        if (WindowState == WindowState.Maximized)
        {
            MaximizeButton.Content = "\uE923";
            MaximizeButton.ToolTip = "还原";
            WindowRootBorder.CornerRadius = new CornerRadius(0);
            WindowRootBorder.Margin = new Thickness(0);
        }
        else
        {
            MaximizeButton.Content = "\uE922";
            MaximizeButton.ToolTip = "最大化";
            WindowRootBorder.CornerRadius = new CornerRadius(18);
            WindowRootBorder.Margin = new Thickness(8);
        }
        if (WindowState != WindowState.Minimized && currentModal == ModalKind.None) TryShowNextPrompt();
    }

    // 无边框透明窗口不再使用 WindowChrome，标题栏拖动与双击最大化自行处理
    private void TitleBar_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ClickCount == 2)
        {
            WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;
            return;
        }
        if (e.LeftButton == MouseButtonState.Pressed && WindowState != WindowState.Maximized) DragMove();
    }

    private void MinimizeButton_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void MaximizeButton_Click(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    private void CloseButton_Click(object sender, RoutedEventArgs e) => Close();

    private void Window_PreviewKeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == Key.Escape && SettingsLayer.Visibility == Visibility.Visible)
        {
            SettingsLayer.Visibility = Visibility.Collapsed;
            e.Handled = true;
            return;
        }
        if (e.Key == Key.Escape && currentModal is ModalKind.DeviceFiles or ModalKind.OfferPicker)
        {
            CloseModal();
            e.Handled = true;
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X; public int Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct MINMAXINFO
    {
        public POINT ptReserved;
        public POINT ptMaxSize;
        public POINT ptMaxPosition;
        public POINT ptMinTrackSize;
        public POINT ptMaxTrackSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left; public int Top; public int Right; public int Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct MONITORINFO
    {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public uint dwFlags;
    }

    private const int WM_GETMINMAXINFO = 0x0024;
    private const int WM_NCHITTEST = 0x0084;
    [DllImport("user32.dll")] private static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint dwFlags);
    [DllImport("user32.dll")] private static extern bool GetMonitorInfo(IntPtr hMonitor, ref MONITORINFO lpmi);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        // 透明无边框窗口没有系统缩放边框，命中边缘时返回对应非客户区代码以保留拖动缩放
        if (msg == WM_NCHITTEST && WindowState != WindowState.Maximized)
        {
            long lp = lParam.ToInt64();
            var screen = new Point((short)(lp & 0xFFFF), (short)((lp >> 16) & 0xFFFF));
            var p = PointFromScreen(screen);
            const double edge = 7;
            bool left = p.X < edge, right = p.X > ActualWidth - edge;
            bool top = p.Y < edge, bottom = p.Y > ActualHeight - edge;
            if (left || right || top || bottom)
            {
                handled = true;
                return new IntPtr(left && top ? 13 : right && top ? 14 : left && bottom ? 16 : right && bottom ? 17
                    : left ? 10 : right ? 11 : top ? 12 : 15);
            }
        }
        if (msg == WM_GETMINMAXINFO)
        {
            var info = Marshal.PtrToStructure<MINMAXINFO>(lParam);
            var monitor = MonitorFromWindow(hwnd, 2 /* MONITOR_DEFAULTTONEAREST */);
            if (monitor != IntPtr.Zero)
            {
                var monitorInfo = new MONITORINFO { cbSize = Marshal.SizeOf<MONITORINFO>() };
                if (GetMonitorInfo(monitor, ref monitorInfo))
                {
                    var work = monitorInfo.rcWork;
                    var screen = monitorInfo.rcMonitor;
                    info.ptMaxPosition.X = work.Left - screen.Left;
                    info.ptMaxPosition.Y = work.Top - screen.Top;
                    info.ptMaxSize.X = work.Right - work.Left;
                    info.ptMaxSize.Y = work.Bottom - work.Top;
                    handled = true;
                }
            }
            Marshal.StructureToPtr(info, lParam, true);
        }
        return IntPtr.Zero;
    }

    // ============================================================================================
    // Session / discovery events and refreshes
    // ============================================================================================

    private void RelayHub_Changed(object? sender, EventArgs e)
    {
        void Refresh()
        {
            publicSignature = "";
            RefreshPublicChannel();
        }
        if (Dispatcher.CheckAccess()) Refresh();
        else _ = Dispatcher.BeginInvoke(new Action(Refresh));
    }

    private void Session_Changed(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(new Action(RefreshAll));

    private void Discovery_DeviceSeen(object? sender, NearbyDevice device) =>
        Dispatcher.BeginInvoke(new Action(() =>
        {
            if (discoveryPaused && !manualSearchTimer.IsEnabled) return;
            session.UpsertDevice(device);
            TriggerPublicPoll();
        }));

    private void Discovery_DeviceOffline(object? sender, Guid deviceId) =>
        Dispatcher.BeginInvoke(new Action(() =>
        {
            if (discoveryPaused) return;
            remotePublicCache.Remove(deviceId);
            session.RemoveDevice(deviceId);
            RefreshPublicChannel();
        }));

    private void PublicPollTimer_Tick(object? sender, EventArgs e) => TriggerPublicPoll();

    private void TriggerPublicPoll()
    {
        if (!IsLoaded) return;
        _ = RefreshRemotePublicAsync();
    }

    private void RefreshAll()
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(new Action(RefreshAll));
            return;
        }
        RefreshPublished();
        RefreshDevices();
        RefreshPublicChannel();
        UpdateStatusPill();
        Dispatcher.BeginInvoke(
            new Action(() => AppearanceEffects.ApplyGlow(this, settings.BackgroundOpacity)),
            DispatcherPriority.Render);
    }

    private string StatusRunningText() => "正在发现设备" + new string('.', 1 + statusEllipsisTicks % 3);

    private void UpdateStatusPill()
    {
        var searching = manualSearchTimer.IsEnabled;
        NearbyPanelBorder.Cursor = discoveryPaused ? Cursors.Hand : Cursors.Arrow;
        DiscoveryHint.Text = !discoveryPaused ? "自动发现中" : searching ? "正在查找…" : "点击卡片手动查找";
        DiscoveryEmpty.Text = discoveryPaused && !searching ? "已停止发现设备" : "正在发现附近设备…";
        DiscoveryHelp.Text = discoveryPaused ? "点击卡片查找一次，点击顶部状态恢复自动发现" : "请确认对方已打开轻舟并处于同一局域网";
        if (discoveryPaused)
        {
            statusEllipsisTimer.Stop();
            StatusText.Text = "已停止发现设备";
            return;
        }
        StatusText.Text = StatusRunningText();
        if (!statusEllipsisTimer.IsEnabled) statusEllipsisTimer.Start();
    }

    private async void StatusPill_Click(object sender, MouseButtonEventArgs e)
    {
        e.Handled = true;
        if (switchingDiscovery) return;
        switchingDiscovery = true;
        discoveryGeneration++;
        discoveryPaused = !discoveryPaused;
        statusEllipsisTicks = 0;
        UpdateStatusPill();
        if (discoveryPaused)
        {
            StopWaves();
            publicPollTimer.Stop();
            remotePublicCache.Clear();
            foreach (var device in session.Devices) session.RemoveDevice(device.DeviceId);
            await discovery.StopAsync(CancellationToken.None);
            StatusDot.SetResourceReference(System.Windows.Shapes.Shape.FillProperty, "TextTertiaryBrush");
            StatusPill.ToolTip = "点击恢复发现设备";
            ShowToast("已停止发现附近设备");
        }
        else
        {
            StopWaves();
            if (manualSearchTimer.IsEnabled)
            {
                manualSearchTimer.Stop();
                await discovery.StopAsync(CancellationToken.None);
            }
            try
            {
                await discovery.StartAsync(CancellationToken.None);
            }
            catch (System.Net.Sockets.SocketException)
            {
                discoveryPaused = true;
                UpdateStatusPill();
                switchingDiscovery = false;
                ShowToast("无法恢复发现，请检查网络或端口占用");
                return;
            }
            publicPollTimer.Start();
            StatusDot.SetResourceReference(System.Windows.Shapes.Shape.FillProperty, "AccentBrush");
            StatusPill.ToolTip = "点击停止发现设备";
            ShowToast("已恢复发现附近设备");
        }
        switchingDiscovery = false;
        UpdateStatusPill();
    }

    private void RefreshPublished()
    {
        var files = session.PublishedFiles;
        var signature = string.Join("|", files.Select(file => $"{file.FileId}:{file.Name}:{file.Size}:{file.Visibility}"));
        if (signature == publishedSignature) return;
        publishedSignature = signature;
        var presentIds = files.Select(file => file.FileId).ToHashSet();
        selectedPublished.RemoveWhere(id => !presentIds.Contains(id));
        publishedItems.Clear();
        foreach (var file in files)
        {
            publishedItems.Add(new PublishedItem(
                file.FileId,
                file.Name,
                $"{FormatFileSize(file.Size)} · {(file.Visibility == FileVisibility.Public ? "已公开到公共频道" : "仅本机可见")}",
                file.Visibility == FileVisibility.Public,
                selectedPublished.Contains(file.FileId)));
        }
        PublishedEmptyPanel.Visibility = files.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        PublishedScroll.Visibility = files.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        PublishedCountText.Text = files.Count.ToString();
        UpdatePublishedBatchBar();
    }

    private void RefreshDevices()
    {
        var devices = session.Devices;
        var signature = string.Join("|", devices.Select(device => $"{device.DeviceId}:{device.Name}:{device.Platform}:{device.Address}:{device.HttpPort}"));
        if (signature == devicesSignature) return;
        devicesSignature = signature;

        // 图标底统一樱花粉，Windows / Android 设备只通过图形区分。
        var blushTile = (Brush)FindResource("BlushSoftBrush");
        var blushText = (Brush)FindResource("BlushSoftTextBrush");
        deviceItems.Clear();
        foreach (var device in devices.OrderBy(d => d.Name, StringComparer.CurrentCultureIgnoreCase))
        {
            var windows = device.Platform == DevicePlatform.Windows;
            deviceItems.Add(new DeviceItem(
                device,
                device.Name,
                $"{(windows ? "Windows 电脑" : "Android 设备")} · 在线",
                windows ? "\uE7F4" : "\uE8EA",
                blushTile,
                blushText));
        }
        DevicesEmptyPanel.Visibility = devices.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        DevicesScroll.Visibility = devices.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        DevicesCountText.Text = devices.Count.ToString();
    }

    private void RefreshPublicChannel()
    {
        var local = session.PublishedFiles.Where(file => file.Visibility == FileVisibility.Public).ToList();
        var localUploads = httpHost.RelayHub.Files;
        var devices = session.Devices.OrderBy(d => d.Name, StringComparer.CurrentCultureIgnoreCase).ToList();
        var remote = devices
            .Where(device => remotePublicCache.ContainsKey(device.DeviceId))
            .SelectMany(device => remotePublicCache[device.DeviceId].Select(file => (Device: device, File: file)))
            .ToList();
        var signature = string.Join("|", local.Select(file => $"L:{file.FileId}:{file.Name}:{file.Size}")) + "#" +
                        string.Join("|", localUploads.Select(file => $"U:{file.FileId}:{file.Name}:{file.Size}")) + "#" +
                        string.Join("|", remote.Select(pair => $"R:{pair.Device.DeviceId}:{pair.File.FileId}:{pair.File.Name}:{pair.File.Size}"));
        if (signature == publicSignature) return;
        publicSignature = signature;

        publicItems.Clear();
        var keys = new HashSet<string>();
        foreach (var file in local)
        {
            var key = "L:" + file.FileId;
            keys.Add(key);
            publicItems.Add(new PublicItem(
                null,
                new RemoteFileDto { FileId = file.FileId, Name = file.Name, Size = file.Size },
                true,
                $"{FormatFileSize(file.Size)} · 本机 · 已公开到公共频道",
                "复制链接",
                selectedPublic.Contains(key)));
        }
        foreach (var upload in localUploads)
        {
            var key = "U:" + upload.FileId;
            keys.Add(key);
            publicItems.Add(new PublicItem(
                null,
                new RemoteFileDto { FileId = upload.FileId, Name = upload.Name, Size = upload.Size },
                true,
                $"{FormatFileSize(upload.Size)} · 本机 · 浏览器在线",
                "下载",
                selectedPublic.Contains(key),
                isBrowserRelay: true));
        }
        foreach (var (device, file) in remote)
        {
            var key = $"R:{device.DeviceId}:{file.FileId}";
            keys.Add(key);
            var platform = device.Platform == DevicePlatform.Windows ? "Windows" : "Android";
            publicItems.Add(new PublicItem(
                device,
                file,
                false,
                $"{FormatFileSize(file.Size)} · {device.Name} · {platform}",
                "下载",
                selectedPublic.Contains(key)));
        }
        selectedPublic.RemoveWhere(key => !keys.Contains(key));
        PublicEmptyPanel.Visibility = publicItems.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        PublicScroll.Visibility = publicItems.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        PublicCountText.Text = publicItems.Count.ToString();
        UpdatePublicBatchBar();
    }

    // ============================================================================================
    // Public channel polling
    // ============================================================================================

    private async Task RefreshRemotePublicAsync()
    {
        if (publicPollBusy || (discoveryPaused && !manualSearchTimer.IsEnabled)) return;
        var generation = discoveryGeneration;
        publicPollBusy = true;
        try
        {
            var devices = session.Devices;
            if (devices.Count == 0)
            {
                if (remotePublicCache.Count > 0)
                {
                    remotePublicCache.Clear();
                    RefreshPublicChannel();
                }
                return;
            }
            var tasks = devices.Select(async device => (device.DeviceId, Files: await TryFetchPublicFilesAsync(device))).ToArray();
            var results = await Task.WhenAll(tasks);
            if (generation != discoveryGeneration) return;
            var updated = new Dictionary<Guid, List<RemoteFileDto>>();
            foreach (var (deviceId, files) in results)
            {
                if (files is not null) updated[deviceId] = files;
            }
            remotePublicCache.Clear();
            foreach (var pair in updated) remotePublicCache[pair.Key] = pair.Value;
            if (Dispatcher.CheckAccess()) RefreshPublicChannel();
            else _ = Dispatcher.BeginInvoke(new Action(RefreshPublicChannel));
        }
        finally
        {
            publicPollBusy = false;
        }
    }

    private async Task<List<RemoteFileDto>?> TryFetchPublicFilesAsync(NearbyDevice device)
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromMilliseconds(2500));
            var url = $"http://{device.Address}:{device.HttpPort}/api/v1/public/files";
            var envelope = await httpClient.GetFromJsonAsync<RemoteFileEnvelope>(url, timeout.Token);
            return envelope?.Files ?? [];
        }
        catch (Exception exception) when (exception is HttpRequestException or TaskCanceledException or JsonException or NotSupportedException or OperationCanceledException)
        {
            return null;
        }
    }

    // ============================================================================================
    // Publishing, visibility, removal and copying links
    // ============================================================================================

    private void SelectFiles_Click(object sender, RoutedEventArgs e) => PickAndPublish(FileVisibility.Private);

    private void SelectPublicFiles_Click(object sender, RoutedEventArgs e) => PickAndPublish(FileVisibility.Public);

    private void PickAndPublish(FileVisibility visibility)
    {
        var dialog = new OpenFileDialog { Multiselect = true, Title = visibility == FileVisibility.Public ? "选择要公开到公共频道的文件" : "选择要发布的文件" };
        if (dialog.ShowDialog(this) == true) PublishPaths(dialog.FileNames, visibility);
    }

    private static bool HasInteractiveAncestor(object? source)
    {
        var element = source as DependencyObject;
        while (element is not null)
        {
            if (element is ButtonBase or CheckBox or ScrollBar or Thumb or RepeatButton or Hyperlink) return true;
            element = VisualTreeHelper.GetParent(element);
        }
        return false;
    }

    private void DropZoneBorder_Click(object sender, MouseButtonEventArgs e)
    {
        if (HasInteractiveAncestor(e.OriginalSource)) return;
        PickAndPublish(FileVisibility.Private);
    }

    private void PublishedPanel_Click(object sender, MouseButtonEventArgs e)
    {
        if (HasInteractiveAncestor(e.OriginalSource)) return;
        PickAndPublish(FileVisibility.Private);
    }

    private void PublicPanel_Click(object sender, MouseButtonEventArgs e)
    {
        if (HasInteractiveAncestor(e.OriginalSource)) return;
        PickAndPublish(FileVisibility.Public);
    }

    private async void NearbyPanel_Click(object sender, MouseButtonEventArgs e)
    {
        if (!discoveryPaused || switchingDiscovery || HasInteractiveAncestor(e.OriginalSource)) return;
        if (!manualSearchTimer.IsEnabled)
        {
            discoveryGeneration++;
            remotePublicCache.Clear();
            foreach (var device in session.Devices) session.RemoveDevice(device.DeviceId);
        }
        manualSearchTimer.Stop();
        manualSearchTimer.Start();
        UpdateStatusPill();
        ShowWaves(e.GetPosition(DevicesRippleLayer));
        try
        {
            await discovery.DiscoverOnceAsync();
        }
        catch (System.Net.Sockets.SocketException)
        {
            manualSearchTimer.Stop();
            StopWaves();
            UpdateStatusPill();
            ShowToast("无法查找设备，请检查网络或端口占用");
        }
    }

    private void StopWaves()
    {
        DevicesRippleLayer.Children.Clear();
    }

    private void ShowWaves(Point center)
    {
        StopWaves();
        var layer = DevicesRippleLayer;
        var x = Math.Max(center.X, layer.ActualWidth - center.X);
        var y = Math.Max(center.Y, layer.ActualHeight - center.Y);
        var diameter = 2 * Math.Sqrt(x * x + y * y);
        var duration = TimeSpan.FromSeconds(2.8);
        for (int i = 0; i < 3; i++)
        {
            var delay = TimeSpan.FromMilliseconds(i * 420);
            var ring = new System.Windows.Shapes.Ellipse
            {
                Width = diameter, Height = diameter, StrokeThickness = 2,
                RenderTransformOrigin = new Point(0.5, 0.5), Opacity = 0
            };
            ring.SetResourceReference(System.Windows.Shapes.Shape.StrokeProperty, "TextPrimaryBrush");
            Canvas.SetLeft(ring, center.X - diameter / 2);
            Canvas.SetTop(ring, center.Y - diameter / 2);
            var scale = new ScaleTransform(0, 0);
            ring.RenderTransform = scale;
            layer.Children.Add(ring);

            var spread = new DoubleAnimation(0.025, 1, duration)
            {
                BeginTime = delay,
                EasingFunction = new PowerEase { Power = 1.8, EasingMode = EasingMode.EaseOut }
            };
            scale.BeginAnimation(ScaleTransform.ScaleXProperty, spread);
            spread.To = 0.96;
            scale.BeginAnimation(ScaleTransform.ScaleYProperty, spread);

            var fade = new DoubleAnimationUsingKeyFrames { BeginTime = delay };
            fade.KeyFrames.Add(new LinearDoubleKeyFrame(0, TimeSpan.Zero));
            fade.KeyFrames.Add(new LinearDoubleKeyFrame(0.42 - i * 0.07, TimeSpan.FromMilliseconds(130)));
            fade.KeyFrames.Add(new LinearDoubleKeyFrame(0.18, TimeSpan.FromSeconds(1.1)));
            fade.KeyFrames.Add(new LinearDoubleKeyFrame(0, duration));
            fade.Completed += (_, _) => layer.Children.Remove(ring);
            ring.BeginAnimation(OpacityProperty, fade);
        }
    }

    private void Window_DragOver(object sender, DragEventArgs e)
    {
        e.Effects = e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private void Window_DragEnter(object sender, DragEventArgs e)
    {
        if (!e.Data.GetDataPresent(DataFormats.FileDrop)) return;
        DropZoneBorder.BorderBrush = (Brush)FindResource("AccentBrush");
        e.Handled = true;
    }

    private void Window_DragLeave(object sender, DragEventArgs e) => ResetDropZoneHighlight();

    private void Window_Drop(object sender, DragEventArgs e)
    {
        ResetDropZoneHighlight();
        if (e.Data.GetData(DataFormats.FileDrop) is string[] paths) PublishPaths(paths);
    }

    private void ResetDropZoneHighlight() => DropZoneBorder.BorderBrush = (Brush)FindResource("BorderSoftBrush");

    /// <summary>
    /// Handles --send "&lt;path&gt;" from the Explorer context menu and forwarded pipe messages.
    /// </summary>
    internal void HandleExternalArgs(string[] args)
    {
        if (args is null || args.Length == 0) return;
        if (args[0].Equals("--send", StringComparison.OrdinalIgnoreCase))
        {
            var paths = args.Skip(1).Where(p => !string.IsNullOrWhiteSpace(p)).ToArray();
            if (paths.Length > 0) PublishPaths(paths);
        }
    }

    private void PublishPaths(IEnumerable<string> paths, FileVisibility visibility = FileVisibility.Private)
    {
        var added = 0;
        string? firstError = null;
        foreach (var path in paths)
        {
            IEnumerable<string> files;
            try
            {
                files = File.Exists(path) ? [path] : Directory.EnumerateFiles(path, "*", SearchOption.AllDirectories);
            }
            catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
            {
                firstError ??= $"无法读取所选文件夹：{Path.GetFileName(path)}";
                continue;
            }
            foreach (var file in files)
            {
                try
                {
                    var info = new FileInfo(file);
                    session.Publish(new PublishedFile(Guid.NewGuid(), info.Name, info.Length, info.LastWriteTimeUtc, info.FullName, visibility));
                    added++;
                }
                catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
                {
                    firstError ??= $"无法发布文件：{Path.GetFileName(file)}";
                }
            }
        }
        if (added > 0)
        {
            TriggerPublicPoll();
            ShowToast(added == 1
                ? (visibility == FileVisibility.Public ? "已公开 1 个文件到公共频道" : "已发布 1 个文件")
                : (visibility == FileVisibility.Public ? $"已公开 {added} 个文件到公共频道" : $"已发布 {added} 个文件"));
        }
        else if (firstError is not null)
        {
            ShowToast(firstError);
        }
    }

    private void RemoveFile_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not PublishedItem item) return;
        session.Unpublish(item.FileId);
        ShowToast($"已移除「{item.Name}」，源文件保持不变");
    }

    private void VisibilityToggle_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton toggle || toggle.DataContext is not PublishedItem item) return;
        var makePublic = toggle.IsChecked == true;
        if (!session.SetVisibility(item.FileId, makePublic ? FileVisibility.Public : FileVisibility.Private)) return;
        ShowToast(makePublic ? $"「{item.Name}」已公开到公共频道" : $"「{item.Name}」已设为私有");
    }

    private void CopyLinkButton_Click(object sender, RoutedEventArgs e) => CopyBrowserLink(null);

    private void CopyLocalFileLink_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is PublishedItem item) CopyBrowserLink(item.FileId);
    }

    private void CopyBrowserLink(Guid? fileId)
    {
        var baseUrl = httpHost.BrowserUrl;
        if (string.IsNullOrWhiteSpace(baseUrl))
        {
            ShowToast("当前没有可用的局域网地址，无法复制访问链接");
            return;
        }
        var link = fileId is Guid id ? $"{baseUrl}?fileId={id}" : baseUrl;
        try
        {
            Clipboard.SetText(link);
            ShowToast(fileId is null ? "已复制浏览器访问链接，同一局域网设备可直接打开" : "已复制该文件的浏览器链接");
        }
        catch (Exception exception) when (exception is COMException or ExternalException)
        {
            ShowToast("复制失败，请稍后重试");
        }
    }

    // ============================================================================================
    // Nearby devices: files modal and offer picker
    // ============================================================================================

    private async void ViewDevice_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not DeviceItem item) return;
        await OpenDeviceFilesAsync(item.Device);
    }

    private async Task OpenDeviceFilesAsync(NearbyDevice device)
    {
        deviceFilesTarget = device;
        selectedDeviceFiles.Clear();
        deviceFiles.Clear();
        SelectAllDeviceFilesCheckBox.IsChecked = false;
        DeviceFilesTitle.Text = device.Name;
        var windows = device.Platform == DevicePlatform.Windows;
        DeviceFilesGlyph.Text = windows ? "\uE7F4" : "\uE8EA";
        DeviceFilesBadge.Background = (Brush)FindResource("BlushSoftBrush");
        DeviceFilesGlyph.Foreground = (Brush)FindResource("BlushSoftTextBrush");
        DeviceFilesLoadingText.Text = "正在获取文件列表…";
        DeviceFilesLoadingText.Foreground = (Brush)FindResource("TextSecondaryBrush");
        DeviceFilesLoadingText.Visibility = Visibility.Visible;
        DeviceFilesEmptyText.Visibility = Visibility.Collapsed;
        DeviceFilesScroll.Visibility = Visibility.Collapsed;
        ShowModal(ModalKind.DeviceFiles);
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(4));
            var url = $"http://{device.Address}:{device.HttpPort}/api/v1/files";
            var envelope = await httpClient.GetFromJsonAsync<RemoteFileEnvelope>(url, timeout.Token);
            if (currentModal != ModalKind.DeviceFiles || deviceFilesTarget?.DeviceId != device.DeviceId) return;
            var files = envelope?.Files ?? [];
            DeviceFilesLoadingText.Visibility = Visibility.Collapsed;
            if (files.Count == 0)
            {
                DeviceFilesEmptyText.Visibility = Visibility.Visible;
                return;
            }
            foreach (var file in files)
            {
                var sizeText = (file.IsPrivate ? "私有 · " : "") + FormatFileSize(file.Size);
                deviceFiles.Add(new DeviceFileItem(file, file.Name, sizeText, "\uE7C3", false));
            }
            DeviceFilesScroll.Visibility = Visibility.Visible;
        }
        catch (Exception exception) when (exception is HttpRequestException or TaskCanceledException or JsonException or OperationCanceledException or NotSupportedException)
        {
            if (currentModal != ModalKind.DeviceFiles || deviceFilesTarget?.DeviceId != device.DeviceId) return;
            DeviceFilesLoadingText.Text = "无法连接到对方设备，请确认设备仍在线";
            DeviceFilesLoadingText.Foreground = (Brush)FindResource("DangerTextBrush");
            DeviceFilesLoadingText.Visibility = Visibility.Visible;
        }
    }

    private void CloseDeviceFiles_Click(object sender, RoutedEventArgs e) => CloseModal();

    private async void DownloadDeviceFile_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not DeviceFileItem item || deviceFilesTarget is null) return;
        var device = deviceFilesTarget;
        CloseModal();
        if (item.File.IsPrivate)
        {
            await RequestPrivateDownloadAsync(device, item.File);
        }
        else
        {
            await DownloadRemoteFileAsync(device, item.File, publicEndpoint: false);
        }
    }

    /// <summary>Receiver-initiated private download: ask the source device, wait for approval, then download.</summary>
    private async Task RequestPrivateDownloadAsync(NearbyDevice device, RemoteFileDto file)
    {
        var requestId = Guid.NewGuid().ToString();
        try
        {
            using var startTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
            var payload = new
            {
                requestId,
                requesterDeviceId = discovery.DeviceId,
                requesterDeviceName = Environment.MachineName,
                fileId = file.FileId
            };
            using var response = await httpClient.PostAsJsonAsync(
                $"http://{device.Address}:{device.HttpPort}/api/v1/download-requests", payload, startTimeout.Token);
            if (!response.IsSuccessStatusCode)
            {
                ShowToast(await TryReadErrorMessageAsync(response) ?? "下载申请发送失败，对方可能已经离线");
                return;
            }
            ShowToast($"已向「{device.Name}」发送「{file.Name}」的下载申请，等待对方同意");
            var deadline = DateTimeOffset.UtcNow.AddSeconds(75);
            while (DateTimeOffset.UtcNow < deadline)
            {
                await Task.Delay(600);
                using var pollTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
                using var statusResponse = await httpClient.GetAsync(
                    $"http://{device.Address}:{device.HttpPort}/api/v1/download-requests/{Uri.EscapeDataString(requestId)}",
                    pollTimeout.Token);
                if (!statusResponse.IsSuccessStatusCode)
                {
                    if (statusResponse.StatusCode == System.Net.HttpStatusCode.NotFound)
                    {
                        ShowToast("下载申请已过期，对方未响应");
                        return;
                    }
                    ShowToast(await TryReadErrorMessageAsync(statusResponse) ?? "下载申请状态查询失败");
                    return;
                }
                using var document = JsonDocument.Parse(await statusResponse.Content.ReadAsStringAsync());
                var root = document.RootElement;
                var status = root.TryGetProperty("status", out var statusElement) ? statusElement.GetString() : null;
                if (status == "approved")
                {
                    var token = root.TryGetProperty("inviteToken", out var tokenElement) ? tokenElement.GetString() : null;
                    if (string.IsNullOrEmpty(token))
                    {
                        ShowToast("对方返回的授权无效");
                        return;
                    }
                    await DownloadRemoteFileAsync(device, file, publicEndpoint: false, inviteToken: token);
                    return;
                }
                if (status == "rejected")
                {
                    ShowToast($"「{device.Name}」拒绝了「{file.Name}」的下载申请");
                    return;
                }
                if (status == "expired")
                {
                    ShowToast("下载申请已过期，对方未响应");
                    return;
                }
            }
            ShowToast("下载申请已过期，对方未响应");
        }
        catch (Exception exception) when (exception is HttpRequestException or TaskCanceledException or OperationCanceledException or JsonException)
        {
            ShowToast("下载申请发送失败，对方可能已经离线");
        }
    }

    private void SendOffer_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not DeviceItem item) return;
        var files = session.PublishedFiles.ToList();
        if (files.Count == 0)
        {
            ShowToast("请先添加要发布的文件");
            return;
        }
        OpenOfferPicker(item.Device, [files[0].FileId]);
    }

    private void OpenOfferPicker(NearbyDevice device, IEnumerable<Guid> fileIds)
    {
        var files = session.PublishedFiles.Where(file => fileIds.Contains(file.FileId)).ToList();
        if (files.Count == 0)
        {
            ShowToast("请先添加要发布的文件");
            return;
        }
        offerPickerDevice = device;
        offerPickerFiles = session.PublishedFiles.ToList();
        selectedOfferFileIds = files.Select(file => file.FileId).ToHashSet();
        OfferPickerSubtitle.Text = $"选择要发送给「{device.Name}」的本机文件（可多选）。对方点击接收后才会开始传输。";
        RebuildOfferOptions();
        ShowModal(ModalKind.OfferPicker);
    }

    private void RebuildOfferOptions()
    {
        offerOptions.Clear();
        foreach (var file in offerPickerFiles)
        {
            offerOptions.Add(new OfferOptionItem(file, selectedOfferFileIds.Contains(file.FileId)));
        }
        SendOfferConfirmButton.IsEnabled = selectedOfferFileIds.Count > 0 && !sendingOffer;
    }

    private void OfferOption_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not OfferOptionItem item) return;
        if (!selectedOfferFileIds.Add(item.FileId)) selectedOfferFileIds.Remove(item.FileId);
        Dispatcher.BeginInvoke(new Action(RebuildOfferOptions));
    }

    private void CloseOfferPicker_Click(object sender, RoutedEventArgs e) => CloseModal();

    private async void ConfirmSendOffer_Click(object sender, RoutedEventArgs e)
    {
        if (sendingOffer || offerPickerDevice is null) return;
        var files = offerPickerFiles.Where(item => selectedOfferFileIds.Contains(item.FileId)).ToList();
        if (files.Count == 0) return;
        var device = offerPickerDevice;
        sendingOffer = true;
        SendOfferConfirmButton.IsEnabled = false;
        var sent = 0;
        string? lastError = null;
        try
        {
            foreach (var file in files)
            {
                var inviteToken = InviteCrypto.NewToken();
                var expiresAt = DateTimeOffset.UtcNow.AddSeconds(60);
                session.AddInvite(new FileInvite(inviteToken, file.FileId, device.Address, expiresAt));
                var payload = new
                {
                    offerId = Guid.NewGuid(),
                    sourceDeviceId = discovery.DeviceId,
                    sourceDeviceName = Environment.MachineName,
                    fileId = file.FileId,
                    fileName = file.Name,
                    fileSize = file.Size,
                    expiresAt,
                    sourceHttpPort = httpHost.Port,
                    inviteToken
                };
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
                using var response = await httpClient.PostAsJsonAsync($"http://{device.Address}:{device.HttpPort}/api/v1/offers", payload, timeout.Token);
                if (response.IsSuccessStatusCode)
                {
                    sent++;
                }
                else
                {
                    session.RemoveInvite(inviteToken);
                    lastError = await TryReadErrorMessageAsync(response) ?? "通知发送失败，对方可能已经离线";
                }
            }
            if (sent > 0)
            {
                CloseModal();
                ShowToast($"已向「{device.Name}」发送 {sent} 个接收通知，等待对方确认");
            }
            else
            {
                ShowToast(lastError ?? "通知发送失败，对方可能已经离线");
            }
        }
        catch (Exception exception) when (exception is HttpRequestException or TaskCanceledException or OperationCanceledException or IOException)
        {
            ShowToast(sent > 0 ? $"已发送 {sent} 个通知，其余发送失败" : "通知发送失败，对方可能已经离线");
        }
        finally
        {
            sendingOffer = false;
            if (currentModal == ModalKind.OfferPicker)
            {
                SendOfferConfirmButton.IsEnabled = selectedOfferFileIds.Count > 0;
            }
        }
    }

    private static async Task<string?> TryReadErrorMessageAsync(HttpResponseMessage response)
    {
        try
        {
            var body = await response.Content.ReadAsStringAsync();
            using var json = JsonDocument.Parse(body);
            return json.RootElement.GetProperty("error").GetProperty("message").GetString();
        }
        catch
        {
            return null;
        }
    }

    // ============================================================================================
    // Incoming offers
    // ============================================================================================

    private void Session_OfferReceived(object? sender, ReceiveOffer offer) =>
        Dispatcher.BeginInvoke(new Action(() =>
        {
            if (offer.ExpiresAt <= DateTimeOffset.UtcNow) return;
            offerQueue.Enqueue(offer);
            TryShowNextPrompt();
        }));

    private void Session_DownloadRequestReceived(object? sender, DownloadRequestRecord request) =>
        Dispatcher.BeginInvoke(new Action(() =>
        {
            if (request.ExpiresAt <= DateTimeOffset.UtcNow) return;
            downloadRequestQueue.Enqueue(request);
            TryShowNextPrompt();
        }));

    private void TryShowNextPrompt()
    {
        if (currentModal != ModalKind.None || WindowState == WindowState.Minimized) return;
        while (offerQueue.Count > 0)
        {
            var offer = offerQueue.Peek();
            if (offer.ExpiresAt <= DateTimeOffset.UtcNow)
            {
                offerQueue.Dequeue();
                continue;
            }
            currentOffer = offer;
            OfferSenderText.Text = $"{offer.SourceDeviceName} 想向你发送文件";
            OfferFileName.Text = offer.FileName;
            OfferFileSize.Text = FormatFileSize(offer.FileSize);
            ShowModal(ModalKind.Offer);
            return;
        }
        while (downloadRequestQueue.Count > 0)
        {
            var request = downloadRequestQueue.Peek();
            if (request.ExpiresAt <= DateTimeOffset.UtcNow || request.Status != "pending")
            {
                downloadRequestQueue.Dequeue();
                continue;
            }
            currentDownloadRequest = request;
            DownloadRequestRequesterText.Text = $"「{request.RequesterDeviceName}」申请下载你的私有文件";
            DownloadRequestFileName.Text = request.FileName;
            DownloadRequestFileSize.Text = FormatFileSize(request.FileSize);
            ShowModal(ModalKind.DownloadRequest);
            return;
        }
    }

    private void AcceptDownloadRequest_Click(object sender, RoutedEventArgs e)
    {
        var request = currentDownloadRequest;
        if (request is null) return;
        currentDownloadRequest = null;
        downloadRequestQueue.Dequeue();
        CloseModal();
        var approved = session.ApproveDownloadRequest(request.RequestId, DateTimeOffset.UtcNow);
        if (approved is null) ShowToast("文件已不可用，无法同意该申请");
        else ShowToast($"已同意「{request.RequesterDeviceName}」下载「{request.FileName}」");
    }

    private void RejectDownloadRequest_Click(object sender, RoutedEventArgs e)
    {
        var request = currentDownloadRequest;
        if (request is null) return;
        currentDownloadRequest = null;
        downloadRequestQueue.Dequeue();
        CloseModal();
        session.RejectDownloadRequest(request.RequestId, DateTimeOffset.UtcNow);
        ShowToast($"已拒绝「{request.RequesterDeviceName}」的下载申请");
    }

    private async void AcceptOffer_Click(object sender, RoutedEventArgs e)
    {
        var offer = currentOffer;
        if (offer is null) return;
        currentOffer = null;
        offerQueue.Dequeue();
        CloseModal();
        if (offer.SourceAddress is null || string.IsNullOrEmpty(offer.InviteToken))
        {
            ShowToast("邀请已失效，无法接收文件");
            return;
        }
        var device = new NearbyDevice(
            offer.SourceDeviceId,
            offer.SourceDeviceName,
            DevicePlatform.Windows,
            offer.SourceAddress,
            offer.SourceHttpPort ?? 45871,
            DateTimeOffset.UtcNow);
        await DownloadRemoteFileAsync(device, new RemoteFileDto { FileId = offer.FileId, Name = offer.FileName, Size = offer.FileSize }, publicEndpoint: false, inviteToken: offer.InviteToken);
    }

    private void RejectOffer_Click(object sender, RoutedEventArgs e)
    {
        if (currentOffer is null) return;
        currentOffer = null;
        offerQueue.Dequeue();
        CloseModal();
    }

    // ============================================================================================
    // Modal helpers
    // ============================================================================================

    private void ShowModal(ModalKind kind)
    {
        currentModal = kind;
        OfferPanel.Visibility = kind == ModalKind.Offer ? Visibility.Visible : Visibility.Collapsed;
        DownloadRequestPanel.Visibility = kind == ModalKind.DownloadRequest ? Visibility.Visible : Visibility.Collapsed;
        DeviceFilesPanel.Visibility = kind == ModalKind.DeviceFiles ? Visibility.Visible : Visibility.Collapsed;
        OfferPickerPanel.Visibility = kind == ModalKind.OfferPicker ? Visibility.Visible : Visibility.Collapsed;
        ModalLayer.Visibility = Visibility.Visible;
    }

    private void CloseModal()
    {
        if (currentModal == ModalKind.None) return;
        currentModal = ModalKind.None;
        ModalLayer.Visibility = Visibility.Collapsed;
        deviceFilesTarget = null;
        offerPickerDevice = null;
        offerPickerFiles = [];
        selectedOfferFileIds = [];
        OfferSenderText.Text = "";
        currentDownloadRequest = null;
        DownloadRequestRequesterText.Text = "";
        TryShowNextPrompt();
    }

    private void ModalScrim_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (currentModal is ModalKind.DeviceFiles or ModalKind.OfferPicker) CloseModal();
    }

    // ============================================================================================
    // Public channel actions & transfer
    // ============================================================================================

    private async void PublicItemAction_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not PublicItem item) return;
        if (item.IsBrowserRelay)
        {
            await DownloadLocalRelayFileAsync(item.File);
            return;
        }
        if (item.IsLocal)
        {
            CopyBrowserLink(item.File.FileId);
            return;
        }
        if (item.Device is null) return;
        await DownloadRemoteFileAsync(item.Device, item.File, publicEndpoint: true);
    }

    /// <summary>
    /// Saves a browser online-source file into Downloads/轻舟 as the user's own copy. Bytes are
    /// pulled on demand from the uploader's browser; no host-side source file exists.
    /// </summary>
    private async Task DownloadLocalRelayFileAsync(RemoteFileDto file)
    {
        downloadCts?.Cancel();
        downloadCts?.Dispose();
        var cts = new CancellationTokenSource();
        downloadCts = cts;
        BrowserRelayHub.ContentStream relay;
        try
        {
            relay = await httpHost.RelayHub.OpenStreamAsync(file.FileId, cts.Token);
        }
        catch (RelayException exception)
        {
            if (ReferenceEquals(downloadCts, cts)) { downloadCts = null; cts.Dispose(); }
            ShowToast(exception.Message);
            return;
        }
        catch (OperationCanceledException)
        {
            if (ReferenceEquals(downloadCts, cts)) { downloadCts = null; cts.Dispose(); }
            return;
        }
        await using (relay)
        {
            TransferIcon.Text = "\uE896";
            TransferStatusText.Text = "正在接收";
            TransferPeerText.Text = "· 来自 浏览器在线源";
            TransferFileText.Text = relay.FileName;
            var knownTotal = relay.ContentLength > 0;
            TransferProgressBar.Value = 0;
            TransferBytesText.Text = knownTotal ? $"0 B / {FormatFileSize(relay.ContentLength)}" : "已接收 0 B";
            TransferSpeedText.Text = "";
            TransferDock.Visibility = Visibility.Visible;
            var stopwatch = Stopwatch.StartNew();
            long lastUiMillis = -1000;
            double windowStartSeconds = 0;
            long windowStartBytes = 0;
            double speedBytesPerSecond = 0;
            var received = 0L;
            try
            {
                var partPath = await fileStore.CreatePartAsync(relay.FileName, cts.Token);
                try
                {
                    await using (var output = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None,
                        1024 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
                    {
                        var buffer = new byte[1024 * 1024];
                        while (true)
                        {
                            var read = await relay.ReadAsync(buffer.AsMemory(0, buffer.Length), cts.Token);
                            if (read == 0) break;
                            await output.WriteAsync(buffer.AsMemory(0, read), cts.Token);
                            received += read;
                            var seconds = stopwatch.Elapsed.TotalSeconds;
                            var nowMillis = stopwatch.ElapsedMilliseconds;
                            if (nowMillis - lastUiMillis >= 250)
                            {
                                if (seconds - windowStartSeconds >= 1.0)
                                {
                                    speedBytesPerSecond = Math.Max(0, (received - windowStartBytes) / (seconds - windowStartSeconds));
                                    windowStartBytes = received;
                                    windowStartSeconds = seconds;
                                }
                                else if (seconds >= 0.25 && speedBytesPerSecond <= 0)
                                {
                                    speedBytesPerSecond = received / seconds;
                                }
                                lastUiMillis = nowMillis;
                                UpdateTransferDock(received, knownTotal ? relay.ContentLength : null, speedBytesPerSecond);
                            }
                        }
                        await output.FlushAsync(cts.Token);
                    }
                }
                catch
                {
                    await fileStore.DeletePartAsync(partPath, CancellationToken.None);
                    throw;
                }
                var savedPath = await fileStore.CommitPartAsync(partPath, relay.FileName, CancellationToken.None);
                TransferDock.Visibility = Visibility.Collapsed;
                RefreshDownloadHistory();
                ShowToast($"已下载「{Path.GetFileName(savedPath)}」到 Downloads/轻舟");
            }
            catch (OperationCanceledException)
            {
                if (ReferenceEquals(downloadCts, cts))
                {
                    TransferDock.Visibility = Visibility.Collapsed;
                    ShowToast($"已取消「{relay.FileName}」的传输");
                }
            }
            catch (Exception exception) when (exception is IOException or UnauthorizedAccessException)
            {
                if (ReferenceEquals(downloadCts, cts))
                {
                    TransferDock.Visibility = Visibility.Collapsed;
                    ShowToast("下载失败，请检查存储空间");
                }
            }
            catch
            {
                if (ReferenceEquals(downloadCts, cts))
                {
                    TransferDock.Visibility = Visibility.Collapsed;
                    ShowToast("下载失败，请确认上传者页面仍保持打开");
                }
            }
            finally
            {
                if (ReferenceEquals(downloadCts, cts))
                {
                    downloadCts = null;
                    cts.Dispose();
                }
            }
        }
    }

    private async Task DownloadRemoteFileAsync(NearbyDevice device, RemoteFileDto file, bool publicEndpoint, string? inviteToken = null)
    {
        downloadCts?.Cancel();
        downloadCts?.Dispose();
        var cts = new CancellationTokenSource();
        downloadCts = cts;
        var url = publicEndpoint
            ? $"http://{device.Address}:{device.HttpPort}/api/v1/public/files/{file.FileId}/content"
            : $"http://{device.Address}:{device.HttpPort}/api/v1/files/{file.FileId}/content";
        var transfer = new StreamingTransferService(httpClient, fileStore);

        TransferIcon.Text = "\uE896";
        TransferStatusText.Text = "正在接收";
        TransferPeerText.Text = $"· 来自 {device.Name}";
        TransferFileText.Text = file.Name;
        var knownTotal = file.Size is > 0;
        TransferProgressBar.Value = 0;
        TransferBytesText.Text = knownTotal ? $"0 B / {FormatFileSize(file.Size)}" : "已接收 0 B";
        TransferSpeedText.Text = "";
        TransferDock.Visibility = Visibility.Visible;

        var stopwatch = Stopwatch.StartNew();
        long lastUiMillis = -1000;
        double windowStartSeconds = 0;
        long windowStartBytes = 0;
        double speedBytesPerSecond = 0;
        var completed = false;
        try
        {
            await foreach (var progress in transfer.DownloadAsync(new Uri(url), file.Name, cts.Token, inviteToken, file.FileId).WithCancellation(cts.Token))
            {
                var seconds = stopwatch.Elapsed.TotalSeconds;
                if (progress.IsCompleted)
                {
                    completed = true;
                    TransferDock.Visibility = Visibility.Collapsed;
                    ShowToast($"已保存「{file.Name}」到 Downloads/轻舟");
                    break;
                }
                var nowMillis = stopwatch.ElapsedMilliseconds;
                if (nowMillis - lastUiMillis < 250) continue; // UI progress is throttled to <= 4 updates/second
                if (seconds - windowStartSeconds >= 1.0)
                {
                    speedBytesPerSecond = Math.Max(0, (progress.BytesTransferred - windowStartBytes) / (seconds - windowStartSeconds));
                    windowStartBytes = progress.BytesTransferred;
                    windowStartSeconds = seconds;
                }
                else if (seconds >= 0.25 && speedBytesPerSecond <= 0)
                {
                    speedBytesPerSecond = progress.BytesTransferred / seconds;
                }
                lastUiMillis = nowMillis;
                UpdateTransferDock(progress.BytesTransferred, progress.TotalBytes ?? file.Size, speedBytesPerSecond);
            }
            if (!completed) TransferDock.Visibility = Visibility.Collapsed;
        }
        catch (OperationCanceledException)
        {
            if (ReferenceEquals(downloadCts, cts))
            {
                TransferDock.Visibility = Visibility.Collapsed;
                ShowToast($"已取消「{file.Name}」的传输");
            }
        }
        catch (Exception exception) when (exception is HttpRequestException or IOException or UnauthorizedAccessException or JsonException)
        {
            if (!ReferenceEquals(downloadCts, cts)) return;
            TransferDock.Visibility = Visibility.Collapsed;
            ShowToast(FriendlyTransferError(exception), () => DownloadRemoteFileAsync(device, file, publicEndpoint, inviteToken), TimeSpan.FromSeconds(6));
        }
        finally
        {
            if (ReferenceEquals(downloadCts, cts))
            {
                downloadCts = null;
                cts.Dispose();
            }
        }
    }

    private void UpdateTransferDock(long bytesTransferred, long? totalBytes, double bytesPerSecond)
    {
        if (totalBytes is > 0)
        {
            var percent = Math.Clamp(bytesTransferred * 100.0 / totalBytes.Value, 0, 100);
            TransferProgressBar.Value = percent;
            TransferBytesText.Text = $"{FormatFileSize(bytesTransferred)} / {FormatFileSize(totalBytes)}";
            TransferSpeedText.Text = bytesPerSecond > 0 ? $"{FormatFileSize((long)bytesPerSecond)}/s · {percent:0}%" : "";
        }
        else
        {
            TransferProgressBar.Value = 0;
            TransferBytesText.Text = $"已接收 {FormatFileSize(bytesTransferred)}";
            TransferSpeedText.Text = bytesPerSecond > 0 ? $"{FormatFileSize((long)bytesPerSecond)}/s" : "";
        }
    }

    private void CancelTransferButton_Click(object sender, RoutedEventArgs e) => downloadCts?.Cancel();

    private static string FriendlyTransferError(Exception exception) => exception switch
    {
        HttpRequestException { StatusCode: System.Net.HttpStatusCode.NotFound } => "文件不可用，请确认原文件仍存在",
        HttpRequestException { StatusCode: System.Net.HttpStatusCode.Forbidden } => "仅允许同一局域网设备访问",
        HttpRequestException { StatusCode: System.Net.HttpStatusCode.Conflict } => "对方正在传输其他文件，请稍后再试",
        HttpRequestException { StatusCode: System.Net.HttpStatusCode.ServiceUnavailable } => "对方服务暂不可用，请稍后重试",
        HttpRequestException => "无法连接到对方设备，请确认设备仍在线",
        UnauthorizedAccessException => "无法保存文件，请检查接收目录权限或存储空间",
        IOException => "连接中断，未完成文件已清理",
        JsonException => "对方响应异常，请稍后重试",
        _ => "传输失败，请稍后重试"
    };

    // ============================================================================================
    // Toast
    // ============================================================================================

    private void ShowToast(string message, Func<Task>? action = null, TimeSpan? duration = null)
    {
        ToastText.Text = message;
        toastAction = action;
        ToastActionButton.Visibility = action is null ? Visibility.Collapsed : Visibility.Visible;
        ToastPanel.Visibility = Visibility.Visible;
        toastTimer.Stop();
        toastTimer.Interval = duration ?? (action is null ? TimeSpan.FromSeconds(2.8) : TimeSpan.FromSeconds(6));
        toastTimer.Start();
    }

    private void HideToast()
    {
        toastTimer.Stop();
        ToastPanel.Visibility = Visibility.Collapsed;
        toastAction = null;
    }

    private async void ToastAction_Click(object sender, RoutedEventArgs e)
    {
        var action = toastAction;
        HideToast();
        if (action is not null) await action();
    }

    // ============================================================================================
    // Multi-selection and batch operations
    // ============================================================================================

    private void UpdatePublishedBatchBar()
    {
        var count = selectedPublished.Count;
        PublishedBatchBar.Visibility = count > 0 ? Visibility.Visible : Visibility.Collapsed;
        PublishedSelectionText.Text = $"已选 {count} 项";
        SelectAllPublishedCheckBox.IsChecked = publishedItems.Count > 0 && selectedPublished.Count == publishedItems.Count;
    }

    private void UpdatePublicBatchBar()
    {
        var count = selectedPublic.Count;
        PublicBatchBar.Visibility = count > 0 ? Visibility.Visible : Visibility.Collapsed;
        PublicSelectionText.Text = $"已选 {count} 项";
        SelectAllPublicCheckBox.IsChecked = publicItems.Count > 0 && selectedPublic.Count == publicItems.Count;
    }

    private void PublishedItemSelect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not CheckBox box || box.DataContext is not PublishedItem item) return;
        if (box.IsChecked == true) selectedPublished.Add(item.FileId);
        else selectedPublished.Remove(item.FileId);
        UpdatePublishedBatchBar();
    }

    private void SelectAllPublished_Click(object sender, RoutedEventArgs e)
    {
        if (SelectAllPublishedCheckBox.IsChecked == true)
            foreach (var item in publishedItems) selectedPublished.Add(item.FileId);
        else
            selectedPublished.Clear();
        ForceRefreshPublished();
    }

    private void ForceRefreshPublished()
    {
        publishedSignature = "";
        RefreshPublished();
    }

    private void BatchPublishPublic_Click(object sender, RoutedEventArgs e) => BatchSetVisibility(FileVisibility.Public);

    private void BatchPublishPrivate_Click(object sender, RoutedEventArgs e) => BatchSetVisibility(FileVisibility.Private);

    private void BatchSetVisibility(FileVisibility visibility)
    {
        var count = 0;
        foreach (var id in selectedPublished.ToArray())
        {
            if (session.SetVisibility(id, visibility)) count++;
        }
        selectedPublished.Clear();
        ForceRefreshPublished();
        publicSignature = "";
        RefreshPublicChannel();
        ShowToast($"已将 {count} 个文件{(visibility == FileVisibility.Public ? "公开到公共频道" : "设为私有")}");
    }

    private void BatchRemovePublished_Click(object sender, RoutedEventArgs e)
    {
        var count = 0;
        foreach (var id in selectedPublished.ToArray())
        {
            session.Unpublish(id);
            count++;
        }
        selectedPublished.Clear();
        ForceRefreshPublished();
        ShowToast($"已移除 {count} 个文件，源文件保持不变");
    }

    private void BatchSendOffer_Click(object sender, RoutedEventArgs e)
    {
        var devices = session.Devices;
        if (devices.Count == 0)
        {
            ShowToast("附近暂无可发送通知的设备");
            return;
        }
        var target = devices.OrderBy(d => d.Name, StringComparer.CurrentCultureIgnoreCase).First();
        OpenOfferPicker(target, selectedPublished);
    }

    private void PublicItemSelect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not CheckBox box || box.DataContext is not PublicItem item) return;
        var key = PublicKey(item);
        if (box.IsChecked == true) selectedPublic.Add(key);
        else selectedPublic.Remove(key);
        UpdatePublicBatchBar();
    }

    private void SelectAllPublic_Click(object sender, RoutedEventArgs e)
    {
        if (SelectAllPublicCheckBox.IsChecked == true)
            foreach (var item in publicItems) selectedPublic.Add(PublicKey(item));
        else
            selectedPublic.Clear();
        publicSignature = "";
        RefreshPublicChannel();
    }

    private static string PublicKey(PublicItem item) =>
        item.IsBrowserRelay ? "U:" + item.File.FileId
        : item.IsLocal ? "L:" + item.File.FileId
        : $"R:{item.Device!.DeviceId}:{item.File.FileId}";

    private async void BatchDownloadPublic_Click(object sender, RoutedEventArgs e)
    {
        var selected = publicItems.Where(item => selectedPublic.Contains(PublicKey(item))).ToList();
        var relays = selected.Where(item => item.IsBrowserRelay).Select(item => item.File).ToArray();
        var targets = selected
            .Where(item => !item.IsLocal && item.Device is not null)
            .Select(item => (Device: item.Device!, File: item.File))
            .ToArray();
        if (relays.Length == 0 && targets.Length == 0)
        {
            ShowToast("所选文件中没有可下载的文件");
            return;
        }
        selectedPublic.Clear();
        UpdatePublicBatchBar();
        foreach (var relay in relays)
        {
            await DownloadLocalRelayFileAsync(relay);
        }
        foreach (var (device, file) in targets)
        {
            await DownloadRemoteFileAsync(device, file, publicEndpoint: true);
        }
    }

    private void DeviceFileSelect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not CheckBox box || box.DataContext is not DeviceFileItem item) return;
        if (box.IsChecked == true) selectedDeviceFiles.Add(item.File.FileId);
        else selectedDeviceFiles.Remove(item.File.FileId);
        SelectAllDeviceFilesCheckBox.IsChecked = deviceFiles.Count > 0 && selectedDeviceFiles.Count == deviceFiles.Count;
    }

    private void SelectAllDeviceFiles_Click(object sender, RoutedEventArgs e)
    {
        var selectAll = SelectAllDeviceFilesCheckBox.IsChecked == true;
        foreach (var item in deviceFiles)
        {
            item.IsSelected = selectAll;
            if (selectAll) selectedDeviceFiles.Add(item.File.FileId);
            else selectedDeviceFiles.Remove(item.File.FileId);
        }
        DeviceFilesList.Items.Refresh();
    }

    private async void BatchDownloadDeviceFiles_Click(object sender, RoutedEventArgs e)
    {
        if (deviceFilesTarget is null) return;
        var device = deviceFilesTarget;
        var targets = deviceFiles
            .Where(item => selectedDeviceFiles.Contains(item.File.FileId))
            .Select(item => item.File)
            .ToArray();
        if (targets.Length == 0)
        {
            ShowToast("请先勾选要下载的文件");
            return;
        }
        CloseModal();
        foreach (var file in targets)
        {
            if (file.IsPrivate) await RequestPrivateDownloadAsync(device, file);
            else await DownloadRemoteFileAsync(device, file, publicEndpoint: false);
        }
    }

    // ============================================================================================
    // Settings: theme mode, custom background & opacity, about
    // ============================================================================================

    private void SettingsButton_Click(object sender, RoutedEventArgs e)
    {
        RefreshDownloadHistory();
        WriteLocations.ItemsSource = new[]
        {
            new WriteLocation("接收文件及临时 .part 文件", fileStore.ReceiveDirectory),
            new WriteLocation("外观设置 settings.json", SettingsStore.DirectoryPath),
            new WriteLocation("程序与安装版卸载文件", AppContext.BaseDirectory),
            new WriteLocation("安装版开始菜单快捷方式", Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "轻舟")),
            new WriteLocation("可选桌面快捷方式", Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory)),
            new WriteLocation("安装器临时解包目录", Path.GetTempPath()),
            new WriteLocation("单文件版运行库解包目录", Environment.GetEnvironmentVariable("DOTNET_BUNDLE_EXTRACT_BASE_DIR")
                ?? Path.Combine(Path.GetTempPath(), ".net"))
        };
        SettingsLayer.Visibility = Visibility.Visible;
    }

    private sealed record WriteLocation(string Purpose, string Path);

    private void SettingsPage_Click(object sender, RoutedEventArgs e)
    {
        var page = (string)((RadioButton)sender).Tag;
        AppearancePage.Visibility = page == "0" ? Visibility.Visible : Visibility.Collapsed;
        HistoryPage.Visibility = page == "1" ? Visibility.Visible : Visibility.Collapsed;
        SecurityPage.Visibility = page == "2" ? Visibility.Visible : Visibility.Collapsed;
        AboutPage.Visibility = page == "3" ? Visibility.Visible : Visibility.Collapsed;
        if (page == "1") RefreshDownloadHistory();
    }

    private void OpenDirectory_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Hyperlink { DataContext: WriteLocation location }) return;
        var path = location.Path;
        if (!Directory.Exists(path))
        {
            ShowToast("目录尚未创建或当前不可访问");
            return;
        }
        try
        {
            Process.Start(new ProcessStartInfo(path) { UseShellExecute = true });
        }
        catch (System.ComponentModel.Win32Exception)
        {
            ShowToast("无法打开该目录");
        }
    }

    private void TopmostButton_Click(object sender, RoutedEventArgs e)
    {
        Topmost = TopmostButton.IsChecked == true;
        TopmostButton.ToolTip = Topmost ? "取消置顶" : "窗口置顶";
    }

    private void CloseSettings_Click(object sender, RoutedEventArgs e) => SettingsLayer.Visibility = Visibility.Collapsed;

    private void SettingsScrim_MouseLeftButtonDown(object sender, MouseButtonEventArgs e) =>
        SettingsLayer.Visibility = Visibility.Collapsed;

    private void RefreshDownloadHistory()
    {
        downloadHistoryItems.Clear();
        var files = fileStore.ListCompletedDownloads();
        foreach (var file in files)
        {
            downloadHistoryItems.Add(new DownloadHistoryItem(
                file.Name,
                $"{FormatFileSize(file.Length)} · {file.LastWriteTime:MM-dd HH:mm}",
                file.FullName));
        }
        DownloadHistoryCountText.Text = $"{files.Count} 个文件";
        DownloadHistoryEmptyPanel.Visibility = files.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        DownloadHistoryScroll.Visibility = files.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
    }

    private void DownloadHistoryItem_Click(object sender, MouseButtonEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is not DownloadHistoryItem item) return;
        try
        {
            if (File.Exists(item.FullPath))
            {
                Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{item.FullPath}\"") { UseShellExecute = true });
            }
            else if (Directory.Exists(fileStore.ReceiveDirectory))
            {
                Process.Start(new ProcessStartInfo(fileStore.ReceiveDirectory) { UseShellExecute = true });
            }
            else
            {
                ShowToast("文件已不存在，无法打开所在位置");
            }
        }
        catch
        {
            ShowToast("无法打开文件所在位置");
        }
    }

    private void AppearanceMode_Click(object sender, RoutedEventArgs e)
    {
        var mode = sender == ThemeDarkButton ? AppearanceMode.Dark
            : sender == ThemeLightButton ? AppearanceMode.Light : AppearanceMode.System;
        settings.Theme = mode;
        SettingsStore.Save(settings);
        App.ApplyTheme(mode);
        ApplySettingsToUi();
        publishedSignature = devicesSignature = publicSignature = "";
        RefreshAll();
        publicSignature = "";
        RefreshPublicChannel();
    }

    private void ChooseBackground_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog
        {
            Title = "选择自定义背景图片",
            Filter = "图片文件|*.png;*.jpg;*.jpeg;*.webp;*.bmp|所有文件|*.*"
        };
        if (dialog.ShowDialog(this) != true) return;
        settings.BackgroundImagePath = dialog.FileName;
        SettingsStore.Save(settings);
        ApplyBackground();
    }

    private void ResetBackground_Click(object sender, RoutedEventArgs e)
    {
        settings.BackgroundImagePath = null;
        settings.BackgroundOpacity = 0.35;
        SettingsStore.Save(settings);
        ApplySettingsToUi();
    }

    private void BackgroundOpacitySlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (BackgroundOpacityText is null) return;
        var percent = (int)Math.Round(BackgroundOpacitySlider.Value);
        BackgroundOpacityText.Text = $"{percent}%";
        settings.BackgroundOpacity = percent / 100.0;
        CustomBackgroundImage.Opacity = settings.BackgroundOpacity;
        ApplyAppearanceEffects();
        if (IsLoaded) SettingsStore.Save(settings);
    }

    private void ApplyAppearanceEffects()
    {
        App.ApplyOpacity(settings.BackgroundOpacity);
        AppearanceEffects.ApplyGlow(this, settings.BackgroundOpacity);
    }

    private void AboutLink_RequestNavigate(object sender, System.Windows.Navigation.RequestNavigateEventArgs e)
    {
        try
        {
            System.Diagnostics.Process.Start(new ProcessStartInfo(e.Uri.AbsoluteUri) { UseShellExecute = true });
        }
        catch
        {
            ShowToast("无法打开浏览器，请手动访问 https://notos.space");
        }
        e.Handled = true;
    }

    private void WindowRootBorder_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        var radius = WindowState == WindowState.Maximized ? 0 : 18;
        BackgroundClipBorder.Clip = new RectangleGeometry(
            new Rect(0, 0, Math.Max(0, e.NewSize.Width - 2), Math.Max(0, e.NewSize.Height - 2)), radius, radius);
    }

    private void ApplySettingsToUi()
    {
        ThemeSystemButton.IsChecked = settings.Theme == AppearanceMode.System;
        ThemeLightButton.IsChecked = settings.Theme == AppearanceMode.Light;
        ThemeDarkButton.IsChecked = settings.Theme == AppearanceMode.Dark;
        BackgroundOpacitySlider.Value = Math.Clamp(settings.BackgroundOpacity * 100, 0, 100);
        BackgroundOpacityText.Text = $"{(int)Math.Round(BackgroundOpacitySlider.Value)}%";
        ApplyBackground();
        ApplyAppearanceEffects();
    }

    private void ApplyBackground()
    {
        var path = settings.BackgroundImagePath;
        DefaultPreview.Visibility = Visibility.Visible;
        BackgroundPathText.Text = "未设置自定义背景";
        if (string.IsNullOrWhiteSpace(path) || !File.Exists(path))
        {
            CustomBackgroundImage.Source = null;
            return;
        }
        try
        {
            var image = new System.Windows.Media.Imaging.BitmapImage();
            image.BeginInit();
            image.UriSource = new Uri(path, UriKind.Absolute);
            image.CacheOption = System.Windows.Media.Imaging.BitmapCacheOption.OnLoad;
            image.EndInit();
            image.Freeze();
            CustomBackgroundImage.Source = image;
            DefaultPreview.Visibility = Visibility.Collapsed;
            BackgroundPathText.Text = Path.GetFileName(path);
            CustomBackgroundImage.Opacity = settings.BackgroundOpacity;
        }
        catch
        {
            CustomBackgroundImage.Source = null;
        }
    }

    // ============================================================================================
    // Formatting helpers and bound item models
    // ============================================================================================

    private static string FormatFileSize(long? size)
    {
        if (size is not long bytes || bytes < 0) return "大小未知";
        if (bytes < 1024) return $"{bytes} B";
        var kb = bytes / 1024.0;
        if (kb < 1024) return $"{kb:0.0} KB";
        var mb = kb / 1024.0;
        if (mb < 1024) return $"{mb:0.0} MB";
        return $"{mb / 1024.0:0.00} GB";
    }

    public sealed class PublishedItem
    {
        public PublishedItem(Guid fileId, string name, string metaText, bool isPublic, bool isSelected)
        {
            FileId = fileId;
            Name = name;
            MetaText = metaText;
            IsPublic = isPublic;
            IsSelected = isSelected;
        }

        public Guid FileId { get; }
        public string Name { get; }
        public string MetaText { get; }
        public string Glyph => "\uE7C3";
        public bool IsPublic { get; }
        public bool IsSelected { get; }
        public Visibility CopyLinkVisibility => IsPublic ? Visibility.Visible : Visibility.Collapsed;
    }

    public sealed class DeviceItem
    {
        public DeviceItem(NearbyDevice device, string name, string metaText, string glyph, Brush tileBrush, Brush glyphBrush)
        {
            Device = device;
            Name = name;
            MetaText = metaText;
            Glyph = glyph;
            TileBrush = tileBrush;
            GlyphBrush = glyphBrush;
        }

        public NearbyDevice Device { get; }
        public string Name { get; }
        public string MetaText { get; }
        public string Glyph { get; }
        public Brush TileBrush { get; }
        public Brush GlyphBrush { get; }
    }

    public sealed class PublicItem
    {
        public PublicItem(NearbyDevice? Device, RemoteFileDto File, bool IsLocal, string MetaText, string ActionText,
            bool isSelected, bool isBrowserRelay = false)
        {
            this.Device = Device;
            this.File = File;
            this.IsLocal = IsLocal;
            this.MetaText = MetaText;
            this.ActionText = ActionText;
            IsSelected = isSelected;
            IsBrowserRelay = isBrowserRelay;
        }

        public NearbyDevice? Device { get; }
        public RemoteFileDto File { get; }
        public bool IsLocal { get; }
        public bool IsBrowserRelay { get; }
        public string Name => File.Name;
        public string MetaText { get; }
        public string Glyph => "\uE7C3";
        public string ActionText { get; }
        public bool IsSelected { get; }
    }

    public sealed class DeviceFileItem
    {
        public DeviceFileItem(RemoteFileDto file, string name, string sizeText, string glyph, bool isSelected)
        {
            File = file;
            Name = name;
            SizeText = sizeText;
            Glyph = glyph;
            IsSelected = isSelected;
        }

        public RemoteFileDto File { get; }
        public string Name { get; }
        public string SizeText { get; }
        public string Glyph { get; }
        public bool IsSelected { get; set; }
        public string ActionText => File.IsPrivate ? "申请下载" : "下载";
    }

    public sealed class OfferOptionItem
    {
        public OfferOptionItem(PublishedFile file, bool isSelected)
        {
            File = file;
            IsSelected = isSelected;
        }

        public PublishedFile File { get; }
        public bool IsSelected { get; }
        public Guid FileId => File.FileId;
        public string Name => File.Name;
        public string SizeText => FormatFileSize(File.Size);
        public string Glyph => "\uE7C3";
    }

    public sealed class DownloadHistoryItem
    {
        public DownloadHistoryItem(string name, string metaText, string fullPath)
        {
            Name = name;
            MetaText = metaText;
            FullPath = fullPath;
        }

        public string Name { get; }
        public string MetaText { get; }
        public string FullPath { get; }
    }

    private sealed class RemoteFileEnvelope { [JsonPropertyName("files")] public List<RemoteFileDto> Files { get; set; } = []; }

    public sealed class RemoteFileDto
    {
        [JsonPropertyName("fileId")] public Guid FileId { get; set; }
        [JsonPropertyName("name")] public string Name { get; set; } = "";
        [JsonPropertyName("size")] public long? Size { get; set; }
        [JsonPropertyName("visibility")] public string? Visibility { get; set; }
        [JsonIgnore] public bool IsPrivate => string.Equals(Visibility, "private", StringComparison.OrdinalIgnoreCase);
    }
}