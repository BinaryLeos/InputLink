using System.Globalization;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using ZXing;
using ZXing.QrCode;

namespace InputLink;

internal sealed record Peer(string Id, string Name, string Host, int Port);

internal static class Pairing
{
    private const string Prefix = "inputlink://pair/1/";

    internal static bool ValidId(string? id) =>
        id is { Length: 64 } && id.All(char.IsAsciiHexDigitLower);

    // Neither DNS-SD nor QR input is trusted. Never resolve a host name or
    // accept alternate IPv4 spellings such as octal, hexadecimal or 127.1.
    internal static bool IsLocal(string? host)
    {
        if (host is not { Length: >= 2 and <= 96 } || !IPAddress.TryParse(host, out var ip)) return false;
        if (ip.AddressFamily == AddressFamily.InterNetwork)
        {
            if (!host.Equals(ip.ToString(), StringComparison.Ordinal)) return false;
        }
        else
        {
            if (host.Any(c => !char.IsAsciiHexDigit(c) && c is not (':' or '.' or '%'))) return false;
            var zone = host.IndexOf('%');
            if (zone >= 0 && !uint.TryParse(host.AsSpan(zone + 1), NumberStyles.None,
                    CultureInfo.InvariantCulture, out _)) return false;
            if (!ip.IsIPv4MappedToIPv6)
                return IPAddress.IsLoopback(ip) || ip.IsIPv6LinkLocal || (ip.GetAddressBytes()[0] & 0xfe) == 0xfc;
            ip = ip.MapToIPv4();
        }
        var bytes = ip.GetAddressBytes();
        return bytes[0] is 10 or 127 || bytes[0] == 172 && bytes[1] is >= 16 and <= 31 ||
               bytes[0] == 192 && bytes[1] == 168 || bytes[0] == 169 && bytes[1] == 254;
    }

    internal static string[] Addresses() => Links()
        .Where(x => x.Ip.AddressFamily == AddressFamily.InterNetwork)
        .Select(x => x.Ip.ToString()).Distinct().ToArray();

    internal static (string Adapter, IPAddress Ip)[] Links()
    {
        var choices = new List<(int Rank, string Adapter, IPAddress Ip)>();
        try
        {
            foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (adapter.OperationalStatus != OperationalStatus.Up ||
                    adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                try
                {
                    var props = adapter.GetIPProperties();
                    bool routed = props.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork);
                    bool lan = adapter.NetworkInterfaceType is NetworkInterfaceType.Wireless80211 or
                        NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet;
                    foreach (var item in props.UnicastAddresses)
                    {
                        var ip = item.Address;
                        if (IPAddress.IsLoopback(ip) || !IsLocal(ip.ToString())) continue;
                        int rank = ip.AddressFamily == AddressFamily.InterNetworkV6 ? 5 :
                            ip.GetAddressBytes()[0] == 169 ? 4 : (routed ? 0 : 2) + (lan ? 0 : 1);
                        choices.Add((rank, adapter.Id, ip));
                    }
                }
                catch (NetworkInformationException) { /* The adapter disappeared. */ }
            }
        }
        catch (NetworkInformationException) { return []; }
        return choices.OrderBy(x => x.Rank).Select(x => (x.Adapter, x.Ip)).ToArray();
    }

    internal static string? UriFor(string id, string host, int port) =>
        ValidId(id) && port is > 0 and <= 65535 && !host.Contains(':') && IsLocal(host) &&
        !IPAddress.IsLoopback(IPAddress.Parse(host)) ? $"{Prefix}{host}/{port}/{id}" : null;

    internal static Peer? Parse(string? text)
    {
        if (text is not { Length: < 192 } || !text.StartsWith(Prefix, StringComparison.Ordinal)) return null;
        var parts = text[Prefix.Length..].Split('/');
        if (parts.Length != 3 || !int.TryParse(parts[1], NumberStyles.None, CultureInfo.InvariantCulture,
                out int port) || UriFor(parts[2], parts[0], port) != text) return null;
        return new Peer(parts[2], "扫码设备", parts[0], port);
    }

    internal static BitmapSource Qr(string text)
    {
        const int size = 480;
        var bits = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size,
            new Dictionary<EncodeHintType, object> { [EncodeHintType.MARGIN] = 4 });
        var pixels = new byte[size * size];
        for (var y = 0; y < size; y++)
            for (var x = 0; x < size; x++)
                pixels[y * size + x] = bits[x, y] ? (byte)24 : (byte)255;
        var image = BitmapSource.Create(size, size, 96, 96, PixelFormats.Gray8, null, pixels, size);
        image.Freeze();
        return image;
    }

    internal static Peer? FromImage(string path)
    {
        try
        {
            using var file = File.OpenRead(path);
            if (file.Length is 0 or > 32 * 1024 * 1024) return null;
            var source = BitmapDecoder.Create(file, BitmapCreateOptions.IgnoreColorProfile,
                BitmapCacheOption.None).Frames[0];
            int w = source.PixelWidth, h = source.PixelHeight;
            if (w is < 32 or > 8192 || h is < 32 or > 8192 || w * h > 16_777_216) return null;
            var gray = new FormatConvertedBitmap(source, PixelFormats.Gray8, null, 0);
            var pixels = new byte[w * h];
            gray.CopyPixels(pixels, w, 0);
            var reader = new BarcodeReaderGeneric
            {
                Options = { PossibleFormats = [BarcodeFormat.QR_CODE], TryHarder = true }
            };
            var result = reader.Decode(pixels, w, h, RGBLuminanceSource.BitmapFormat.Gray8);
            return result == null ? null : Parse(result.Text);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or NotSupportedException
                                    or System.FormatException or COMException or ArgumentException or InvalidOperationException)
        {
            return null;
        }
    }
}
