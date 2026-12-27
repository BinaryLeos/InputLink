using static System.Buffers.Binary.BinaryPrimitives;

namespace InputLink;

// Only written to the disposable PNG clipboard copy. An ancillary private,
// unsafe-to-copy chunk right after IHDR survives Chromium's src truncation.
// No path, pairing identifier or original file hash goes into the image.
internal static class PngMarker
{
    private const int Offset = 33;
    private const int Extra = 32;
    private static ReadOnlySpan<byte> Header => [137,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82];
    private static ReadOnlySpan<byte> TypeAndVersion => "ilNKIL01"u8;

    internal static byte[] Add(byte[] png, string marker)
    {
        if (png.Length < Offset + 12 || !png.AsSpan().StartsWith(Header) ||
            !Guid.TryParseExact(marker, "N", out var id) || id == Guid.Empty || id.ToString("N") != marker)
            throw new ArgumentException("Invalid PNG or attachment identifier");
        byte[] output = new byte[checked(png.Length + Extra)];
        png.AsSpan(0, Offset).CopyTo(output);
        Span<byte> chunk = output.AsSpan(Offset, Extra);
        WriteInt32BigEndian(chunk, Extra - 12);
        TypeAndVersion.CopyTo(chunk[4..]);
        id.TryWriteBytes(chunk[12..28]);
        WriteUInt32BigEndian(chunk[28..], Crc(chunk[4..28]));
        png.AsSpan(Offset).CopyTo(output.AsSpan(Offset + Extra));
        return output;
    }

    internal static string? Read(ReadOnlySpan<byte> png)
    {
        if (png.Length < Offset + Extra || !png.StartsWith(Header)) return null;
        var chunk = png.Slice(Offset, Extra);
        if (ReadInt32BigEndian(chunk) != Extra - 12 || !chunk[4..].StartsWith(TypeAndVersion) ||
            ReadUInt32BigEndian(chunk[28..]) != Crc(chunk[4..28])) return null;
        var id = new Guid(chunk[12..28]);
        return id == Guid.Empty ? null : id.ToString("N");
    }

    private static uint Crc(ReadOnlySpan<byte> bytes)
    {
        uint crc = uint.MaxValue;
        foreach (byte b in bytes)
        {
            crc ^= b;
            for (int j = 0; j < 8; j++)
                crc = (crc >> 1) ^ ((crc & 1) == 0 ? 0u : 0xedb88320u);
        }
        return ~crc;
    }
}
