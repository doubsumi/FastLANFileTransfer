using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using Qingzhou.Windows.Domain.Contracts;

namespace Qingzhou.Windows.Infrastructure.Networking;

public sealed class UdpDiscoveryService : IDeviceDiscovery
{
    public const int DiscoveryPort = 45870;
    private readonly Guid deviceId = Guid.NewGuid();
    public Guid DeviceId => deviceId;
    private readonly int httpPort;
    private readonly string deviceName;
    private UdpClient? client;
    private CancellationTokenSource? loopCts;
    private Task[] loops = [];
    private readonly Dictionary<Guid, DateTimeOffset> lastSeen = new();
    public event EventHandler<NearbyDevice>? DeviceSeen;
    public event EventHandler<Guid>? DeviceOffline;
    public UdpDiscoveryService(int httpPort, string? deviceName = null) { this.httpPort = httpPort; this.deviceName = deviceName ?? Environment.MachineName; }
    public Task StartAsync(CancellationToken cancellationToken)
    {
        StartListening(cancellationToken, automatic: true);
        return Task.CompletedTask;
    }

    public Task DiscoverOnceAsync()
    {
        StartListening(CancellationToken.None, automatic: false);
        return BroadcastOnceAsync(loopCts!.Token);
    }

    private void StartListening(CancellationToken cancellationToken, bool automatic)
    {
        if (client is not null) return;
        client = new UdpClient(DiscoveryPort) { EnableBroadcast = true };
        loopCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var token = loopCts.Token;
        var socket = client;
        loops = [
            automatic ? Task.Run(() => BroadcastLoopAsync(token)) : Task.CompletedTask,
            Task.Run(() => ReceiveLoopAsync(socket, token)),
            Task.Run(() => CleanupLoopAsync(token))
        ];
    }

    private async Task BroadcastLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            await BroadcastOnceAsync(token);
            try
            {
                await Task.Delay(TimeSpan.FromSeconds(3), token);
            }
            catch (OperationCanceledException)
            {
                return;
            }
        }
    }

    private async Task BroadcastOnceAsync(CancellationToken token)
    {
        var udp = client;
        if (udp is null) return;
        var payload = JsonSerializer.Serialize(new { messageType = "presence", protocolVersion = 1, deviceId, deviceName, platform = "windows", httpPort, appVersion = "0.1.5" });
        var bytes = Encoding.UTF8.GetBytes(payload);
        var targets = GetBroadcastTargets();
        if (targets.Count == 0) targets = [new IPEndPoint(IPAddress.Broadcast, DiscoveryPort)];
        foreach (var target in targets)
        {
            try
            {
                await udp.SendAsync(bytes, target, token);
            }
            catch (SocketException)
            {
                // One unavailable adapter must not prevent broadcasting on the others.
            }
            catch (ObjectDisposedException)
            {
                return;
            }
            catch (OperationCanceledException)
            {
                return;
            }
        }
    }

    /// <summary>Subnet-broadcast endpoints for every active private IPv4 LAN adapter.</summary>
    internal static IReadOnlyList<IPEndPoint> GetBroadcastTargets() =>
        WindowsLanInterfaces.GetBroadcastTargets(DiscoveryPort);

    private async Task ReceiveLoopAsync(UdpClient socket, CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                var packet = await socket.ReceiveAsync(token);
                HandlePresence(packet.Buffer, packet.RemoteEndPoint.Address);
            }
        }
        catch (OperationCanceledException) { }
        catch (ObjectDisposedException) { }
        catch (SocketException) when (token.IsCancellationRequested) { }
    }
    private async Task CleanupLoopAsync(CancellationToken token)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(3));
        try
        {
            while (await timer.WaitForNextTickAsync(token))
            {
                var cutoff = DateTimeOffset.UtcNow - TimeSpan.FromSeconds(10);
                lock (lastSeen)
                foreach (var item in lastSeen.Where(pair => pair.Value < cutoff).ToArray())
                {
                    lastSeen.Remove(item.Key);
                    DeviceOffline?.Invoke(this, item.Key);
                }
            }
        }
        catch (OperationCanceledException) { }
    }
    private void HandlePresence(byte[] bytes, IPAddress address)
    {
        try
        {
            using var document = JsonDocument.Parse(bytes);
            var root = document.RootElement;
            if (root.GetProperty("messageType").GetString() != "presence" || root.GetProperty("protocolVersion").GetInt32() != 1) return;
            var id = root.GetProperty("deviceId").GetGuid();
            if (id == deviceId) return;
            var platform = root.GetProperty("platform").GetString() == "android" ? DevicePlatform.Android : DevicePlatform.Windows;
            var seen = DateTimeOffset.UtcNow;
            lock (lastSeen) lastSeen[id] = seen;
            DeviceSeen?.Invoke(this, new NearbyDevice(id, root.GetProperty("deviceName").GetString() ?? "未知设备", platform, address.ToString(), root.GetProperty("httpPort").GetInt32(), seen));
        }
        catch (FormatException) { }
        catch (JsonException) { }
        catch (InvalidOperationException) { }
        catch (KeyNotFoundException) { }
    }
    /// <summary>Stops all discovery loops and releases the UDP socket; StartAsync can resume later.</summary>
    public async Task StopAsync(CancellationToken cancellationToken)
    {
        if (loopCts is null) return;
        loopCts.Cancel();
        client?.Dispose();
        try
        {
            await Task.WhenAll(loops);
        }
        finally
        {
            loopCts.Dispose();
            loopCts = null;
            client = null;
            loops = [];
            lastSeen.Clear();
        }
    }

    public async ValueTask DisposeAsync() => await StopAsync(CancellationToken.None);
}
