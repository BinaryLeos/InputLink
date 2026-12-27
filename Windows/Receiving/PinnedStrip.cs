namespace InputLink;

internal sealed partial class DraftImages
{
    internal sealed partial class PinnedCache
    {
        // UIA providers can recycle buttons by index. Keep the attachment's
        // display identity separate from the live target used for actions.
        // The stable snapshot contains only opaque identifiers and digests.
        private sealed record Node(string Button, string Child, string Pixels, string Paint, string? Verified = null)
        {
            internal bool Has(string pixels) => Pixels == pixels || Verified == pixels;
        }
        internal sealed record Label(string Slot, string Render, bool Withhold = false);
        private sealed record Instance(Node Node, Label Label, string Anchor, string Original);
        private sealed class Strip
        {
            internal Instance[] Stable = [];
            internal Instance[]? Uploads;
            internal string? Removed;
            internal string Generation = Fields.Token();
        }
        private readonly Dictionary<string, Strip> strips = [];

        internal void Removed(string composer, Tile tile)
        {
            lock (renders)
            {
                var button = Slot(composer, tile.Key);
                if (strips.TryGetValue(composer, out var strip))
                {
                    // A new verified upload can be visible and actionable
                    // before the ordinary stability timer has elapsed.
                    if (strip.Uploads is { } uploads && uploads.Any(t => t.Node.Button == button &&
                        t.Node.Child == Slot(button, tile.ChildKey) && t.Node.Paint == tile.RenderId))
                        strip.Stable = uploads;
                    else strip.Uploads = null;
                    strip.Removed = button;
                }
                ForgetOrigins(o => o.Composer == composer && o.Slot == button);
                ForgetViews(v => v.Composer == composer && v.Slot == button);
            }
        }

        // Only a whole, ordered single insertion or deletion can transfer an
        // identity across controls. No nearest-neighbour or position lookup.
        private static int SingleGap(Node[] longer, Node[] shorter, string? removed)
        {
            if (longer.Length != shorter.Length + 1 || shorter.Length == 0) return -1;
            // Remove verified every surviving button and image child. A
            // temporary repaint may hide a receipt, never erase it. A new
            // paint still needs to pass Render to display the original.
            if (removed != null && longer.Where(t => t.Button != removed)
                .Select(t => (t.Button, t.Child)).SequenceEqual(shorter.Select(t => (t.Button, t.Child))))
                return Array.FindIndex(longer, t => t.Button == removed);
            int found = -1;
            for (int gap = 0; gap < longer.Length; gap++)
            {
                if (removed != null && longer[gap].Button != removed) continue;
                int i = 0;
                for (; i < shorter.Length; i++)
                {
                    var prior = longer[i < gap ? i : i + 1];
                    var next = shorter[i];
                    if (next.Button == prior.Button && next.Child == prior.Child &&
                        next.Paint == prior.Paint && (removed != null ||
                        longer.Count(t => t.Pixels == next.Pixels) == 1)) continue;
                    // A hover may be the last stable paint before removal.
                    // If the control changes, require an exact, unique RGB
                    // digest from that snapshot or a verified original.
                    string? pixels = prior.Has(next.Pixels) ? next.Pixels :
                        next.Has(prior.Pixels) ? prior.Pixels : null;
                    if (pixels == null || longer.Count(t => t.Has(pixels)) != 1 ||
                        shorter.Count(t => t.Has(pixels)) != 1) break;
                    // Require evidence of a surviving UIA object. An entirely
                    // different strip of similar-looking images is not proof.
                    if (!longer.Any(t => t.Button == next.Button)) break;
                }
                if (i != shorter.Length) continue;
                if (found != -1) return -1;
                found = gap;
            }
            return found;
        }

