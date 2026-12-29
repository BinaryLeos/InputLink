using System.Globalization;
using System.Text.Json.Serialization;

namespace InputLink;

internal enum PointerMode { Auto, Always, Off }
internal enum PointerShape { Ring, Arrow }

[JsonConverter(typeof(PointerSettingsConverter))]
internal readonly record struct PointerSettings(PointerMode Mode, PointerShape Shape, uint Rgb, int Size,
    int RingTransparency = 50)
{
    internal const int MinimumSize = 24, MaximumSize = 64;
    internal static PointerSettings Default => new(PointerMode.Auto, PointerShape.Ring, 0xff165b, 44);

    internal PointerSettings Normalized() => new(
        Enum.IsDefined(Mode) ? Mode : Default.Mode,
        Enum.IsDefined(Shape) ? Shape : Default.Shape,
        Rgb <= 0xffffff ? Rgb : Default.Rgb,
        Size is >= MinimumSize and <= MaximumSize ? Size : Default.Size,
        RingTransparency is >= 0 and <= 100 ? RingTransparency : Default.RingTransparency);
}

// A hand-edited option must not make the rest of a portable profile unreadable.
internal sealed class PointerSettingsConverter : JsonConverter<PointerSettings>
{
    // Enum.TryParse alone also accepts numeric strings and comma-separated flags.
    private static T Choice<T>(string? name, T fallback) where T : struct, Enum =>
        Enum.TryParse<T>(name, true, out var parsed) &&
        string.Equals(name, Enum.GetName(parsed), StringComparison.OrdinalIgnoreCase) ? parsed : fallback;

    public override PointerSettings Read(ref Utf8JsonReader reader, Type type, JsonSerializerOptions options)
    {
        using var document = JsonDocument.ParseValue(ref reader);
        var settings = PointerSettings.Default;
        if (document.RootElement.ValueKind != JsonValueKind.Object) return settings;
        foreach (var property in document.RootElement.EnumerateObject())
        {
            var value = property.Value;
            string? text = value.ValueKind == JsonValueKind.String ? value.GetString() : null;
            switch (property.Name.ToUpperInvariant())
            {
                case "MODE":
                    settings = settings with { Mode = Choice(text, PointerSettings.Default.Mode) };
                    break;
                case "SHAPE":
                    settings = settings with { Shape = Choice(text, PointerSettings.Default.Shape) };
                    break;
                case "RGB":
                    if (value.ValueKind == JsonValueKind.Number && value.TryGetUInt32(out uint rgb) ||
                        text is { Length: 7 } && text[0] == '#' && uint.TryParse(text.AsSpan(1),
                            NumberStyles.AllowHexSpecifier, CultureInfo.InvariantCulture, out rgb))
                        settings = settings with { Rgb = rgb };
                    break;
                case "SIZE":
                    if (value.ValueKind == JsonValueKind.Number && value.TryGetInt32(out int size))
                        settings = settings with { Size = size };
                    break;
                case "RINGTRANSPARENCY":
                    if (value.ValueKind == JsonValueKind.Number && value.TryGetInt32(out int transparency))
                        settings = settings with { RingTransparency = transparency };
                    break;
            }
        }
        return settings.Normalized();
    }

    public override void Write(Utf8JsonWriter writer, PointerSettings settings, JsonSerializerOptions options)
    {
        writer.WriteStartObject();
        writer.WriteString("Mode", settings.Mode.ToString());
        writer.WriteString("Shape", settings.Shape.ToString());
        writer.WriteString("Rgb", $"#{settings.Rgb:X6}");
        writer.WriteNumber("Size", settings.Size);
        writer.WriteNumber("RingTransparency", settings.RingTransparency);
        writer.WriteEndObject();
    }
}
