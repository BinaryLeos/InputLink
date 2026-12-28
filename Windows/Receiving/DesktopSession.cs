using System.Net.Security;

namespace InputLink;

// An opt-in belongs to one paired connection and one local monitor. A stream also needs
// a live foreground lease, an empty editor, the current mouse ticket and a one-use token.
internal sealed class DesktopSession(Wire wire, string peer, Func<object, bool> send,
    Func<string, string, MouseScreen?> current, Action changed,
    Func<DesktopSession.Grant, DesktopFormat, IDesktopSource>? testSource = null)
{
    internal sealed record Grant(MouseScreen Screen, string Device);
    private sealed class Request(Grant grant, string lease, string id, string token, bool low)
    {
        internal readonly Grant Grant = grant;
        internal readonly string Lease = lease, Id = id, Token = token;
        internal readonly bool Low = low;
        internal readonly CancellationTokenSource Stop = new();
        internal readonly long Created = Environment.TickCount64;
        internal bool Claimed;
    }

    private readonly object gate = new();
    private readonly CancellationToken control = wire.ControlLifetime;
    private volatile Grant? allowed;
    private volatile Request? pending;
    private string subscription = "";
    private int opening;
    internal bool Enabled => allowed != null;
    internal bool Streaming => pending?.Claimed == true;

    internal void Subscribe(string lease, bool supports)
    {
        lock (gate)
        {
            Cancel();
            subscription = supports ? lease : "";
            Access();
        }
    }

    internal void Configure(Grant? next)
    {
        lock (gate)
        {
            if (allowed == next) return;
            allowed = next;
            Cancel();
            Access();
            changed();
        }
    }

    private void Access()
    {
        if (subscription != "") send(new { type = "desktopAccess", lease = subscription, allowed = Enabled });
    }

    private void Status(Request request, string state) =>
        send(new { type = "desktopStatus", lease = request.Lease, id = request.Id, token = request.Token, state });

    internal void Cancel()
    {
        lock (gate)
        {
            if (pending is not { } old) return;
            pending = null;
            _ = old.Stop.CancelAsync();
            Status(old, "gone");
            changed();
        }
    }

    internal void Receive(JsonElement message)
    {
        string id = message.Str("id"), lease = message.Str("lease"), token = message.Str("token");
        if (message.Str("type") != "desktop" || !id.Ticket() || !lease.Ticket() ||
            !Guid.TryParseExact(token, "N", out _) || message.EnumerateObject().Count() != 6) return;
        if (!message.Flag("start"))
        {
            lock (gate)
                if (pending is { } job && job.Token == token && job.Id == id && job.Lease == lease) Cancel();
            return;
        }

        var grant = allowed;
        if (grant == null) return;
        var screen = current(lease, id); // never take the mouse lock while holding gate
        lock (gate)
        {
            if (subscription != lease || allowed != grant) return;
            var request = new Request(grant, lease, id, token, message.Flag("low"));
            if (screen != grant.Screen)
            {
                Status(request, screen == null ? "gone" : "other");
                return;
            }
            Cancel();
            pending = request;
            Status(request, "ready");
        }
    }

    // Only a pending request admits a second mTLS handshake on the existing listening port.
    // Even a previously paired device cannot attach to another device's desktop channel.
    internal bool Accept(TcpClient client)
    {
        var job = pending;
        if (control.IsCancellationRequested || job == null || job.Claimed || Environment.TickCount64 - job.Created > 6000 ||
            Interlocked.CompareExchange(ref opening, 1, 0) != 0) return false;
        _ = Task.Run(() => Serve(client, job));
        return true;
    }

    private async Task Serve(TcpClient client, Request job)
    {
        bool claimed = false;
        try
        {
            using var connection = client;
            client.NoDelay = true;
            client.SendBufferSize = 64 * 1024;
            using var tls = new SslStream(client.GetStream(), true);
            using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(job.Stop.Token, control);
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token))
            {
                timeout.CancelAfter(4000);
                if (await wire.AuthenticateDesktop(tls, timeout.Token) != peer) return;
                byte[] proof = new byte[36];
                await tls.ReadExactlyAsync(proof, timeout.Token);
                if (Encoding.ASCII.GetString(proof) != "ILV1" + job.Token) return;
            }
            lock (gate)
            {
                if (job != pending || job.Claimed || allowed != job.Grant) return;
                claimed = job.Claimed = true;
                Interlocked.Exchange(ref opening, 0);
                changed();
            }
            bool Active() => job == pending && !lifetime.IsCancellationRequested &&
                current(job.Lease, job.Id) == job.Grant.Screen;
            var stream = new DesktopStream(job.Grant.Screen, job.Low, Active,
                size => testSource?.Invoke(job.Grant, size) ??
                    new DesktopSource(job.Grant.Screen, job.Grant.Device, size));
            await Task.Factory.StartNew(() => stream.Run(tls, lifetime.Token),
                CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
        }
        catch (Exception) { /* Optional video must not terminate the control session. */ }
        finally
        {
            if (!claimed) Interlocked.Exchange(ref opening, 0);
            else lock (gate)
            {
                if (job == pending)
                {
                    pending = null;
                    Status(job, "ended");
                    changed();
                }
            }
        }
    }
}