        // The receiver has acknowledged this exact removal. Some controls
        // can be recycled by index before the next scan. Require the whole
        // prefix of physical controls, all distinct original uploads, and
        // a one-to-one check of every remaining capture, in order.
        private static int UploadedGap(Node[] before, Node[] after, string removed,
            Origin[] receipts, Tile[] tiles, Dictionary<string, Raster> captures)
        {
            int gap = Array.FindIndex(before, t => t.Button == removed);
            if (gap < 0 || before.Length != after.Length + 1 || receipts.Length != after.Length ||
                before.Select(t => t.Pixels).Distinct().Count() != before.Length ||
                after.Select(t => t.Pixels).Distinct().Count() != after.Length) return -1;
            for (int i = 0; i < after.Length; i++)
            {
                if (after[i].Button != before[i].Button || after[i].Child != before[i].Child ||
                    !captures.TryGetValue(tiles[i].Key, out var capture)) return -1;
                var expected = before[i < gap ? i : i + 1];
                var matches = receipts.Where(o => o.Original?.UploadRounding(capture) == true).ToArray();
                if (matches.Length != 1 || matches[0].Child != expected.Child || matches[0].Render != expected.Paint)
                    return -1;
                if (i >= gap && (matches[0].Original!.Left is not int left ||
                    capture.Left is not int now || now >= left)) return -1;
            }
            return gap;
        }

