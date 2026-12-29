namespace Qingzhou.Windows.Domain.Contracts;

public enum DevicePlatform { Windows, Android }
public enum FileVisibility { Private, Public }
public sealed record PublishedFile(Guid FileId, string Name, long? Size, DateTimeOffset? ModifiedAt, string SourceReference, FileVisibility Visibility = FileVisibility.Private);
/// <summary>A file uploaded through the browser public channel; shown only there, never in 已发布.</summary>
public sealed record PublicUploadFile(Guid FileId, string Name, long Size, DateTimeOffset ModifiedAt, string StoragePath);
public sealed record NearbyDevice(Guid DeviceId, string Name, DevicePlatform Platform, string Address, int HttpPort, DateTimeOffset LastSeen);
public sealed record TransferProgress(Guid TransferId, string FileName, long BytesTransferred, long? TotalBytes, bool IsCompleted, string? Error);
public sealed record ReceiveOffer(Guid OfferId, Guid SourceDeviceId, string SourceDeviceName, Guid FileId, string FileName, long? FileSize, DateTimeOffset ExpiresAt, string? SourceAddress = null, int? SourceHttpPort = null, string? InviteToken = null);
public sealed record FileInvite(string Token, Guid FileId, string TargetAddress, DateTimeOffset ExpiresAt);
