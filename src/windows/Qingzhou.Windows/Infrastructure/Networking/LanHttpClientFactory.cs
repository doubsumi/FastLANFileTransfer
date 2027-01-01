using System.Net;
using System.Net.Http;
using System.Net.Sockets;

namespace Qingzhou.Windows.Infrastructure.Networking;

/// <summary>
/// Creates a dedicated LAN HTTP client: no system proxy (LAN peers are local addresses), TCP_NODELAY
/// and larger socket buffers so a single bulk stream can keep enough bytes in flight for Wi-Fi.
/// All settings are per-process socket options; no OS/registry changes are made.
/// </summary>
internal static class LanHttpClientFactory
{
    public static HttpClient Create(TimeSpan timeout, int socketBufferBytes = 4 * 1024 * 1024, int maxConnections = 16)
    {
        var handler = new SocketsHttpHandler
        {
            UseProxy = false,
            ConnectTimeout = TimeSpan.FromSeconds(5),
            PooledConnectionIdleTimeout = TimeSpan.FromMinutes(2),
            MaxConnectionsPerServer = maxConnections
        };
        handler.ConnectCallback = async (context, token) =>
        {
            // DnsEndPoint.AddressFamily is Unspecified for IP literals (the normal LAN case), so
            // derive the family from the parsed address and fall back to a dual-mode socket for
            // hostnames. Passing Unspecified to the Socket constructor makes every connect fail.
            Socket socket;
            EndPoint target;
            if (IPAddress.TryParse(context.DnsEndPoint.Host, out var address))
            {
                socket = new Socket(address.AddressFamily, SocketType.Stream, ProtocolType.Tcp);
                target = new IPEndPoint(address, context.DnsEndPoint.Port);
            }
            else
            {
                socket = new Socket(SocketType.Stream, ProtocolType.Tcp);
                target = context.DnsEndPoint;
            }
            socket.NoDelay = true;
            try
            {
                try
                {
                    socket.ReceiveBufferSize = socketBufferBytes;
                    socket.SendBufferSize = socketBufferBytes;
                }
                catch
                {
                    // Some platforms cap or reject explicit buffer sizes; OS autotuning remains in effect.
                }
                await socket.ConnectAsync(target, token);
                return new NetworkStream(socket, ownsSocket: true);
            }
            catch
            {
                socket.Dispose();
                throw;
            }
        };
        return new HttpClient(handler) { Timeout = timeout };
    }
}
