using System.Security.Cryptography;
using Pin = InputLink.PastedImage.Pin;

namespace InputLink;

internal sealed partial class DraftImages
{
    // Shared only within one authenticated connection. Idle/ready can
    // replace a cache, but must not turn a known collision back into a hit.
    // No persistence, text, image bytes, raw source, or control IDs here.
    internal sealed class DiskConflicts
    {
        private readonly HashSet<string> conflicts = [];
        private readonly Dictionary<string, string> fileProofs = [];

        internal bool Observe(string id, bool duplicate, string? fileProof)
        {
            lock (conflicts)
            {
                if (conflicts.Contains(id)) return true;
                // Fail closed for truncated sources on saturation. Evicting
                // conflicts would silently re-enable previously unsafe IDs.
                if (conflicts.Count >= 512) return true;
                if (fileProof != null)
                {
                    if (fileProofs.TryGetValue(id, out var previous)) duplicate |= previous != fileProof;
                    else
                    {
                        if (fileProofs.Count >= 256) fileProofs.Remove(fileProofs.Keys.First());
                        fileProofs[id] = fileProof;
                    }
                }
                if (duplicate) conflicts.Add(id);
                return duplicate;
            }
        }
    }

    internal sealed partial class PinnedCache
    {
        private DiskConflicts? Disk { get; init; }
        internal bool DiskCache => Disk != null;
        private string? stripComposer;
        private Pin[]? stripPins;
        private readonly Dictionary<Pin, string> stripPrefixes = [];
        // A conflicting prefix cannot address an in-memory detail either.
        // Only the immediately preceding verified occurrence may survive.
        private sealed record ConflictedStrip(string Composer, Pin[] Order)
        {
            internal readonly Dictionary<Pin, (string Key, string Id)> Visible = [];
        }
        private ConflictedStrip? lastConflicts;

        private void ResetStrip()
        {
            stripComposer = null;
            stripPins = null;
            stripPrefixes.Clear();
        }

        // This ID is for lookup only. It never authenticates a command or
        // identifies a live target. Key already includes the PNG marker when
        // one is present, even without a receipt after a fresh connection.
        private static string DiskId(string key) => Convert.ToHexStringLower(
            SHA256.HashData(Encoding.UTF8.GetBytes("InputLink/disk-cache/v1/" + key)));

        private void AddDiskIds(string composer, Tile[] tiles, Pin[]? strip, bool partial,
            Dictionary<string, Binding> bindings)
        {
            // Two disjoint scroll positions may expose two different cards
            // with the same prefix. Join those observations only while the
            // UIA list itself, including its clipped children, is unchanged.
            if (stripComposer != composer || (strip == null ? !partial : stripPins == null || !stripPins.SequenceEqual(strip)))
            {
                ResetStrip();
                stripComposer = composer;
                stripPins = strip;
            }
            // An intervening failed read can't contribute to the last stable
            // strip. It also can't erase earlier evidence of a clipped card.
            var prefixes = strip == null ? new Dictionary<Pin, string>() : stripPrefixes;
            var valid = tiles.Where(t => t is { BySource: true, Position: -1, Source: not null } &&
                bindings.ContainsKey(t.Key) && t.Key.Length > 0 && t.ChildKey.Length > 0 &&
                (strip == null || strip.Contains(new Pin(t.Key, t.ChildKey))) &&
                tiles.Count(other => other.Key == t.Key) == 1 &&
                tiles.Count(other => other.ChildKey == t.ChildKey) == 1).ToArray();
            foreach (var tile in valid)
            {
                var pin = new Pin(tile.Key, tile.ChildKey);
                if (tile.Source!.Complete == null) prefixes[pin] = tile.Source.Key;
                else prefixes.Remove(pin);
            }
            var prior = lastConflicts;
            lastConflicts = null;
            foreach (var group in valid.GroupBy(tile => tile.Source!.Key))
            {
                var id = DiskId(group.Key);
                var source = group.First().Source!;
                bool conflict = false;
                if (source.Complete == null)
                {
                    // A receipt for an unmodified file proves the full bytes.
                    // The same exposed prefix with a different file digest is
                    // unsafe even when the two files were never side by side.
                    string? fileProof = source.Marker == null
                        ? bindings[group.First().Key].Proof?.ContentSha256 : null;
                    conflict = Disk!.Observe(id, prefixes.Values.Count(k => k == group.Key) > 1, fileProof);
                }
                if (!conflict)
                {
                    foreach (var tile in group)
                        bindings[tile.Key] = bindings[tile.Key] with { DiskId = id };
                    continue;
                }
                // An attachment can disappear while its button is reused by
                // a neighbour. Never inherit the old single-source ID or a
                // receipt for indistinguishable bytes after a list change.
                lastConflicts ??= new(composer, strip ?? tiles.Select(t => new Pin(t.Key, t.ChildKey)).ToArray());
                bool continuous = prior?.Composer == composer && prior.Order.SequenceEqual(lastConflicts.Order);
                foreach (var tile in group)
                {
                    var pin = new Pin(tile.Key, tile.ChildKey);
                    string occurrence = continuous && prior!.Visible.TryGetValue(pin, out var old) && old.Key == group.Key
                        ? old.Id : SourceId(composer, group.Key, Fields.Token());
                    lastConflicts.Visible[pin] = (group.Key, occurrence);
                    bindings[tile.Key] = new(occurrence, null, id, true);
                }
            }
        }
    }
}