        internal Label[]? Display(string composer, Tile[] tiles, bool partial, Func<bool> live,
            Dictionary<string, Raster>? captures = null)
        {
            if (!SourceCache || tiles.Length > 8 || tiles.Any(t => t.Position != -1 ||
                t.ChildKey.Length == 0 || string.IsNullOrEmpty(t.Pixels) || t.RenderId == null)) return null;
            var nodes = tiles.Select(t => {
                string key = Slot(composer, t.Key);
                return new Node(key, Slot(key, t.ChildKey), t.Pixels!, t.RenderId!);
            }).ToArray();
            lock (renders)
            {
                if (!live()) return null;
                if (!strips.TryGetValue(composer, out var strip))
                {
                    if (strips.Count >= 8) strips.Remove(strips.Keys.First());
                    strips[composer] = strip = new();
                }
                var old = strip.Stable;
                bool shrinking = nodes.Length < old.Length;
                var priorNodes = old.Select(t =>
                {
                    var n = t.Node;
                    var reference = viewed.Find(v => v.Source == n.Child && v.Id == n.Paint)?.Pixels ??
                        origins.Find(o => o.Child == n.Child && o.Render == n.Paint)?.Pixels;
                    return n with { Verified = reference };
                }).ToArray();
                int removed = partial ? -1 : SingleGap(priorNodes, nodes, strip.Removed);
                int inserted = partial ? -1 : SingleGap(nodes, priorNodes, null);
                var next = new Instance[nodes.Length];
                // Move all receipts from the *old* set in one transaction.
                // In-place updates could overwrite the next survivor.
                var priorProofs = origins.Where(o => o.Composer == composer).ToArray();
                if (!partial && removed < 0 && strip.Removed != null && strip.Uploads != null && captures != null)
                    removed = UploadedGap(priorNodes, nodes, strip.Removed, priorProofs, tiles, captures);
                var moved = new List<Origin>();
                var movedViews = new List<ReferenceImage>();
                var replaced = new HashSet<string>();
                for (int i = 0; i < nodes.Length; i++)
                {
                    var node = nodes[i];
                    var previous = old.FirstOrDefault(t => t.Node.Button == node.Button && t.Node.Child == node.Child);
                    // An unchanged button *at the same index* can be a
                    // recycled container for an identical later picture.
                    bool ambiguous = shrinking && strip.Removed == null && node.Button == old[i].Node.Button &&
                        old.Skip(i + 1).Any(t => t.Node.Pixels == node.Pixels) &&
                        old.Count(t => t.Node.Pixels == node.Pixels) > nodes.Count(t => t.Pixels == node.Pixels) &&
                        old.Count(t => t.Node.Pixels == node.Pixels) > 1;
                    bool recycled = inserted == i && previous != null;
                    if (removed >= 0) previous = old[i < removed ? i : i + 1];
                    if (inserted >= 0) previous = i == inserted ? null : old[i < inserted ? i : i - 1];
                    bool movedNode = previous != null &&
                        (previous.Node.Button != node.Button || previous.Node.Child != node.Child);
                    bool reset = recycled || shrinking && removed < 0 && (ambiguous || strip.Removed == node.Button ||
                        previous != null && previous.Node.Paint != node.Paint && previous.Node.Pixels != node.Pixels);
                    if (reset) previous = null;
                    if (previous == null)
                    {
                        var slot = Slot(strip.Generation, node.Child);
                        if (reset) slot = Slot(slot, "unverified");
                        var label = new Label(slot, Slot(slot, node.Paint), reset && partial);
                        next[i] = new(node, label, node.Paint, label.Render);
                    }
                    else if (movedNode)
                    {
                        next[i] = new(node, previous.Label, node.Paint, previous.Label.Render);
                        var origin = priorProofs.FirstOrDefault(o => o.Slot == previous.Node.Button &&
                            o.Child == previous.Node.Child && o.Render == previous.Node.Paint);
                        if (origin != null)
                            moved.Add(new(composer, node.Button, node.Child, node.Paint, Detail(composer, tiles[i]),
                                origin.Proof, node.Pixels, origin.Original));
                        var opened = viewed.Find(v => v.Source == previous.Node.Child && v.Id == previous.Node.Paint);
                        if (opened != null && (opened.Pixels == node.Pixels || previous.Node.Pixels == node.Pixels))
                            movedViews.Add(opened with { Slot = node.Button, Source = node.Child, Id = node.Paint });
                    }
                    else
                    {
                        string render = node.Paint == previous.Anchor ? previous.Original : Slot(previous.Label.Slot, node.Paint);
                        next[i] = previous with { Node = node, Label = new(previous.Label.Slot, render) };
                    }
                    if (!partial && (movedNode || reset)) replaced.Add(node.Button);
                }
                if (strip.Removed == null)
                {
                    // Even a provisional list is a complete upload receipt
                    // set if every active transfer appears exactly once.
                    strip.Uploads = nodes.Length >= 2 && nodes.Length == priorProofs.Length &&
                        nodes.Length >= old.Length && nodes.Select(n => n.Button).Distinct().Count() == nodes.Length &&
                        priorProofs.Select(o => o.Proof.ContentSha256).Distinct().Count() == nodes.Length &&
                        next.All(t => !t.Label.Withhold && priorProofs.Any(o => o.Original != null &&
                            o.Child == t.Node.Child && o.Render == t.Node.Paint)) ? next : null;
                }
                if (!partial)
                {
                    // Transfer ownership before clearing displaced slots.
                    // A shift to the right can overwrite a later source.
                    origins.RemoveAll(o => moved.Any(m => m.Proof.Transfer == o.Proof.Transfer));
                    ForgetOrigins(o => o.Composer == composer && (replaced.Contains(o.Slot) ||
                        !nodes.Any(n => n.Button == o.Slot && n.Child == o.Child)));
                    viewed.RemoveAll(v => movedViews.Any(m => ReferenceEquals(m.Sample, v.Sample)));
                    ForgetViews(v => v.Composer == composer && (replaced.Contains(v.Slot) ||
                        !nodes.Any(n => n.Button == v.Slot && n.Child == v.Source)));
                    viewed.AddRange(movedViews);
                    origins.AddRange(moved);
                    if (shrinking || inserted >= 0) strip.Generation = Fields.Token();
                    strip.Stable = next;
                    if (strip.Removed != null) strip.Uploads = null;
                    strip.Removed = null;
                }
                return next.Select(n => n.Label).ToArray();
            }
        }
    }
}
