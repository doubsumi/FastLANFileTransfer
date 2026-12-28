namespace Qingzhou.Windows.Domain.Contracts;

public interface IDeviceDiscovery : IAsyncDisposable
{
    event EventHandler<NearbyDevice>? DeviceSeen;
    event EventHandler<Guid>? DeviceOffline;
    Task StartAsync(CancellationToken cancellationToken);
    Task StopAsync(CancellationToken cancellationToken);
}

public interface ITransferService
{
    IAsyncEnumerable<TransferProgress> DownloadAsync(Uri contentUri, string fileName, CancellationToken cancellationToken);
    Task CancelAsync(Guid transferId);
}

public interface IFileStore
{
    Task<string> CreatePartAsync(string fileName, CancellationToken cancellationToken);
    /// <summary>Finalizes the part file and returns the final full path.</summary>
    Task<string> CommitPartAsync(string partPath, string finalName, CancellationToken cancellationToken);
    Task DeletePartAsync(string partPath, CancellationToken cancellationToken);
}
