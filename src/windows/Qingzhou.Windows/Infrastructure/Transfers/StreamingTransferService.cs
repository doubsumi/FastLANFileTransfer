using System.IO;
using System.Net.Http;
using Qingzhou.Windows.Domain.Contracts;

namespace Qingzhou.Windows.Infrastructure.Transfers;

public sealed class StreamingTransferService : ITransferService
{
    private readonly HttpClient httpClient;
    private readonly IFileStore fileStore;

    public StreamingTransferService(HttpClient httpClient, IFileStore fileStore)
    {
        this.httpClient = httpClient;
        this.fileStore = fileStore;
    }

    public IAsyncEnumerable<TransferProgress> DownloadAsync(
        Uri contentUri,
        string fileName,
        CancellationToken cancellationToken) =>
        DownloadAsync(contentUri, fileName, cancellationToken, null, null);

    public async IAsyncEnumerable<TransferProgress> DownloadAsync(
        Uri contentUri,
        string fileName,
        [System.Runtime.CompilerServices.EnumeratorCancellation] CancellationToken cancellationToken,
        string? inviteToken,
        Guid? inviteFileId)
    {
        var transferId = Guid.NewGuid();
        var partPath = await fileStore.CreatePartAsync(fileName, cancellationToken);
        var committed = false;

        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, contentUri);
            if (!string.IsNullOrEmpty(inviteToken))
            {
                request.Headers.TryAddWithoutValidation("X-Qingzhou-Invite", inviteToken);
            }
            using var response = await httpClient.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken);
            response.EnsureSuccessStatusCode();
            await using var responseStream = await response.Content.ReadAsStreamAsync(cancellationToken);
            await using var input = !string.IsNullOrEmpty(inviteToken) && inviteFileId is Guid inviteFile
                ? InviteCrypto.CreateDecryptingStream(responseStream, inviteToken, inviteFile)
                : responseStream;
            var buffer = new byte[1024 * 1024];
            var total = 0L;
            var length = response.Content.Headers.ContentLength;
            {
                await using var output = new FileStream(
                    partPath,
                    FileMode.Create,
                    FileAccess.Write,
                    FileShare.None,
                    1024 * 1024,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);

                // Accumulate socket reads into full 1 MiB batches before writing; NetworkStream and
                // the decrypting stream may return small fragments per ReadAsync.
                while (true)
                {
                    var filled = 0;
                    while (filled < buffer.Length)
                    {
                        var read = await input.ReadAsync(buffer.AsMemory(filled, buffer.Length - filled), cancellationToken);
                        if (read == 0) break;
                        filled += read;
                    }
                    if (filled == 0) break;
                    await output.WriteAsync(buffer.AsMemory(0, filled), cancellationToken);
                    total += filled;
                    yield return new TransferProgress(transferId, fileName, total, length, false, null);
                }

                await output.FlushAsync(cancellationToken);
            }

            // Commit only after the output handle has been disposed. Windows cannot rename a file
            // while the receiving FileStream is still open.
            _ = await fileStore.CommitPartAsync(partPath, fileName, cancellationToken);
            committed = true;
            yield return new TransferProgress(transferId, fileName, total, length, true, null);
        }
        finally
        {
            if (!committed)
            {
                await fileStore.DeletePartAsync(partPath, CancellationToken.None);
            }
        }
    }

    public Task CancelAsync(Guid transferId) => Task.CompletedTask;
}
