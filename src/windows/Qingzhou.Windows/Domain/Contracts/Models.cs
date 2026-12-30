namespace Qingzhou.Windows.Domain.Contracts;

public enum DevicePlatform { Windows, Android }
public enum FileVisibility { Private, Public }
public sealed record PublishedFile(Guid FileId, string Name, long? Size, DateTimeOffset? ModifiedAt, string SourceReference, FileVisibility Visibility = FileVisibility.Private);
public sealed record NearbyDevice(Guid DeviceId, string Name, DevicePlatform Platform, string Address, int HttpPort, DateTimeOffset LastSeen);
public sealed record TransferProgress(Guid TransferId, string FileName, long BytesTransferred, long? TotalBytes, bool IsCompleted, string? Error);
public sealed record ReceiveOffer(Guid OfferId, Guid SourceDeviceId, string SourceDeviceName, Guid FileId, string FileName, long? FileSize, DateTimeOffset ExpiresAt, string? SourceAddress = null, int? SourceHttpPort = null, string? InviteToken = null);
public sealed record FileInvite(string Token, Guid FileId, string TargetAddress, DateTimeOffset ExpiresAt);
public sealed record DownloadRequestRecord(
    string RequestId,
    string RequesterDeviceId,
    string RequesterDeviceName,
    Guid FileId,
    string FileName,
    long? FileSize,
    string RequesterAddress,
    DateTimeOffset CreatedAt,
    DateTimeOffset ExpiresAt,
    string Status,
    string? InviteToken = null,
    DateTimeOffset? TokenExpiresAt = null);
