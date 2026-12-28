using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace Qingzhou.Windows.Infrastructure.Networking;

internal sealed record LanIPv4Interface(string AdapterName, IPAddress Address, IPAddress Broadcast, bool HasGateway, int Preference);

/// <summary>
/// Enumerates active physical private IPv4 interfaces on Windows. Shared by UDP discovery
/// (subnet broadcast targets) and the HTTP host (browser public-channel link), so virtual adapters
/// such as VMware, Hyper-V/WSL, TUN/TAP, Bluetooth PAN and loopback are consistently ignored.
/// </summary>
internal static class WindowsLanInterfaces
{
    private static readonly string[] ExcludedAdapterTokens =
    [
        "vmware", "vmnet", "virtualbox", "vbox", "hyper-v", "vethernet", "wsl", "loopback",
        "tap-windows", "tun", "tailscale", "zerotier", "bluetooth", "蓝牙", "npcap", "docker", "wan miniport"
    ];

    public static IReadOnlyList<LanIPv4Interface> GetActivePrivateInterfaces()
    {
        var result = new List<LanIPv4Interface>();
        NetworkInterface[] interfaces;
        try
        {
            interfaces = NetworkInterface.GetAllNetworkInterfaces();
        }
        catch (NetworkInformationException)
        {
            return result;
        }
        foreach (var adapter in interfaces)
        {
            if (adapter.OperationalStatus != OperationalStatus.Up || IsExcludedAdapter(adapter)) continue;
            IPInterfaceProperties properties;
            try
            {
                properties = adapter.GetIPProperties();
            }
            catch (NetworkInformationException)
            {
                continue;
            }
            var hasGateway = properties.GatewayAddresses.Any(gateway =>
                gateway.Address.AddressFamily == AddressFamily.InterNetwork &&
                !gateway.Address.Equals(IPAddress.Any));
            foreach (var unicast in properties.UnicastAddresses)
            {
                if (unicast.Address.AddressFamily != AddressFamily.InterNetwork || unicast.IPv4Mask is null) continue;
                var address = unicast.Address.GetAddressBytes();
                var mask = unicast.IPv4Mask.GetAddressBytes();
                if (address.Length != 4 || mask.Length != 4 || !IsPrivateLanAddress(address)) continue;
                var broadcast = new byte[4];
                for (var i = 0; i < 4; i++) broadcast[i] = (byte)(address[i] | (byte)~mask[i]);
                result.Add(new LanIPv4Interface(adapter.Name, unicast.Address, new IPAddress(broadcast), hasGateway, Preference(adapter)));
            }
        }
        return result;
    }

    public static IReadOnlyList<IPEndPoint> GetBroadcastTargets(int port)
    {
        var targets = new List<IPEndPoint>();
        foreach (var item in GetActivePrivateInterfaces())
        {
            if (targets.All(existing => !existing.Address.Equals(item.Broadcast)))
            {
                targets.Add(new IPEndPoint(item.Broadcast, port));
            }
        }
        return targets;
    }

    /// <summary>Preferred IPv4 address for browser links: WLAN/Ethernet with a gateway first.</summary>
    public static IPAddress? GetPrimaryAddress() =>
        GetActivePrivateInterfaces()
            .OrderByDescending(item => item.HasGateway)
            .ThenBy(item => item.Preference)
            .ThenBy(item => item.AdapterName, StringComparer.OrdinalIgnoreCase)
            .Select(item => item.Address)
            .FirstOrDefault();

    private static int Preference(NetworkInterface adapter) => adapter.NetworkInterfaceType switch
    {
        NetworkInterfaceType.Wireless80211 => 0,
        NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet or NetworkInterfaceType.FastEthernetT => 1,
        _ => 2
    };

    private static bool IsPrivateLanAddress(byte[] address)
    {
        var first = address[0];
        var second = address[1];
        return first == 10
            || (first == 172 && second is >= 16 and <= 31)
            || (first == 192 && second == 168)
            || (first == 169 && second == 254);
    }

    private static bool IsExcludedAdapter(NetworkInterface adapter)
    {
        if (adapter.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel or NetworkInterfaceType.Ppp) return true;
        var name = (adapter.Name + " " + adapter.Description).ToLowerInvariant();
        return ExcludedAdapterTokens.Any(token => name.Contains(token, StringComparison.Ordinal));
    }
}
