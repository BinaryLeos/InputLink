using static System.Buffers.Binary.BinaryPrimitives;

namespace InputLink;

// Image picker only. Feed WIC a single static image, without metadata,
// embedded profiles, an old transfer marker or bytes appended after IEND.
// The incoming file is still the source of the upload digest and file fallback.
internal static class ClipboardPng
{
    internal static byte[]? Pixels(ReadOnlySpan<byte> input, out ushort orientation)
    {
        orientation = 1;
        if (input.Length is < 45 or > ReceivedFile.Max ||
            !input.StartsWith(new byte[] {137,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82})) return null;
        using var output = new MemoryStream(input.Length);
        output.Write(input[..33]);
        byte color = input[25];
        int palette = 0;
        bool data = false, ended = false, transparency = false, exif = false;
        var rest = input[33..];
        for (int i = 0; i < 8192 && rest.Length >= 12; i++)
        {
            int n = ReadInt32BigEndian(rest);
            if (n < 0 || n > rest.Length - 12) return null;
            var chunk = rest[..(n + 12)];
            rest = rest[chunk.Length..];
            var tag = chunk.Slice(4, 4);
            foreach (byte b in tag)
                if (!char.IsAsciiLetter((char)b)) return null;
            if (tag.SequenceEqual("IDAT"u8))
            {
                if (ended || color == 3 && palette == 0) return null;
                data = true;
                output.Write(chunk);
                continue;
            }

            if (data) ended = true;
            if (tag.SequenceEqual("IEND"u8))
            {
                if (!data || n != 0 || ReadUInt32BigEndian(chunk[8..]) != 0xae426082) return null;
                output.Write(chunk);
                return output.ToArray();
            }
            if (tag.SequenceEqual("PLTE"u8))
            {
                if (data || palette != 0 || transparency || n is < 3 or > 768 || n % 3 != 0 || color is 0 or 4)
                    return null;
                palette = n / 3;
                output.Write(chunk);
            }
            else if (tag.SequenceEqual("tRNS"u8))
            {
                if (data || transparency || !(color switch {
                    0 => n == 2, 2 => n == 6, 3 => n >= 1 && n <= palette, _ => false
                })) return null;
                transparency = true;
                output.Write(chunk);
            }
            else if (tag.SequenceEqual("eXIf"u8))
            {
                if (exif) return null;
                exif = true;
                orientation = Orientation(chunk.Slice(8, n));
            }
            else if ((tag[0] & 32) == 0 || tag.SequenceEqual("acTL"u8) ||
                tag.SequenceEqual("fcTL"u8) || tag.SequenceEqual("fdAT"u8)) return null;
        }
        return null;
    }

    // Read only IFD0 orientation. Never follow subdirectories or offsets
    // embedded in values, even if they claim to describe another image.
    private static ushort Orientation(ReadOnlySpan<byte> tiff)
    {
        if (tiff.Length < 10) return 1;
        bool little = tiff.StartsWith("II*\0"u8);
        if (!little && !tiff.StartsWith("MM\0*"u8)) return 1;
        uint offset = little ? ReadUInt32LittleEndian(tiff[4..]) : ReadUInt32BigEndian(tiff[4..]);
        if (offset < 8 || offset > tiff.Length - 2) return 1;
        var directory = tiff[(int)offset..];
        int count = little ? ReadUInt16LittleEndian(directory) : ReadUInt16BigEndian(directory);
        if (count > 1024 || count > (directory.Length - 2) / 12) return 1;
        for (int i = 0; i < count; i++)
        {
            var field = directory[(2 + i * 12)..];
            if (!(little ? field.StartsWith(new byte[] {18,1,3,0,1,0,0,0}) :
                field.StartsWith(new byte[] {1,18,0,3,0,0,0,1}))) continue;
            ushort value = little ? ReadUInt16LittleEndian(field[8..]) : ReadUInt16BigEndian(field[8..]);
            return value is >= 1 and <= 8 ? value : (ushort)1;
        }
        return 1;
    }
}
