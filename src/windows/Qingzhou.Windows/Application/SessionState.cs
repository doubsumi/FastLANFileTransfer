using Qingzhou.Windows.Domain.Contracts;

namespace Qingzhou.Windows.Application;

public sealed class SessionState
{
    private readonly object gate = new();
    private readonly List<PublishedFile> publishedFiles = [];
    private readonly List<PublicUploadFile> publicUploads = [];
    private readonly Dictionary<Guid, NearbyDevice> devices = [];
    private readonly Dictionary<string, FileInvite> invites = new(StringComparer.Ordinal);
    public event EventHandler? Changed;
    public event EventHandler<ReceiveOffer>? OfferReceived;
    public IReadOnlyList<PublishedFile> PublishedFiles { get { lock (gate) return publishedFiles.ToArray(); } }
    public IReadOnlyList<PublicUploadFile> PublicUploads { get { lock (gate) return publicUploads.ToArray(); } }
    public IReadOnlyList<NearbyDevice> Devices { get { lock (gate) return devices.Values.ToArray(); } }
    public PublishedFile? FindFile(Guid fileId) { lock (gate) return publishedFiles.FirstOrDefault(x => x.FileId == fileId); }
    public PublicUploadFile? FindPublicUpload(Guid fileId) { lock (gate) return publicUploads.FirstOrDefault(x => x.FileId == fileId); }
    public void AddPublicUpload(PublicUploadFile file) { lock (gate) publicUploads.Add(file); Changed?.Invoke(this, EventArgs.Empty); }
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
