using System.Globalization;
using System.Net.NetworkInformation;
using Makaretu.Dns;

namespace InputLink;

// mDNS supplies candidates only. The TLS connection must still match the selected fingerprint.
internal sealed class Discovery : IDisposable
{
    private const string Service = "_inputlink._tcp";
    private static readonly DomainName QualifiedService = Service + ".local";
    private readonly CancellationTokenSource stop = new();

    // The library's standard TXT serializer accepts ASCII only. DNS-SD uses
    // length-prefixed octets, and Android supplies the device name in UTF-8.
    static Discovery() => ResourceRegistry.Records[DnsType.TXT] = () => new ServiceText();

    private sealed class ServiceText : TXTRecord
    {
        public override void ReadData(WireReader reader, int length)
        {
            Strings.Clear();
            while (length > 0)
            {
                int size = reader.ReadByte();
                if (size >= length) throw new InvalidDataException();
                Strings.Add(Encoding.UTF8.GetString(reader.ReadBytes(size)));
                length -= size + 1;
            }
        }

        public override void WriteData(WireWriter writer)
        {
            foreach (var value in Strings)
                writer.WriteByteLengthPrefixedBytes(Encoding.UTF8.GetBytes(value));
        }
    }

    internal void Advertise(string id, string name, int port)
    {
        if (!Pairing.ValidId(id) || port is < 1 or > 65535) throw new ArgumentException("无效的接收端");
        Run(token => Publish(id, CleanName(name), port, token));
    }

    internal void Browse(Action<Peer> found) => Run(async token =>
    {
        using var mdns = new MulticastService();
        var browser = new Browser(instance => mdns.SendQuery(instance, type: DnsType.ANY), found, token);
        mdns.AnswerReceived += browser.Answer;
        mdns.Start();
        while (!token.IsCancellationRequested)
        {
            mdns.SendQuery(QualifiedService, type: DnsType.PTR);
            await Task.Delay(TimeSpan.FromSeconds(5), token);
        }
    });

    private static bool Unavailable(Exception error) =>
        error is SocketException or NetworkInformationException or InvalidOperationException
            or IOException or ArgumentOutOfRangeException;

    private void Run(Func<CancellationToken, Task> work)
    {
        var token = stop.Token;
        _ = Task.Run(async () =>
        {
            while (!token.IsCancellationRequested)
            {
                try { await work(token); }
                catch (OperationCanceledException) when (token.IsCancellationRequested) { return; }
                catch (Exception e) when (Unavailable(e))
                {
                    // The listener and QR connection are independent of multicast availability.
                    await Task.Delay(TimeSpan.FromSeconds(5), token);
                }
            }
        }, token);
    }

    // Publish only the addresses on each link. Otherwise a phone on Wi-Fi
    // could select the address of a separate VPN or virtual ethernet adapter.
    private static async Task Publish(string id, string name, int port, CancellationToken token)
    {
        var links = Pairing.Links();
        var advertisers = new List<(MulticastService Mdns, ServiceDiscovery Dns)>();
        try
        {
            foreach (var link in links.GroupBy(x => x.Adapter))
            {
                token.ThrowIfCancellationRequested();
                var mdns = new MulticastService(nics => nics.Where(n => n.Id == link.Key));
                var dns = new ServiceDiscovery(mdns);
                var profile = new ServiceProfile($"InputLink-{id[..12]}-{port}", Service,
                    (ushort)port, link.Select(x => x.Ip));
                profile.Resources.RemoveAll(record => record is TXTRecord);
                profile.Resources.Add(new ServiceText
                {
                    Name = profile.FullyQualifiedName, TTL = TimeSpan.FromSeconds(120),
                    Strings = ["v=1", "id=" + id, "name=" + name]
                });
                try
                {
                    mdns.Start();
                    dns.Advertise(profile);
                    dns.Announce(profile);
                    advertisers.Add((mdns, dns));
                }
                catch (Exception e) when (Unavailable(e))
                {
                    // A tunnel may have an address but no multicast route.
                    // Do not tear down healthy interfaces when one fails.
                    dns.Dispose();
                    mdns.Dispose();
                }
            }
            do { await Task.Delay(TimeSpan.FromSeconds(8), token); }
            while (advertisers.Count > 0 && links.SequenceEqual(Pairing.Links()));
        }
        finally
        {
            foreach (var (mdns, dns) in advertisers)
            {
                try { dns.Unadvertise(); }
                catch (Exception e) when (Unavailable(e)) { /* Interface already gone. */ }
                dns.Dispose();
                mdns.Dispose();
            }
        }
    }

