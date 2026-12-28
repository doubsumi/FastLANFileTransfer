using System.IO;
using System.IO.Pipes;
using System.Text;

namespace Qingzhou.Windows.Presentation.Wpf;

/// <summary>
/// Routes right-click "使用“轻舟”发送" arguments to the already-running instance,
/// so repeated sends append to the same published list instead of spawning new windows.
/// </summary>
internal sealed class SingleInstance : IDisposable
{
    private static readonly string PipeName = $"Qingzhou.Send.{Environment.UserName}";
    private readonly NamedPipeServerStream server;
    private readonly CancellationTokenSource cts = new();
    private bool disposed;

    public event Action<string[]>? MessageReceived;

    private SingleInstance(NamedPipeServerStream server) => this.server = server;

    /// <summary>
    /// Returns a server handle for the first process, or null after forwarding to an existing one.
    /// </summary>
    public static SingleInstance? TryAcquire(string[] args)
    {
        NamedPipeServerStream? server = null;
        try
        {
            server = new NamedPipeServerStream(
                PipeName, PipeDirection.In, 1, PipeTransmissionMode.Byte, PipeOptions.Asynchronous);
        }
        catch (IOException)
        {
            TryForward(args);
            return null;
        }
        catch (UnauthorizedAccessException)
        {
            TryForward(args);
            return null;
        }

        var instance = new SingleInstance(server);
        _ = instance.ListenAsync();
        return instance;
    }

    private static void TryForward(string[] args)
    {
        try
        {
            using var client = new NamedPipeClientStream(".", PipeName, PipeDirection.Out);
            client.Connect(2000);
            var payload = args.Length == 0 ? "--activate" : string.Join("\n", args);
            var bytes = Encoding.UTF8.GetBytes(payload);
            client.Write(bytes, 0, bytes.Length);
            client.Flush();
        }
        catch
        {
            // A stale pipe should never prevent the user from opening the app.
        }
    }

    private async Task ListenAsync()
    {
        while (!cts.IsCancellationRequested)
        {
            try
            {
                await server.WaitForConnectionAsync(cts.Token);
                using var reader = new StreamReader(server, Encoding.UTF8, leaveOpen: true);
                var payload = await reader.ReadToEndAsync(cts.Token);
                if (!string.IsNullOrWhiteSpace(payload))
                {
                    var lines = payload.Replace("\r", "", StringComparison.Ordinal)
                        .Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
                    MessageReceived?.Invoke(lines);
                }
            }
            catch (OperationCanceledException) { break; }
            catch (IOException) { break; }
            catch (ObjectDisposedException) { break; }
            finally
            {
                if (server.IsConnected)
                {
                    try { server.Disconnect(); } catch { /* pipe already closed */ }
                }
            }
        }
    }

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        cts.Cancel();
        try { server.Dispose(); } catch { /* ignore */ }
        cts.Dispose();
    }
}
