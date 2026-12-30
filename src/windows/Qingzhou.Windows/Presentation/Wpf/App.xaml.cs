using Microsoft.Win32;
using Qingzhou.Windows.Application;
using Qingzhou.Windows.Infrastructure.Networking;
using Qingzhou.Windows.Infrastructure.Transfers;
using Qingzhou.Windows.Presentation.Wpf.Settings;
using System.IO;
using System.Windows;

namespace Qingzhou.Windows.Presentation.Wpf;

public partial class App : System.Windows.Application
{
    private SessionState? session;
    private UdpDiscoveryService? discovery;
    private LocalHttpHost? httpHost;
    private SingleInstance? singleInstance;

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        var settings = SettingsStore.Load();
        CurrentOpacity = settings.BackgroundOpacity;
        singleInstance = SingleInstance.TryAcquire(e.Args);
        if (singleInstance is null)
        {
            Shutdown();
            return;
        }

        ApplyTheme(settings.Theme);

        session = new SessionState();
        discovery = new UdpDiscoveryService(45871);
        new WindowsFileStore().CleanupOrphanedParts();
        // Upgrade migration: old versions saved browser uploads under this directory. New versions
        // keep browser online sources only in memory and relay them, so delete any leftovers once.
        try
        {
            var legacyPublicUploads = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Qingzhou", "public-uploads");
            if (Directory.Exists(legacyPublicUploads)) Directory.Delete(legacyPublicUploads, true);
        }
        catch
        {
            // Best-effort cleanup of legacy temporary uploads.
        }
        httpHost = new LocalHttpHost(45871, session, discovery.DeviceId, Environment.MachineName);
        await httpHost.StartAsync(CancellationToken.None);
        await discovery.StartAsync(CancellationToken.None);
        var window = new MainWindow(session, discovery, httpHost);
        MainWindow = window;
        singleInstance.MessageReceived += args => window.Dispatcher.BeginInvoke(new Action(() =>
        {
            if (window.WindowState == WindowState.Minimized) window.WindowState = WindowState.Normal;
            window.Activate();
            window.HandleExternalArgs(args);
        }));
        window.Show();
        window.HandleExternalArgs(e.Args);
    }

    public static AppearanceMode CurrentTheme { get; private set; } = AppearanceMode.System;
    public static double CurrentOpacity { get; set; } = 0.35;

    private static ResourceDictionary? themePalette;

    public static void ApplyTheme(AppearanceMode mode)
    {
        CurrentTheme = mode;
        bool dark;
        if (mode == AppearanceMode.Dark) dark = true;
        else if (mode == AppearanceMode.Light) dark = false;
        else
        {
            var forced = Environment.GetEnvironmentVariable("QINGZHOU_THEME");
            if (!string.IsNullOrWhiteSpace(forced))
            {
                dark = string.Equals(forced, "dark", StringComparison.OrdinalIgnoreCase);
            }
            else
            {
                dark = false;
                try
                {
                    var value = Registry.GetValue(
                        @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
                        "AppsUseLightTheme", 1);
                    dark = value is int light && light == 0;
                }
                catch
                {
                    // Fall back to the light theme when the registry is unavailable.
                }
            }
        }
        if (Current is not App app || app.Resources.MergedDictionaries.Count == 0) return;
        var source = dark
            ? "pack://application:,,,/Presentation/Wpf/Themes/Dark.xaml"
            : "pack://application:,,,/Presentation/Wpf/Themes/Light.xaml";
        themePalette = new ResourceDictionary { Source = new Uri(source, UriKind.Absolute) };
        ApplyOpacity(CurrentOpacity);
    }

    public static void ApplyOpacity(double opacity)
    {
        CurrentOpacity = opacity;
        if (Current is not App app || themePalette is null) return;
        var palette = new ResourceDictionary();
        foreach (var key in themePalette.Keys)
            palette[key] = themePalette[key];
        AppearanceEffects.ScaleDictionary(palette, opacity);
        app.Resources.MergedDictionaries[0] = palette;
    }

    protected override async void OnExit(ExitEventArgs e)
    {
        singleInstance?.Dispose();
        if (discovery is not null) await discovery.DisposeAsync();
        if (httpHost is not null) await httpHost.DisposeAsync();
        base.OnExit(e);
    }
}
