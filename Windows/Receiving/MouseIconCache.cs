using System.Security.Cryptography;

namespace InputLink;

// Owned by one mouse subscription. A background job can only populate the
// slot it was given. Removing a window or changing screens drops that slot.
internal sealed class MouseIconCache(Func<MouseIconSource, Func<bool>, byte[]?> windowIcon,
    Func<MouseScreen, MouseWindow, nint, Func<bool>, MouseBarIcon[]> taskbar, Func<long> now)
{
    private sealed record Image(string Id, byte[] Bytes)
    {
        internal static Image? Create(byte[]? pixels)
        {
            if (pixels?.Length != MouseIcons.Length) return null;
            for (int i = 0; i < pixels.Length; i += 4)
                if (pixels[i] != 0)
                    return new(Convert.ToHexStringLower(SHA256.HashData(pixels)), pixels);
            return null;
        }
    }

    private readonly record struct Button(MouseBarItem Item, Image Icon);
    private readonly record struct Key(MouseIconSource Source, MouseWindow? Bar);
    private sealed class Slot
    {
        internal volatile Image? Icon;
        internal volatile Button[]? Buttons;
        internal long NextRead;
    }

    private Dictionary<Key, Slot> visible = [];
    internal Task Windows { get; private set; } = Task.CompletedTask;
    internal Task Bars { get; private set; } = Task.CompletedTask;
    internal void Clear() => visible.Clear();

    // The caller holds the mouse lock. Only consult already decoded results
    // here; no cross-process or shell calls on the input or layout workers.
    internal Dictionary<string, byte[]> Decorate(MouseScreen screen, MouseWindow[] rows, Func<bool> live)
    {
        var next = new Dictionary<Key, Slot>();
        var images = new Dictionary<string, byte[]>();
        int remaining = 64;
        for (int i = 0; i < rows.Length; i++)
        {
            var row = rows[i];
            var source = row.Source;
            rows[i] = row with { Source = default };
            if (source.Handle == 0) continue;
            bool bar = row.Kind == "bar";
            var key = new Key(source, bar ? rows[i] : null);
            if (!visible.TryGetValue(key, out var slot)) slot = new();
            next[key] = slot;
            if (!bar && slot.Icon is { } icon)
            {
                rows[i] = rows[i] with { Icon = icon.Id };
                images.TryAdd(icon.Id, icon.Bytes);
            }
            if (bar && remaining > 0 && slot.Buttons is { Length: > 0 } buttons)
            {
                var items = new MouseBarItem[Math.Min(remaining, buttons.Length)];
                for (int n = 0; n < items.Length; n++)
                {
                    var button = buttons[n];
                    items[n] = button.Item;
                    images.TryAdd(button.Icon.Id, button.Icon.Bytes);
                }
                rows[i] = rows[i] with { Items = items };
                remaining -= items.Length;
            }
        }
        visible = next;
        if (Windows.IsCompleted) Windows = Schedule(false, screen, live);
        if (Bars.IsCompleted) Bars = Schedule(true, screen, live);
        return images;
    }

    private Task Schedule(bool bars, MouseScreen screen, Func<bool> live)
    {
        long started = now();
        var work = visible.Where(pair => pair.Key.Bar.HasValue == bars && pair.Value.NextRead <= started)
            .Reverse().OrderBy(pair => pair.Value.NextRead).Take(bars ? 1 : 12).ToArray();
        if (work.Length == 0) return Task.CompletedTask;
        bool Current() => live() && now() - started <= (bars ? 6000 : 1000);
        void Read()
        {
            foreach (var (key, slot) in work)
            {
                try
                {
                    if (!Current()) return;
                    if (key.Bar is { } bar)
                    {
                        var items = taskbar(screen, bar, key.Source.Handle, Current);
                        if (!Current()) return;
                        slot.Buttons = Buttons(bar, items);
                    }
                    else
                    {
                        var icon = Image.Create(windowIcon(key.Source, Current));
                        if (!Current()) return;
                        slot.Icon = icon;
                    }
                }
                catch (Exception)
                {
                    slot.Icon = null;
                    slot.Buttons = null;
                }
                slot.NextRead = now() + (bars ? 1000 : 2500);
            }
        }
        // UI Automation runs on a separate MTA. Only one shell scan may
        // be outstanding, even when the mouse subscription is renewed.
        return bars ? Task.Factory.StartNew(Read, CancellationToken.None,
            TaskCreationOptions.LongRunning, TaskScheduler.Default) : Task.Run(Read);
    }

    private static Button[] Buttons(MouseWindow bar, MouseBarIcon[] entries)
    {
        var result = new List<Button>();
        foreach (var entry in entries)
        {
            if (entry.Left < bar.Left || entry.Top < bar.Top || entry.Left >= entry.Right || entry.Top >= entry.Bottom ||
                entry.Right > bar.Right || entry.Bottom > bar.Bottom || Image.Create(entry.Pixels) is not { } image) continue;
            result.Add(new(new(entry.Left, entry.Top, entry.Right, entry.Bottom, image.Id), image));
            if (result.Count == 64) break;
        }
        return result.OrderBy(button => button.Item.Top).ThenBy(button => button.Item.Left).ToArray();
    }
}
