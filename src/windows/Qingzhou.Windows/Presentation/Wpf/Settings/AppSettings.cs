using System.IO;
using System.Text.Json;

namespace Qingzhou.Windows.Presentation.Wpf.Settings;

public enum AppearanceMode
{
    System = 0,
    Light = 1,
    Dark = 2
}

public sealed class AppSettings
{
    public AppearanceMode Theme { get; set; } = AppearanceMode.System;
    public string? BackgroundImagePath { get; set; }
    public double BackgroundOpacity { get; set; } = 0.35;
}

/// <summary>
/// Stores only appearance preferences (no transfer or session state) in a small local JSON file.
/// </summary>
public static class SettingsStore
{
    public static readonly string DirectoryPath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Qingzhou");
    private static readonly string FilePath = Path.Combine(DirectoryPath, "settings.json");
    private static readonly JsonSerializerOptions JsonOptions = new() { WriteIndented = true };

    public static AppSettings Load()
    {
        try
        {
            if (!File.Exists(FilePath)) return new AppSettings();
            using var stream = File.OpenRead(FilePath);
            var loaded = JsonSerializer.Deserialize<AppSettings>(stream);
            if (loaded is null) return new AppSettings();
            loaded.BackgroundOpacity = Math.Clamp(loaded.BackgroundOpacity, 0.0, 1.0);
            return loaded;
        }
        catch
        {
            return new AppSettings();
        }
    }

    public static void Save(AppSettings settings)
    {
        try
        {
            Directory.CreateDirectory(DirectoryPath);
            using var stream = File.Create(FilePath);
            JsonSerializer.Serialize(stream, settings, JsonOptions);
        }
        catch
        {
            // Appearance preferences are best-effort; never block the UI on a settings write.
        }
    }
}
