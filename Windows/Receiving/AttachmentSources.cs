using System.Security.Cryptography;

namespace InputLink;

internal sealed partial class DraftImages
{
    internal sealed partial class PinnedCache
    {
        // A marker only resolves in the session/composer that created it, and
        // only if the encoded PNG we offered agrees with the exposed source.
        // No clipboard data, paths or raw source strings are stored here.
        internal bool SourceIdentity { get; private init; }
        private sealed record Receipt(string Composer, string Marker, string Key, ImageSourceProof Proof)
        {
            internal bool Seen;
        }
        private readonly List<Receipt> receipts = [];

        // The file picker preserves the exact file. It cannot carry a PNG
        // marker. A receipt for this route needs one actual new control and
        // a matching encoded source; never infer it from the position alone.
        private sealed record FilePaste(string Composer, PastedImage.Pin[] Before, string Key,
            ImageSourceProof Proof, long Until);
        private FilePaste? filePaste;

        internal void ExpectFile(string composer, PastedImage.Pin[] before, string key, ImageSourceProof proof)
        {
            lock (renders) filePaste = new(composer, before, key, proof, Environment.TickCount64 + 8000);
        }

        private void VerifyFile(string composer, Tile[] tiles)
        {
            if (filePaste is not { } pending) return;
            if (pending.Composer != composer || Environment.TickCount64 > pending.Until)
            {
                filePaste = null;
                return;
            }
            var after = tiles.Select(t => new PastedImage.Pin(t.Key, t.ChildKey)).ToArray();
            if (after.Length != pending.Before.Length + 1 || !pending.Before.All(after.Contains) ||
                after.Except(pending.Before).ToArray() is not [var added] ||
                pending.Before.Any(p => p.Button == added.Button || p.Child == added.Child) ||
                tiles.Any(t => t.Source == null)) return;
            filePaste = null;
            if (tiles.Where(t => t.Source!.Key == pending.Key).ToArray() is not [var file] ||
                file.Key != added.Button || file.ChildKey != added.Child || file.Source!.Marker != null) return;
            var id = SourceId(composer, pending.Key, file.Source.Complete == null ? "single" : "complete");
            if (fileReceipts.Count >= 32) fileReceipts.Remove(fileReceipts.Keys.First());
            fileReceipts[(composer, id)] = pending.Proof;
        }
        private readonly Dictionary<(string Composer, string Id), ImageSourceProof> fileReceipts = [];

        // A marked PNG may land beyond the visible viewport. Offer the
        // original to the phone under its encoded source key immediately.
        // Only a later UIA + IA2 verification can display it or grant actions.
        internal string? Register(string composer, string marker, string key, ImageSourceProof proof)
        {
            if (!SourceIdentity || !SourceCache || key.Length != 64 || marker.Length != 32 ||
                !key.All(char.IsAsciiHexDigitLower) || !marker.All(char.IsAsciiHexDigitLower)) return null;
            lock (renders)
            {
                if (receipts.Any(r => r.Marker == marker || r.Proof.Transfer == proof.Transfer)) return null;
                if (receipts.Count >= 64) receipts.RemoveAt(0);
                receipts.Add(new(composer, marker, key, proof));
                return PinnedStrip ? DiskId(key) : null;
            }
        }

        // Full sources and tagged uploads have a content identity. For desktop
        // attachments Chromium can expose just the first 10k characters. When
        // multiple such prefixes coincide, never share detail by prefix alone.
        private readonly Dictionary<(string Composer, string Key), Occurrences> occurrences = [];
        private sealed class Occurrences
        {
            internal bool Ambiguous;
            internal Dictionary<(string Button, string Child), string> Items = [];
        }

        private string SourceId(string composer, string key, string occurrence) =>
            Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(
                $"{prefix}/source/{composer}/{key}/{occurrence}")));

        internal sealed record Binding(string Id, ImageSourceProof? Proof, string? DiskId = null, bool DiskConflict = false);
        internal Dictionary<string, Binding> Resolve(string composer, Tile[] tiles, bool partial, Func<bool> live,
            PastedImage.Pin[]? strip = null)
        {
            var result = new Dictionary<string, Binding>();
            lock (renders)
            {
                if (!SourceIdentity || !live()) return result;
                if (!partial) VerifyFile(composer, tiles);
                var groups = tiles.Where(t => t.BySource && t.Position == -1 && t.Source != null &&
                        t.Key.Length != 0 && t.ChildKey.Length != 0)
                    .GroupBy(t => t.Source!.Key).ToArray();
                foreach (var group in groups)
                {
                    var source = group.First().Source!;
                    var receipt = source.Marker == null ? null : receipts.Find(r =>
                        r.Composer == composer && r.Marker == source.Marker && r.Key == source.Key);
                    if (receipt != null) receipt.Seen = true;
                    var proof = receipt?.Proof;
                    if (proof != null || source.Complete != null)
                    {
                        foreach (var tile in group)
                            result[tile.Key] = new(SourceId(composer, source.Key, "complete"), proof);
                        continue;
                    }

                    var key = (composer, source.Key);
                    if (!occurrences.TryGetValue(key, out var history))
                    {
                        if (occurrences.Count >= 64) occurrences.Remove(occurrences.Keys.First());
                        occurrences[key] = history = new();
                    }
                    var current = new Dictionary<(string, string), string>();
                    if (group.Count() > 1) history.Ambiguous = true;
                    // Two desktop files can expose exactly the same truncated
                    // source. On a list change Chromium may recycle even the
                    // button/child pair. Retire just that group, not neighbours.
                    if (history.Ambiguous && !history.Items.Keys.SequenceEqual(
                            group.Select(t => (t.Key, t.ChildKey))))
                        history.Items.Clear();
                    foreach (var tile in group)
                    {
                        var pair = (tile.Key, tile.ChildKey);
                        if (!history.Items.TryGetValue(pair, out var id))
                            id = SourceId(composer, source.Key, history.Ambiguous ? Fields.Token() : "single");
                        current[pair] = id;
                        result[tile.Key] = new(id, null);
                    }
                    history.Items = current;
                }
                foreach (var (key, binding) in result.ToArray())
                    if (binding.Proof == null && fileReceipts.TryGetValue((composer, binding.Id), out var proof))
                        result[key] = binding with { Proof = proof };
                if (Disk != null) AddDiskIds(composer, tiles, strip, partial, result);
                if (!partial && tiles.All(t => t.BySource && t.Source != null))
                {
                    // A duplicate may still reference the same upload. Wait for
                    // the settled list and never invalidate a not-yet-seen paste.
                    receipts.RemoveAll(r => r.Composer == composer && r.Seen && !groups.Any(g => g.Key == r.Key));
                    foreach (var k in fileReceipts.Keys.Where(k => k.Composer == composer &&
                        !result.Values.Any(v => v.Id == k.Id)).ToArray()) fileReceipts.Remove(k);
                    foreach (var k in occurrences.Keys.Where(k => k.Composer == composer &&
                        !groups.Any(g => g.Key == k.Key)).ToArray()) occurrences.Remove(k);
                }
            }
            return result;
        }
    }
}
