namespace InputLink;

internal sealed partial class DraftImages
{
    internal sealed partial class Raster
    {
        // Display only. The caller has already verified the upload and both
        // UIA identities. Compare with its fixed capture, never the last match.
        internal bool UploadTranslation(Raster other)
        {
            int w = Width, h = Height;
            if (Left == null || other.Left == null || Left == other.Left ||
                w is < 64 or > 384 || h is < 64 or > 384 || other.Width != w || other.Height != h ||
                Bytes.Length != w * h * 3 || other.Bytes.Length != Bytes.Length) return false;

            // First disambiguate all nine alignments without relying on a
            // stripe of padding. Then check the entire approved interior.
            int found = 0;
            for (int dy = -1; dy <= 1; dy++)
            for (int dx = -1; dx <= 1; dx++)
            {
                int shift = (dy * w + dx) * 3;
                if (!Matches(other, shift, 2)) continue;
                if (shift == 0 || found != 0) return false;
                found = shift;
            }
            return found != 0 && Matches(other, found, 1);
        }

        // No alignment, hover, or border exception on recycled controls.
        internal bool UploadRounding(Raster other) =>
            Width is >= 64 and <= 384 && Height is >= 64 and <= 384 &&
            Width == other.Width && Height == other.Height && Bytes.Length == Width * Height * 3 &&
            other.Bytes.Length == Bytes.Length && Matches(other, 0, 0);

        private bool Matches(Raster other, int shift, int margin)
        {
            int w = Width, h = Height;
            int limit = (w - 8) * (h - 8) * 3 / 50;
            Span<int> streak = stackalloc int[w];
            streak.Clear();
            int changed = 0;
            for (int y = margin; y < h - margin; y++)
            {
                int block = 0, p = (y * w + margin) * 3;
                for (int x = margin; x < w - margin; x++, p += 3)
                {
                    int start = changed;
                    for (int c = p; c < p + 3; c++)
                    {
                        int d = Math.Abs(Bytes[c] - other.Bytes[c + shift]);
                        if (d > 1 || d == 1 && ++changed > limit) return false;
                    }
                    // A thin edge can round consistently along its length,
                    // but a filled 3x3 change may be different content.
                    streak[x] = changed == start ? 0 : streak[x] + 1;
                    block = streak[x] >= 3 ? block + 1 : 0;
                    if (block >= 3) return false;
                }
            }
            return true;
        }
    }
}
