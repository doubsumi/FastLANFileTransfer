using System.IO;
using System.Text;
using System.Text.RegularExpressions;
using Qingzhou.Windows.Domain.Contracts;

namespace Qingzhou.Windows.Infrastructure.Transfers;

public sealed class WindowsFileStore : IFileStore
{
    private static readonly Regex PartName = new(@"^\.lanxfer-[0-9a-fA-F-]+\.part$", RegexOptions.Compiled);
    private const string FallbackName = "未命名文件";
    private const int MaxNameLength = 180;
    private readonly string receiveDirectory;

    public WindowsFileStore(string? receiveDirectory = null)
    {
        this.receiveDirectory = receiveDirectory ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "轻舟");
    }

    public string ReceiveDirectory => receiveDirectory;

    /// <summary>
    /// Lists completed downloads (newest first), excluding in-flight .part files.
    /// </summary>
    public IReadOnlyList<FileInfo> ListCompletedDownloads()
    {
        if (!Directory.Exists(receiveDirectory)) return Array.Empty<FileInfo>();
        return Directory.EnumerateFiles(receiveDirectory)
            .Where(path => !PartName.IsMatch(Path.GetFileName(path)))
            .Select(path => new FileInfo(path))
            .OrderByDescending(info => info.LastWriteTimeUtc)
            .ToList();
    }

    /// <summary>
    /// Normalizes an untrusted display name: keeps only the last path component, replaces illegal
    /// and control characters, removes trailing dots/spaces and never allows internal part names.
    /// </summary>
    public static string SanitizeName(string? rawName)
    {
        var text = rawName ?? string.Empty;
        var slash = text.LastIndexOfAny(['/', '\\']);
        if (slash >= 0) text = text[(slash + 1)..];
        var builder = new StringBuilder(Math.Min(text.Length, MaxNameLength));
        foreach (var ch in text)
        {
            if (ch < 0x20 || ch == 0x7F) builder.Append(' ');
            else if (ch is ':' or '*' or '?' or '"' or '<' or '>' or '|') builder.Append('_');
            else builder.Append(ch);
        }
        var cleaned = builder.ToString().Trim().TrimEnd('.', ' ');
        if (cleaned.Length == 0 || cleaned is "." or ".." || PartName.IsMatch(cleaned)) cleaned = FallbackName;
        if (cleaned.Length > MaxNameLength)
        {
            var dot = cleaned.LastIndexOf('.');
            var hasExtension = dot > 0 && dot < cleaned.Length - 1 && cleaned.Length - dot <= 16;
            var extension = hasExtension ? cleaned[dot..] : string.Empty;
            var stemBudget = Math.Max(1, MaxNameLength - extension.Length);
            var stem = hasExtension ? cleaned[..dot] : cleaned;
            cleaned = stem[..Math.Min(stem.Length, stemBudget)].TrimEnd('.', ' ') + extension;
        }
        return cleaned;
    }

    public Task<string> CreatePartAsync(string fileName, CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();
        Directory.CreateDirectory(receiveDirectory);
        var partPath = Path.Combine(receiveDirectory, $".lanxfer-{Guid.NewGuid():N}.part");
        return Task.FromResult(partPath);
    }

    public Task<string> CommitPartAsync(string partPath, string finalName, CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();
        var safeName = SanitizeName(finalName);
        var destination = Path.Combine(receiveDirectory, safeName);
        var stem = Path.GetFileNameWithoutExtension(safeName);
        var extension = Path.GetExtension(safeName);
        var suffix = 1;
        while (File.Exists(destination))
        {
            destination = Path.Combine(receiveDirectory, $"{stem} ({suffix++}){extension}");
        }
        File.Move(partPath, destination);
        return Task.FromResult(destination);
    }

    public Task DeletePartAsync(string partPath, CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();
        if (File.Exists(partPath)) File.Delete(partPath);
        return Task.CompletedTask;
    }

    public void CleanupOrphanedParts()
    {
        if (!Directory.Exists(receiveDirectory)) return;
        foreach (var path in Directory.EnumerateFiles(receiveDirectory))
        {
            if (PartName.IsMatch(Path.GetFileName(path))) File.Delete(path);
        }
    }
}
