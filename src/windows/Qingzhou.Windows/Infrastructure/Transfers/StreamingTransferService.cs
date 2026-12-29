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
            var buffer = new byte[256 * 1024];
            var total = 0L;
            var length = response.Content.Headers.ContentLength;
            {
                await using var output = new FileStream(
                    partPath,
                    FileMode.Create,
                    FileAccess.Write,
                    FileShare.None,
                    256 * 1024,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);

                int read;
                while ((read = await input.ReadAsync(buffer, cancellationToken)) > 0)
                {
                    await output.WriteAsync(buffer.AsMemory(0, read), cancellationToken);
                    total += read;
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
