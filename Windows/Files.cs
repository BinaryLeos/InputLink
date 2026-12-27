using Microsoft.Win32;
using System.Security.Cryptography;

namespace InputLink;

// A system file picker can outlive an Android idle connection. A new lease may
// recognize the prior field, never resume bytes or inherit the old edit ticket.
internal sealed class FileTarget
{
    private string peer = "", field = "", key = "";
    private DateTime expires;
    private readonly Dictionary<string, string> pictures = [];

    // No pixels or file paths survive a picker round-trip. A transfer may
    // only match the same peer and editor, with a unique verified fingerprint.
    internal void Remember(string scope, string fingerprint, string transfer)
    {
        lock (this)
        {
            if (scope == "" || scope != key || expires != DateTime.MaxValue ||
                !Guid.TryParseExact(transfer, "D", out _)) return;
            if (pictures.Count >= 8 && !pictures.ContainsKey(fingerprint)) pictures.Remove(pictures.Keys.First());
            pictures[fingerprint] = transfer;
        }
    }

    internal string Recall(string scope, string fingerprint)
    {
        lock (this) return scope != "" && key == scope && expires == DateTime.MaxValue
            ? pictures.GetValueOrDefault(fingerprint, "") : "";
    }

    public string Offer(string device, string? focus)
    {
        lock (this)
        {
            if (focus == null)
            {
                pictures.Clear();
                peer = field = key = "";
                return "";
            }
            if (peer != device || field != focus || DateTime.UtcNow >= expires)
            {
                pictures.Clear();
                key = Fields.Token();
            }
            peer = device;
            field = focus;
            expires = DateTime.MaxValue;
            return key;
        }
    }

    public void Suspend(string device)
    {
        lock (this)
            if (peer == device && expires == DateTime.MaxValue)
                expires = DateTime.UtcNow.AddMinutes(3);
    }
}

// Never open a received file. A draft paste or user-initiated drag can stage a temporary copy.
internal sealed record ReceivedFile(string Name, byte[] Data)
{
    public const int Max = 32 * 1024 * 1024;
    public const int Block = 128 * 1024;
    public DateTime Expiry { get; } = DateTime.UtcNow.AddMinutes(30);
    public override string ToString() => "ReceivedFile";
}

// The digest names the original bytes supplied by this phone. It is not
// a digest of Chromium's resized thumbnail, or an image action credential.
internal sealed record ImageSourceProof(string Transfer, string ContentSha256)
{
    public override string ToString() => nameof(ImageSourceProof);

    internal static ImageSourceProof? From(JsonElement offer, ReceivedFile file)
    {
        var transfer = offer.Str("transfer");
        if (!offer.Flag("draft") ||
            !Guid.TryParseExact(transfer, "D", out var token) || token == Guid.Empty ||
            transfer != token.ToString("D") || !DraftFiles.Allowed(file.Name)) return null;
        var extension = Path.GetExtension(file.Name).ToLowerInvariant();
        var bytes = file.Data.AsSpan();
        bool image = offer.Str("mime").ToLowerInvariant() switch
        {
            "image/jpeg" => extension is ".jpg" or ".jpeg" && bytes.StartsWith(new byte[] { 255, 216, 255 }),
            "image/png" => extension == ".png" && bytes.StartsWith(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 }),
            _ => false
        };
        return image ? new(transfer, Convert.ToHexStringLower(SHA256.HashData(bytes))) : null;
    }
}

