using System.Security.Cryptography;
using System.Text;
using System.Windows;
using InputLink;
using static System.Buffers.Binary.BinaryPrimitives;

internal static class PinnedSourceChecks
{
    private const string Png = "data:image/png;base64,";
    private const string Tag = "f65b93ca44cc431c90c718daa4d22ca3";
    private static readonly byte[] Dot = Convert.FromBase64String(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+yRZkAAAAASUVORK5CYII=");

    private static void Check(bool ok, string context)
    {
        if (!ok) throw new InvalidOperationException("Pinned image source: " + context);
    }

    // Insert a private ancillary chunk before IEND for exact cut-off sizes.
    private static byte[] Padded(int size)
    {
        var output = new byte[size];
        Dot.AsSpan()[..^12].CopyTo(output);
        Dot.AsSpan()[^12..].CopyTo(output.AsSpan()[^12..]);
        Span<byte> chunk = output.AsSpan(Dot.Length - 12, size - Dot.Length);
        WriteInt32BigEndian(chunk, chunk.Length - 12);
        "qaPD"u8.CopyTo(chunk[4..]);
        uint crc = uint.MaxValue;
        foreach (var b in chunk[4..^4])
        {
            crc ^= b;
            for (int i = 0; i < 8; i++)
                crc = (crc >> 1) ^ ((crc & 1) == 0 ? 0u : 0xedb88320u);
        }
        WriteUInt32BigEndian(chunk[^4..], ~crc);
        return output;
    }

    private static string Url(byte[] bytes) => Png + Convert.ToBase64String(bytes);
    private static string Hash(byte[] bytes) => Convert.ToHexStringLower(SHA256.HashData(bytes));

    internal static void Run()
    {
        string url = Url(Dot);
        var plain = PinnedSource.Parse(url);
        Check(plain is { Marker: null, Complete: not null } && plain.Complete.SequenceEqual(Dot) &&
            plain.Key == Hash(Dot) && plain.Key == PinnedSource.KeyForPng(Dot), "unmarked PNG");

        foreach (int size in new[] { 7480, 7481, 7482, 7483, 7484, 7485, 31145, 100369 })
        {
            byte[] bytes = PngMarker.Add(Padded(size - 32), Tag);
            string full = Url(bytes);
            string exposed = full[..Math.Min(10000, full.Length)];
            var item = PinnedSource.Parse(exposed);
            Check(item != null && item.Marker == Tag && item.Key == PinnedSource.KeyForPng(bytes),
                "marker and expected source key at " + size);
            if (exposed == full)
                Check(item!.Complete?.SequenceEqual(bytes) == true && item.Key == Hash(bytes), "complete");
            else
            {
                Check(item!.Complete == null && item.Key == Hash(Encoding.UTF8.GetBytes(exposed)), "truncation");
                Check(PinnedSource.Parse(full) == null && PinnedSource.Parse(exposed[..^1]) == null,
                    "wrong length");
                Check(PinnedSource.Parse(exposed[..^1] + "!") == null, "malformed partial quartet");
            }
        }

        byte[] large = Padded(20000);
        var before = PinnedSource.KeyForPng(large);
        large[17000] ^= 1;
        Check(before != null && before == PinnedSource.KeyForPng(large) &&
            PinnedSource.Parse(Url(large)[..10000]) is { Marker: null, Complete: null },
            "identical prefixes cannot prove whole-file identity");
        large[7482] ^= 1;
        Check(before != PinnedSource.KeyForPng(large) &&
            PinnedSource.Parse(Url(large)[..10000])?.Key == PinnedSource.KeyForPng(large),
            "key includes last partial quartet");
        var marked = PngMarker.Add(large, Tag);
        marked[50] ^= 1;
        Check(PinnedSource.Parse(Url(marked)[..10000]) is { Marker: null }, "corrupt marker");

        string attribute = @"src:data\:image/png\;base64\," + Convert.ToBase64String(Dot).Replace("=", @"\=") + ";";
        Check(PinnedSource.FromAttributes(@"tag:img;title:a\;b;" + attribute + "other:1;")?.Key == plain!.Key,
            "IA2 delimiters");
        foreach (string input in new[] { "", @"title:a\;" + attribute, "data-" + attribute,
            attribute + attribute, attribute[..^1], attribute.Replace(@"\,", @"\!"),
            attribute + "tail", new string('a', 65536) + ";" + attribute })
            Check(PinnedSource.FromAttributes(input) == null, "invalid attribute framing");

        foreach (string input in new[] { "", "file:///example.png", @"C:\example.png", "https://example.org/",
            "blob:test", "javascript:alert(1)", "data:image/svg+xml;base64,AA==", "data:text/plain;base64,AA==",
            url.Replace("png", "jpeg"), url.Replace(";base64", ""), url.Insert(30, "    "), url[..^4],
            url[..^1] + "!", url + "AAAA", Png + Convert.ToBase64String(new byte[120]) })
            Check(PinnedSource.Parse(input) == null, "invalid or external source");
        Check(PinnedSource.KeyForPng(Dot[..^1]) == null && PinnedSource.KeyForPng([]) == null, "incomplete PNG");

        string gif = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==";
        Check(PinnedSource.Parse(gif) is { Complete: not null, Marker: null }, "GIF");
        var jpg = Convert.FromHexString("FFD8FFE000104A46494600010100000100010000FFD9");
        Check(PinnedSource.Parse("data:image/jpeg;base64," + Convert.ToBase64String(jpg)) is
            { Complete: not null, Marker: null }, "JPEG framing");
        var webp = Convert.FromBase64String("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA");
        Check(PinnedSource.Parse("data:image/webp;base64," + Convert.ToBase64String(webp)) is
            { Complete: not null, Marker: null }, "WebP");
        webp[4]++;
        Check(PinnedSource.Parse("data:image/webp;base64," + Convert.ToBase64String(webp)) == null,
            "WebP length mismatch");

        var rect = new Rect(12, 22, 118, 118);
        Check(PinnedSource.Fits(rect, 40, 10, 20, 122, 122) && !PinnedSource.Fits(rect, 43, 10, 20, 122, 122) &&
            !PinnedSource.Fits(rect, 40, 132, 20, 122, 122) && !PinnedSource.Fits(rect, 40, 10, 20, 130, 122),
            "only same image geometry and role");
        Check(PinnedSource.Read(1, 1, rect, () => false) == null &&
            PinnedSource.Read(1, 1, rect, () => throw new OperationCanceledException()) == null &&
            PinnedSource.Read(1, 1, Rect.Empty, () => throw new Exception()) == null, "cancelled before hit-test");
    }
}
