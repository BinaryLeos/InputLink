using System.Buffers.Binary;
using System.Globalization;
using System.IO;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;

namespace InputLink;

/// <summary>One device identity. Every connection has a new TLS session, nonce and outbound queue.</summary>
internal sealed class Wire : IDisposable
{
    private const int MaxFrame = 4 * 1024 * 1024;
    private const int HandshakeLimit = 4096;
    private static readonly UTF8Encoding StrictUtf8 = new(false, true);
    private readonly X509Certificate2 certificate;
    private readonly CancellationTokenSource lifetime = new();
    private volatile Session? active;

    private sealed class Session(CancellationTokenSource stop)
    {
        internal readonly CancellationTokenSource Stop = stop;
        internal readonly CancellationToken Token = stop.Token;
        internal readonly Channel<byte[]> Outbound = Channel.CreateBounded<byte[]>(
            new BoundedChannelOptions(96) { SingleReader = true });
    }

    internal string Id { get; }
    internal CancellationToken ControlLifetime => active?.Token ?? new CancellationToken(true);

    internal Task<string> AuthenticateDesktop(SslStream stream, CancellationToken token) =>
        Identity.AuthenticateAsync(stream, certificate, true, null, token);

    internal Wire(string directory)
    {
        certificate = Identity.Load(directory);
        Id = Identity.Fingerprint(certificate);
    }

    internal static string PairCode(string clientId, string serverId, string clientNonce, string serverNonce)
    {
        string input = $"InputLink/1/verify:{clientId}:{serverId}:{clientNonce}:{serverNonce}";
        byte[] digest = SHA256.HashData(Encoding.ASCII.GetBytes(input));
        uint digits = BinaryPrimitives.ReadUInt32BigEndian(digest) % 1_000_000;
        return digits.ToString("D6", CultureInfo.InvariantCulture);
    }

    private static string Commitment(string id, string nonce) =>
        Convert.ToHexStringLower(SHA256.HashData(Encoding.ASCII.GetBytes($"InputLink/1/commit:{id}:{nonce}")));

    private static string DeviceName(string name)
    {
        var clean = new StringBuilder();
        foreach (var rune in name.EnumerateRunes())
        {
            if (Rune.GetUnicodeCategory(rune) is UnicodeCategory.Control or UnicodeCategory.Format
                or UnicodeCategory.LineSeparator or UnicodeCategory.ParagraphSeparator) continue;
            if (clean.Length + rune.Utf16SequenceLength > 48) break;
            clean.Append(rune);
        }
        string value = clean.ToString().Trim();
        return value.Length == 0 ? "InputLink" : value;
    }

    internal bool Send(object body)
    {
        var session = active;
        if (session == null || session.Stop.IsCancellationRequested) return false;
        // Snapshot mutable objects before returning to the UI. Never wait for a network write.
        byte[] data = JsonSerializer.SerializeToUtf8Bytes(new { type = "data", body });
        if (data.Length <= MaxFrame && session.Outbound.Writer.TryWrite(data)) return true;
        // Losing a frame would silently break the editor's sequence numbers.
        try { session.Stop.Cancel(); } catch (ObjectDisposedException) { }
        return false;
    }

    internal async Task RunAsync(TcpClient client, bool server, string? expectedId, string localName,
        Func<string, bool> trusted, Func<string, string, string, CancellationToken, Task<bool>> confirm,
        Action<string, string> connected, Func<JsonElement, Task> message, CancellationToken token)
    {
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(token, lifetime.Token);
        client.NoDelay = true;
        using var tls = new SslStream(client.GetStream(), leaveInnerStreamOpen: true);
        string peerId, name;
        using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(stop.Token))
        {
            deadline.CancelAfter(12_000);
            try
            {
                peerId = await Identity.AuthenticateAsync(tls, certificate, server, expectedId, deadline.Token)
                    .ConfigureAwait(false);
                name = await HelloAsync(tls, peerId, localName, server, trusted(peerId), confirm, deadline)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (deadline.IsCancellationRequested && !stop.IsCancellationRequested)
            {
                throw new TimeoutException("连接或配对超时");
            }
        }

        stop.Token.ThrowIfCancellationRequested();
        var session = new Session(stop);
        Task writer = WriteLoopAsync(tls, session);
        active = session;
        try
        {
            connected(peerId, name);
            while (true)
            {
                JsonElement frame;
                using (var read = CancellationTokenSource.CreateLinkedTokenSource(stop.Token))
                {
                    read.CancelAfter(9_000);
                    frame = await ReadAsync(tls, MaxFrame, read.Token).ConfigureAwait(false);
                }
                stop.Token.ThrowIfCancellationRequested();
                string? type = frame.GetProperty("type").GetString();
                if (type == "ping") continue;
                if (type != "data" || !frame.TryGetProperty("body", out var body) ||
                    body.ValueKind != JsonValueKind.Object) throw new InvalidDataException("无效的连接帧");
                // Await delivery before reading more; at most one remote message awaits the UI.
                await message(body.Clone()).ConfigureAwait(false);
            }
        }
        finally
        {
            active = null;
            stop.Cancel();
            session.Outbound.Writer.TryComplete();
            try { await writer.ConfigureAwait(false); } catch (OperationCanceledException) { }
        }
    }