internal sealed class IncomingFile(string id, JsonElement offer, Func<object, bool> send,
    bool sourceCache = false) : IDisposable
{
    private readonly string transfer = offer.Str("transfer");
    internal ImageSourceProof? Source { get; private set; }
    internal bool PastePixels => Source != null && offer.Flag("sourceImage");
    private bool tracking;
    private string? uploadDiskId;
    // The phone waits for a matching strip only when we can actually
    // observe this paste. A completed byte transfer alone is insufficient.
    internal void Track(PastedImage pending) => tracking = ReferenceEquals(pending.Proof, Source);
    internal void Track(ImageSourceProof proof, string? diskId = null)
    {
        tracking = ReferenceEquals(proof, Source);
        uploadDiskId = tracking && PastePixels && diskId is { Length: 64 } && diskId.All(char.IsAsciiHexDigitLower)
            ? diskId : null;
    }
    internal string? ImageTransfer => offer.Str("mime").StartsWith("image/", StringComparison.OrdinalIgnoreCase)
        ? transfer : null;
    private readonly int size = offer.Num("size", -2);
    private readonly MemoryStream bytes = new();
    private DateTime until;
    public bool Expired => DateTime.UtcNow > until;
    public void Dispose() => bytes.Dispose();

    public bool Handle(JsonElement m, Func<ReceivedFile, bool, string> deliver)
    {
        bool Result(string result)
        {
            if (result == "draft" && tracking && Source is { } source)
            {
                if (uploadDiskId != null)
                    send(new { type = "fileResult", id, transfer, result, contentSha256 = source.ContentSha256,
                        diskId = uploadDiskId });
                else send(new { type = "fileResult", id, transfer, result, contentSha256 = source.ContentSha256 });
            }
            else send(new { type = "fileResult", id, transfer, result });
            return true;
        }
        if (!transfer.Ticket()) return true;
        if (m.Str("transfer") != transfer) return false;
        if (size is < -1 or 0 or > ReceivedFile.Max) return Result("failed");
        switch (m.Str("type"))
        {
            case "fileCancel": return true;
            case "fileOffer" when bytes.Length == 0: break;
            case "fileBlock":
                if (m.Num("offset") != bytes.Length || !m.TryGetProperty("data", out var data) ||
                    data.ValueKind != JsonValueKind.String || Expired) return Result("failed");
                string encoded = data.GetString()!;
                if (encoded == "")
                {
                    if (bytes.Length == 0 || size >= 0 && bytes.Length != size) return Result("failed");
                    var safe = new string(offer.Str("name").Where(c => !Path.GetInvalidFileNameChars().Contains(c)
                        && !char.IsControl(c) && char.GetUnicodeCategory(c) != System.Globalization.UnicodeCategory.Format)
                        .Take(120).ToArray()).Trim(' ', '.');
                    var file = new ReceivedFile(safe == "" ? "InputLink.bin" : safe, bytes.ToArray());
                    if (sourceCache) Source = ImageSourceProof.From(offer, file);
                    return Result(deliver(file, offer.Flag("draft")));
                }
                if (encoded.Length > 174764) return Result("failed");
                byte[] block;
                try { block = Convert.FromBase64String(encoded); }
                catch (FormatException) { return Result("failed"); }
                if (block.Length is 0 or > ReceivedFile.Block || bytes.Length + block.Length > ReceivedFile.Max ||
                    size >= 0 && bytes.Length + block.Length > size) return Result("failed");
                bytes.Write(block);
                break;
            default: return Result("failed");
        }
        until = DateTime.UtcNow.AddSeconds(30);
        return !send(new { type = "fileNext", id, transfer, offset = bytes.Length });
    }
}

internal sealed class OutgoingFile : IDisposable
{
    private readonly FileStream file;
    private readonly Func<object, bool> send;
    private readonly string transfer = Fields.Token();
    private readonly string id;
    private readonly long size;
    private bool ended;
    private DateTime until;
    public bool Expired => DateTime.UtcNow > until;
    public string Id => id;

    public OutgoingFile(InputSession session, string path, Func<object, bool> send)
    {
        this.send = send;
        id = session.Ticket;
        var ext = Path.GetExtension(path).ToLowerInvariant();
        string mime = ext switch
        {
            ".jpg" or ".jpeg" => "image/jpeg", ".png" => "image/png", ".gif" => "image/gif",
            ".webp" => "image/webp", ".heic" => "image/heic", ".txt" => "text/plain",
            ".pdf" => "application/pdf", ".zip" => "application/zip", ".mp4" => "video/mp4",
            _ => Registry.GetValue(@"HKEY_CLASSES_ROOT\" + ext, "Content Type", null) as string ?? "application/octet-stream"
        };
        if (!session.Relay && session.Accept is { } types && !types.Any(t =>
            t == "*/*" || t == mime || t == mime.Split('/')[0] + "/*"))
            throw new InvalidDataException("该输入框不支持此文件类型");
        file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 4096, true);
        try
        {
            size = file.Length;
            if (size is <= 0 or > ReceivedFile.Max) throw new InvalidDataException("请选择非空且不超过 32 MiB 的文件");
            until = DateTime.UtcNow.AddSeconds(30);
            if (!send(new { type = "fileOffer", id, transfer, name = Path.GetFileName(path), size, mime }))
                throw new IOException();
        }
        catch { file.Dispose(); throw; }
    }

    public async Task<string?> HandleAsync(JsonElement m)
    {
        if (m.Str("id") != id || m.Str("transfer") != transfer) return null;
        if (m.Str("type") == "fileResult")
            return m.Str("result") switch
            {
                "ok" when ended => "接收端应用已接受请求",
                "stored" when ended => "已传到接收端，请在接收端处理附件",
                "unsupported" => "该输入框不支持此文件",
                _ => "接收端未能添加附件"
            };
        if (m.Str("type") == "fileCancel") return "对端已取消接收";
        if (m.Str("type") != "fileNext" || ended || m.Num("offset") != file.Position) return "传输已取消";
        long offset = file.Position;
        var block = new byte[Math.Min(ReceivedFile.Block, size - offset)];
        await file.ReadExactlyAsync(block);
        if (disposed) return "传输已取消";
        ended = block.Length == 0;
        until = DateTime.UtcNow.AddSeconds(30);
        return send(new { type = "fileBlock", id, transfer, offset, data = Convert.ToBase64String(block) })
            ? null : "传输已中断";
    }
    private bool disposed;
    public void Cancel()
    {
        if (!disposed) send(new { type = "fileCancel", id, transfer });
        Dispose();
    }
    public void Dispose() { disposed = true; file.Dispose(); }
}
