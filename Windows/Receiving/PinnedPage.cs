using System.Security.Cryptography;
using Pin = InputLink.PastedImage.Pin;

namespace InputLink;

internal sealed partial class DraftImages
{
    // A strip describes order, never image content. Even the same button and
    // child can be reused for a different image by the next composer render.
    internal sealed record Strip(string Id, Pin[] Pins)
    {
        internal static Strip? Describe(string composer, string scope, Pin[]? controls, Tile[] visible)
        {
            if (controls == null || controls.Length > 64 || visible.Length > 8 ||
                controls.Any(p => string.IsNullOrEmpty(p.Button) || string.IsNullOrEmpty(p.Child)) ||
                controls.Select(p => p.Button).Distinct().Count() != controls.Length ||
                controls.Select(p => p.Child).Distinct().Count() != controls.Length) return null;
            int previous = -1;
            foreach (var row in visible)
            {
                int index = Array.IndexOf(controls, new Pin(row.Key, row.ChildKey));
                if (!row.BySource || row.Position != -1 || index <= previous) return null;
                previous = index;
            }
            // Composer includes a private, per-cache random prefix. Neither
            // the runtime IDs nor the PID/window geometry leave this process.
            var order = new StringBuilder($"InputLink/strip/v1/{composer}/{scope}/");
            foreach (var p in controls)
                order.Append(p.Button.Length).Append(':').Append(p.Button)
                    .Append(p.Child.Length).Append(':').Append(p.Child);
            return new(Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(order.ToString())))[..32],
                controls);
        }

        internal bool Accepts(JsonElement msg, Stamp now, int index)
        {
            string request = msg.Str("request");
            return index >= 0 && index < Pins.Length && index == msg.Num("index") &&
                msg.Str("type") == "pinnedPage" && msg.Str("stripId") == Id &&
                now.PinnedScope.Length > 0 && msg.Str("pinnedScope") == now.PinnedScope &&
                msg.Str("lease") == now.Lease && msg.Str("id") == now.Ticket &&
                msg.Str("epoch") == now.Epoch && msg.Num("revision") == now.Revision &&
                Guid.TryParseExact(request, "D", out var token) && token != Guid.Empty && request == token.ToString("D");
        }
    }

    // The receive worker owns page requests. Retire outstanding captures
    // before a user-initiated scroll. Always republish after a request, even
    // when the requested tile was already in view on the desktop.
    internal bool Page(JsonElement msg, Stamp current, Func<Pin[], int, bool> reveal)
    {
        var watch = active;
        int index = msg.Num("index");
        if (watch?.Last?.Page is not { } page || watch.Latest != current ||
            !page.Accepts(msg, current, index)) return false;
        // Retain only the page grant for a newer swipe arriving before
        // repaint. Old image actions must wait for visible sources again.
        var next = new Watch(current) { Last = new("", [], true, null, page) };
        if (Interlocked.CompareExchange(ref active, next, watch) != watch) return false;
        if (!reveal(page.Pins, index)) return false;
        next.Preferred = page.Pins[index];
        return true;
    }
}
