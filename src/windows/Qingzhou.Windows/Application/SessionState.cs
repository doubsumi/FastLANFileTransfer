using Qingzhou.Windows.Domain.Contracts;
using Qingzhou.Windows.Infrastructure.Transfers;

namespace Qingzhou.Windows.Application;

public sealed class SessionState
{
    private readonly object gate = new();
    private readonly List<PublishedFile> publishedFiles = [];
    private readonly Dictionary<Guid, NearbyDevice> devices = [];
    private readonly Dictionary<string, FileInvite> invites = new(StringComparer.Ordinal);
    private readonly Dictionary<string, DownloadRequestRecord> downloadRequests = new(StringComparer.Ordinal);
    public event EventHandler? Changed;
    public event EventHandler<ReceiveOffer>? OfferReceived;
    public event EventHandler<DownloadRequestRecord>? DownloadRequestReceived;
    public IReadOnlyList<PublishedFile> PublishedFiles { get { lock (gate) return publishedFiles.ToArray(); } }
    public IReadOnlyList<NearbyDevice> Devices { get { lock (gate) return devices.Values.ToArray(); } }
    public PublishedFile? FindFile(Guid fileId) { lock (gate) return publishedFiles.FirstOrDefault(x => x.FileId == fileId); }
    public void Publish(PublishedFile file) { lock (gate) publishedFiles.Add(file); Changed?.Invoke(this, EventArgs.Empty); }
    public void Unpublish(Guid fileId) { lock (gate) publishedFiles.RemoveAll(x => x.FileId == fileId); Changed?.Invoke(this, EventArgs.Empty); }
    public bool SetVisibility(Guid fileId, FileVisibility visibility)
    {
        bool changed;
        lock (gate)
        {
            var index = publishedFiles.FindIndex(x => x.FileId == fileId);
            if (index < 0) return false;
            changed = publishedFiles[index].Visibility != visibility;
            if (changed) publishedFiles[index] = publishedFiles[index] with { Visibility = visibility };
        }
        if (changed) Changed?.Invoke(this, EventArgs.Empty);
        return true;
    }
    public void UpsertDevice(NearbyDevice device) { lock (gate) devices[device.DeviceId] = device; Changed?.Invoke(this, EventArgs.Empty); }
    public void RemoveDevice(Guid deviceId) { lock (gate) devices.Remove(deviceId); Changed?.Invoke(this, EventArgs.Empty); }
    public void ReceiveOffer(ReceiveOffer offer) => OfferReceived?.Invoke(this, offer);

    public void AddInvite(FileInvite invite)
    {
        lock (gate)
        {
            PruneInvitesLocked(DateTimeOffset.UtcNow);
            invites[invite.Token] = invite;
        }
    }

    public void RemoveInvite(string token)
    {
        lock (gate) invites.Remove(token);
    }

    public bool TryValidateInvite(string token, Guid fileId, string remoteAddress, DateTimeOffset now)
    {
        lock (gate)
        {
            PruneInvitesLocked(now);
            return invites.TryGetValue(token, out var invite) &&
                   invite.FileId == fileId &&
                   string.Equals(invite.TargetAddress, remoteAddress, StringComparison.OrdinalIgnoreCase);
        }
    }

    public (DownloadRequestRecord? Record, string? ErrorCode) CreateDownloadRequest(
        string requestId,
        string requesterDeviceId,
        string requesterDeviceName,
        Guid fileId,
        string requesterAddress,
        DateTimeOffset now,
        TimeSpan ttl)
    {
        DownloadRequestRecord? created;
        lock (gate)
        {
            PruneDownloadRequestsLocked(now);
            if (downloadRequests.ContainsKey(requestId)) return (null, "DUPLICATE_REQUEST");
            if (downloadRequests.Values.Count(record => record.Status == "pending") >= 16)
            {
                return (null, "SERVICE_UNAVAILABLE");
            }
            var file = publishedFiles.FirstOrDefault(item => item.FileId == fileId);
            if (file is null) return (null, "FILE_NOT_FOUND");
            created = new DownloadRequestRecord(
                requestId,
                requesterDeviceId,
                requesterDeviceName,
                fileId,
                file.Name,
                file.Size,
                requesterAddress,
                now,
                now.Add(ttl),
                "pending");
            downloadRequests[requestId] = created;
            if (downloadRequests.Count > 512)
            {
                var excess = downloadRequests.Count - 512;
                var removable = downloadRequests
                    .Where(pair => pair.Value.Status != "pending")
                    .Select(pair => pair.Key)
                    .Take(excess)
                    .ToArray();
                foreach (var key in removable) downloadRequests.Remove(key);
            }
        }
        DownloadRequestReceived?.Invoke(this, created);
        return (created, null);
    }

    public DownloadRequestRecord? GetDownloadRequest(string requestId, string requesterAddress, DateTimeOffset now)
    {
        lock (gate)
        {
            PruneDownloadRequestsLocked(now);
            return downloadRequests.TryGetValue(requestId, out var record) &&
                   string.Equals(record.RequesterAddress, requesterAddress, StringComparison.OrdinalIgnoreCase)
                ? record
                : null;
        }
    }

    public DownloadRequestRecord? ApproveDownloadRequest(string requestId, DateTimeOffset now)
    {
        lock (gate)
        {
            PruneDownloadRequestsLocked(now);
            if (!downloadRequests.TryGetValue(requestId, out var record) || record.Status != "pending") return null;
            if (!publishedFiles.Any(file => file.FileId == record.FileId))
            {
                downloadRequests[requestId] = record with { Status = "rejected" };
                return null;
            }
            var token = InviteCrypto.NewToken();
            var tokenExpires = now.AddSeconds(60);
            invites[token] = new FileInvite(token, record.FileId, record.RequesterAddress, tokenExpires);
            var approved = record with { Status = "approved", InviteToken = token, TokenExpiresAt = tokenExpires };
            downloadRequests[requestId] = approved;
            return approved;
        }
    }

    public bool RejectDownloadRequest(string requestId, DateTimeOffset now)
    {
        lock (gate)
        {
            PruneDownloadRequestsLocked(now);
            if (!downloadRequests.TryGetValue(requestId, out var record) || record.Status != "pending") return false;
            downloadRequests[requestId] = record with { Status = "rejected" };
            return true;
        }
    }

    private void PruneDownloadRequestsLocked(DateTimeOffset now)
    {
        List<string>? remove = null;
        foreach (var pair in downloadRequests)
        {
            var record = pair.Value;
            if (record.Status == "pending" && record.ExpiresAt <= now)
            {
                downloadRequests[pair.Key] = record with { Status = "expired" };
            }
            else if (record.Status == "approved" && record.TokenExpiresAt is { } tokenExpires && tokenExpires <= now)
            {
                downloadRequests[pair.Key] = record with { Status = "expired" };
            }
            else if (record.Status is "rejected" or "expired")
            {
                var finished = record.TokenExpiresAt ?? record.ExpiresAt;
                if (finished.AddMinutes(5) <= now) (remove ??= []).Add(pair.Key);
            }
        }
        if (remove is null) return;
        foreach (var key in remove) downloadRequests.Remove(key);
    }

    private void PruneInvitesLocked(DateTimeOffset now)
    {
        List<string>? expired = null;
        foreach (var pair in invites)
        {
            if (pair.Value.ExpiresAt < now) (expired ??= []).Add(pair.Key);
        }
        if (expired is null) return;
        foreach (var key in expired) invites.Remove(key);
    }
}