    private async Task<string> HelloAsync(SslStream tls, string peerId, string localName, bool server, bool known,
        Func<string, string, string, CancellationToken, Task<bool>> confirm, CancellationTokenSource deadline)
    {
        var token = deadline.Token;
        string nonce = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(32));
        await WriteAsync(tls, JsonSerializer.SerializeToUtf8Bytes(new
        {
            type = "hello", v = 1, name = DeviceName(localName), known, commit = Commitment(Id, nonce)
        }), token).ConfigureAwait(false);
        var hello = await ExpectAsync(tls, "hello", token).ConfigureAwait(false);
        if (hello.GetProperty("v").GetInt32() != 1) throw new InvalidDataException("对端协议版本不兼容");
        string name = DeviceName(hello.GetProperty("name").GetString() ?? throw new InvalidDataException());
        bool peerKnowsUs = hello.GetProperty("known").GetBoolean();
        if (known && peerKnowsUs) return name;

        await WriteAsync(tls, JsonSerializer.SerializeToUtf8Bytes(new { type = "reveal", nonce }), token)
            .ConfigureAwait(false);
        var reveal = await ExpectAsync(tls, "reveal", token).ConfigureAwait(false);
        string? other = reveal.GetProperty("nonce").GetString();
        if (other is not { Length: 64 } || !other.All(char.IsAsciiHexDigitLower) ||
            Commitment(peerId, other) != hello.GetProperty("commit").GetString())
            throw new AuthenticationException("配对信息不一致");
        string code = server ? PairCode(peerId, Id, other, nonce) : PairCode(Id, peerId, nonce, other);

        deadline.CancelAfter(90_000);
        // Wait for both decisions concurrently, so remote refusal closes the local dialog.
        using var decision = CancellationTokenSource.CreateLinkedTokenSource(token);
        var remote = ExpectAsync(tls, "accept", decision.Token);
        try
        {
            var local = confirm(peerId, name, code, decision.Token).WaitAsync(decision.Token);
            await Task.WhenAny(local, remote).ConfigureAwait(false);
            if (remote.IsCompleted) await remote.ConfigureAwait(false);
            if (!await local.ConfigureAwait(false)) throw new OperationCanceledException("已取消配对");
            await WriteAsync(tls, "{\"type\":\"accept\"}"u8.ToArray(), token).ConfigureAwait(false);
            await remote.ConfigureAwait(false);
        }
        finally
        {
            decision.Cancel();
            await ((Task)remote).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
        }
        return name;
    }

    private static async Task<JsonElement> ExpectAsync(SslStream tls, string type, CancellationToken token)
    {
        var frame = await ReadAsync(tls, HandshakeLimit, token).ConfigureAwait(false);
        if (frame.GetProperty("type").GetString() != type) throw new InvalidDataException("配对顺序不符");
        return frame;
    }

    private static async Task<JsonElement> ReadAsync(SslStream tls, int limit, CancellationToken token)
    {
        byte[] header = new byte[4];
        await tls.ReadExactlyAsync(header, token).ConfigureAwait(false);
        int count = BinaryPrimitives.ReadInt32BigEndian(header);
        if (count < 1 || count > limit) throw new InvalidDataException("连接帧长度无效");
        byte[] data = new byte[count];
        await tls.ReadExactlyAsync(data, token).ConfigureAwait(false);
        StrictUtf8.GetCharCount(data);
        var frame = JsonElement.Parse(data, new JsonDocumentOptions { AllowDuplicateProperties = false });
        if (frame.ValueKind != JsonValueKind.Object) throw new InvalidDataException("无效的连接帧");
        return frame;
    }

    private static async Task WriteAsync(SslStream tls, byte[] data, CancellationToken token)
    {
        byte[] header = new byte[4];
        BinaryPrimitives.WriteInt32BigEndian(header, data.Length);
        await tls.WriteAsync(header, token).ConfigureAwait(false);
        await tls.WriteAsync(data, token).ConfigureAwait(false);
    }

    private static async Task WriteLoopAsync(SslStream tls, Session session)
    {
        var token = session.Stop.Token;
        try
        {
            while (!token.IsCancellationRequested)
            {
                byte[] data;
                using (var idle = CancellationTokenSource.CreateLinkedTokenSource(token))
                {
                    idle.CancelAfter(2500);
                    try { data = await session.Outbound.Reader.ReadAsync(idle.Token).ConfigureAwait(false); }
                    catch (OperationCanceledException) when (!token.IsCancellationRequested)
                    {
                        data = "{\"type\":\"ping\"}"u8.ToArray();
                    }
                }
                using var write = CancellationTokenSource.CreateLinkedTokenSource(token);
                write.CancelAfter(9_000);
                await WriteAsync(tls, data, write.Token).ConfigureAwait(false);
            }
        }
        finally { session.Stop.Cancel(); }
    }

    public void Dispose()
    {
        lifetime.Cancel();
        certificate.Dispose();
        lifetime.Dispose();
    }
}