    private static string CleanName(string input)
    {
        var name = string.Concat(input.Where(c => !char.IsControl(c) && char.GetUnicodeCategory(c)
            is not (UnicodeCategory.Format or UnicodeCategory.LineSeparator or UnicodeCategory.ParagraphSeparator))
            .Take(48)).Trim();
        if (name.Length > 0 && char.IsHighSurrogate(name[^1])) name = name[..^1];
        return name.Length == 0 ? "InputLink" : name;
    }

    internal sealed class Browser(Action<DomainName> query, Action<Peer> found, CancellationToken token)
    {
        private sealed class Candidate
        {
            internal long Seen, LastQuery, LastIPv4;
            internal string? Id;
            internal string Name = "InputLink";
            internal SRVRecord? Server;
        }

        // Some Android responders send the PTR first, then split TXT and SRV
        // across replies. Keep a small, short-lived set of advertised instances.
        private readonly Dictionary<DomainName, Candidate> pending = new();

        internal void Answer(object? sender, MessageEventArgs args)
        {
            var source = args.RemoteEndPoint.Address;
            if (token.IsCancellationRequested || !Pairing.IsLocal(source.ToString())) return;
            var records = args.Message.Answers.Concat(args.Message.AdditionalRecords).ToArray();
            var now = Environment.TickCount64;
            var results = new List<Peer>();
            var queries = new List<DomainName>();
            lock (pending)
            {
                foreach (var stale in pending.Where(p => now - p.Value.Seen > 20000).Select(p => p.Key).ToList())
                    pending.Remove(stale);
                foreach (var ptr in records.OfType<PTRRecord>().Where(p => p.Name.Equals(QualifiedService)))
                {
                    var key = ptr.DomainName;
                    if (!key.ToString().EndsWith("." + QualifiedService, StringComparison.OrdinalIgnoreCase)) continue;
                    if (ptr.TTL <= TimeSpan.Zero) { pending.Remove(key); continue; }
                    if (!pending.ContainsKey(key) && pending.Count < 64)
                        pending.Add(key, new Candidate());
                    if (pending.TryGetValue(key, out var item)) item.Seen = now;
                }
                foreach (var (instance, item) in pending)
                {
                    if (!records.Any(r => r.Name.Equals(instance) ||
                                          r is PTRRecord ptr && ptr.DomainName.Equals(instance))) continue;
                    foreach (var record in records.Where(r => r.Name.Equals(instance) && r.TTL > TimeSpan.Zero))
                    {
                        if (record is SRVRecord server) item.Server = server;
                        if (record is not TXTRecord txt) continue;
                        var id = txt.Strings.FirstOrDefault(s => s.StartsWith("id=", StringComparison.Ordinal))?[3..];
                        item.Id = txt.Strings.Contains("v=1") && Pairing.ValidId(id) ? id : null;
                        item.Name = CleanName(txt.Strings.FirstOrDefault(s =>
                            s.StartsWith("name=", StringComparison.Ordinal))?[5..] ?? "");
                    }
                    if (item.Id == null || item.Server is not { Port: > 0 } srv)
                    {
                        if (item.LastQuery == 0 || now - item.LastQuery > 3000)
                        {
                            item.LastQuery = now;
                            queries.Add(instance);
                        }
                        continue;
                    }
                    var address = records.OfType<AddressRecord>()
                        .Where(a => a.Name.Equals(srv.Target) && a.TTL > TimeSpan.Zero)
                        .Select(a => a.Address).Append(source)
                        .Where(ip => !IPAddress.IsLoopback(ip) && Pairing.IsLocal(ip.ToString()) &&
                            (!ip.IsIPv6LinkLocal || ip.ScopeId > 0))
                        .OrderByDescending(ip => ip.AddressFamily == AddressFamily.InterNetwork)
                        .ThenByDescending(ip => ip.Equals(source)).FirstOrDefault();
                    if (address == null) continue;
                    // Dual-stack responders also broadcast the service on IPv6.
                    // Keep the reachable IPv4 candidate while it is still fresh.
                    if (address.AddressFamily == AddressFamily.InterNetwork) item.LastIPv4 = now;
                    else if (item.LastIPv4 != 0 && now - item.LastIPv4 < 15000) continue;
                    results.Add(new Peer(item.Id, item.Name, address.ToString(), srv.Port));
                }
            }
            foreach (var instance in queries)
            {
                if (token.IsCancellationRequested) return;
                try { query(instance); }
                catch (Exception e) when (Unavailable(e)) { break; }
            }
            foreach (var peer in results)
                if (!token.IsCancellationRequested) found(peer);
        }
    }

    public void Dispose() => stop.Cancel();
}
