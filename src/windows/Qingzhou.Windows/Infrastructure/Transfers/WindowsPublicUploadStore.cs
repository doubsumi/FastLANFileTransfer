using System.IO;

namespace Qingzhou.Windows.Infrastructure.Transfers;

/// <summary>
/// Stores browser-uploaded public-channel files in app data, outside the user's Downloads
/// directory and the published list. The folder is wiped on start and exit because the public
/// channel is memory-only; uninstall removes it with %APPDATA%\Qingzhou.
/// </summary>
public sealed class WindowsPublicUploadStore
{
    private readonly object gate = new();
    private readonly string root;

    public WindowsPublicUploadStore(string? root = null)
    {
        this.root = root ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Qingzhou", "public-uploads");
    }

    public string Root => root;

    public string CreatePartPath()
    {
        Directory.CreateDirectory(root);
        return Path.Combine(root, $".lanxfer-{Guid.NewGuid():N}.part");
    }

    public string CommitPart(string partPath, string desiredName)
    {
        lock (gate)
        {
            Directory.CreateDirectory(root);
            var safeName = WindowsFileStore.SanitizeName(desiredName);
            var stem = Path.GetFileNameWithoutExtension(safeName);
            var extension = Path.GetExtension(safeName);
            var candidate = safeName;
            var suffix = 1;
            while (File.Exists(Path.Combine(root, candidate)))
            {
                candidate = $"{stem} ({suffix++}){extension}";
            }
            var destination = Path.Combine(root, candidate);
            File.Move(partPath, destination);
            return destination;
        }
    }

    public void DeletePart(string partPath)
    {
        try
        {
            if (File.Exists(partPath)) File.Delete(partPath);
        }
        catch
        {
            // Best-effort cleanup of a single unfinished payload.
        }
    }

    public void Clear()
    {
        lock (gate)
        {
            if (!Directory.Exists(root)) return;
            foreach (var file in Directory.EnumerateFiles(root))
            {
                try { File.Delete(file); } catch { /* best-effort cleanup */ }
            }
            try
            {
                if (!Directory.EnumerateFileSystemEntries(root).Any()) Directory.Delete(root);
            }
            catch
            {
                // Keep the folder if it is busy; it will be cleared next start.
            }
        }
    }
}
