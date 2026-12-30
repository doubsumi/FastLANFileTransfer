namespace Qingzhou.Windows.Infrastructure.Networking;

internal static class RelayProtocol
{
    public const int ChunkBytes = 512 * 1024;
    public const int Window = 4;
    public const string FileChanged = "FILE_CHANGED";
    public const string SourceReadFailed = "SOURCE_READ_FAILED";
    public const string SourceBusy = "SOURCE_BUSY";
    public const string ProtocolError = "PROTOCOL_ERROR";
    public const string SourceOffline = "SOURCE_OFFLINE";
}
