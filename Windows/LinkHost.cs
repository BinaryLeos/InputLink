using System.Security.Authentication;
using System.Windows.Threading;

namespace InputLink;

// All state except the socket loops is owned by the UI dispatcher.
internal sealed class LinkHost : IDisposable
{
    private readonly Dispatcher ui = Dispatcher.CurrentDispatcher;
    private readonly Preferences prefs;
    private readonly Wire wire;
    private readonly SemaphoreSlim single = new(1, 1);
    private Discovery? discovery;
    private TcpListener? listener;
    private CancellationTokenSource? attempt;
    private ReceiverSession? receiver;
    private IPAddress? controlAddress;
    internal DesktopSession? Desktop => receiver?.Desktop;
    internal event Action? DesktopChanged;
    private FileTarget fileTarget = new();
    private TaskCompletionSource<bool>? approval;
    private readonly Dictionary<string, (Peer Peer, DateTime Seen)> nearby = [];
    private bool stopped, skipAuto, foreground;
    private DateTime retry;
    private readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromSeconds(2) };
    public InputSession Input { get; }
    public string Id => wire.Id;
    public bool Receiving { get; private set; }
    public int Port => listener?.LocalEndpoint is IPEndPoint ep ? ep.Port : 0;
    public Peer? Connected { get; private set; }
    public bool Busy => attempt != null;
    public string Status { get; private set; } = "";
    public string? Code { get; private set; }
    public string? PairName { get; private set; }
    public event Action? Changed;
    public event Action<string>? TargetStatus;
    public event Func<JsonElement, Task>? FileReply;
    public event Action<ReceivedFile>? FileArrived;
    public IEnumerable<Peer> Peers => nearby.Values.Select(x => x.Peer).Concat(prefs.Trusted).DistinctBy(p => p.Id);
    public bool Nearby(Peer p) => nearby.ContainsKey(p.Id);
    public LinkHost(Preferences settings)
    {
        prefs = settings;
        wire = new Wire(Preferences.Home);
        Input = new InputSession(Send);
        timer.Tick += (_, _) => Tick();
        timer.Start();
    }

    public void Enter(bool receiving, bool pause = false)
    {
        End();
        fileTarget = new FileTarget();
        listener?.Stop();
        listener = null;
        discovery?.Dispose();
        discovery = null;
        nearby.Clear();
        Receiving = receiving;
        prefs.RememberRole(receiving, pause);
        skipAuto = pause || prefs.Paused;
        Status = receiving ? "等待输入端连接" : "正在查找附近的接收端";
        if (pause) { Status = "已断开，点击重新连接可恢复"; Changed?.Invoke(); return; }
        var local = discovery = new Discovery();
        try
        {
            if (receiving)
            {
                try { listener = Listen(prefs.Port); }
                catch (SocketException) when (prefs.Port != 0) { listener = Listen(0); }
                prefs.Port = Port;
                prefs.Save();
                _ = Accept(listener);
                local.Advertise(Id, Environment.MachineName, Port);
            }
            else local.Browse(p =>
            {
                if (p.Id == Id || !Preferences.ValidId(p.Id) || !Pairing.IsLocal(p.Host)) return;
                ui.InvokeAsync(() =>
                {
                    if (stopped || discovery != local) return;
                    if (nearby.Count >= 100 && !nearby.ContainsKey(p.Id)) return;
                    bool changed = !nearby.TryGetValue(p.Id, out var old) || old.Peer != p;
                    nearby[p.Id] = (p, DateTime.UtcNow);
                    if (changed && !Busy) { Changed?.Invoke(); Tick(); }
                });
            });
        }
        catch (Exception)
        {
            Status = receiving && listener == null ? "无法监听局域网，请重试" : "自动发现不可用，请用配对二维码";
        }
        Changed?.Invoke();
        if (!receiving) Tick();
    }

    private static TcpListener Listen(int port)
    {
        var socket = TcpListener.Create(port);
        socket.Start(4);
        return socket;
    }

    private async Task Accept(TcpListener source)
    {
        while (!stopped && source == listener)
        {
            TcpClient client;
            try { client = await source.AcceptTcpClientAsync(); }
            catch (Exception e) when (e is SocketException or ObjectDisposedException)
            {
                if (source == listener && !stopped) { Status = "监听中断，请重新开始接收"; Changed?.Invoke(); }
                return;
            }
            var address = (client.Client.RemoteEndPoint as IPEndPoint)?.Address;
            if (source != listener || stopped || address == null || !Pairing.IsLocal(address.ToString()))
            { client.Dispose(); continue; }
            if (Busy)
            {
                if (!address.Equals(controlAddress) || Desktop?.Accept(client) != true) client.Dispose();
                continue;
            }
            _ = Run(client, null);
        }
    }

    public static bool Dialable(Peer p) => Preferences.ValidId(p.Id) && p.Port is > 0 and <= 65535 && Pairing.IsLocal(p.Host);
    public void Connect(Peer p)
    {
        if (Receiving || Busy || !Dialable(p) || p.Id == Id) return;
        skipAuto = true;
        _ = Run(new TcpClient(IPAddress.Parse(p.Host).AddressFamily), p);
    }

    private void Tick()
    {
        if (stopped || Receiving || Busy) return;
        var expired = nearby.Where(x => (DateTime.UtcNow - x.Value.Seen).TotalSeconds > 65).Select(x => x.Key).ToList();
        foreach (string id in expired) nearby.Remove(id);
        if (expired.Count > 0) Changed?.Invoke();
        if (!foreground || skipAuto || !prefs.Reconnect || prefs.Paused || DateTime.UtcNow < retry) return;
        var p = Peers.FirstOrDefault(x => x.Id == prefs.Last && Dialable(x));
        if (p != null && prefs.Trusted.Any(x => x.Id == p.Id)) Connect(p);
    }

    private async Task Run(TcpClient client, Peer? selected)
    {
        using var stop = attempt = new CancellationTokenSource();
        var token = stop.Token;
        var pins = prefs.Trusted.Select(p => p.Id).ToHashSet();
        bool server = selected == null;
        bool rejected = false, paired = false;
        Status = server ? "正在验证输入端" : "正在连接 " + selected!.Name;
        Changed?.Invoke();
        string error = "连接已中断，输入已暂停";
        try
        {
            using (client)
            {
                if (selected != null)
                {
                    using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
                    timeout.CancelAfter(5000);
                    await client.ConnectAsync(IPAddress.Parse(selected.Host), selected.Port, timeout.Token);
                }
                await single.WaitAsync(token);
                try
                {
                    await Task.Run(() => wire.RunAsync(client, server, selected?.Id, Environment.MachineName, pins.Contains,
                        (id, name, code, deadline) => ui.InvokeAsync(async () =>
                        {
                            if (attempt != stop) return false;
                            var reply = approval = new(TaskCreationOptions.RunContinuationsAsynchronously);
                            Code = code;
                            PairName = name;
                            Changed?.Invoke();
                            rejected = true;
                            bool yes = await reply.Task.WaitAsync(deadline);
                            return yes;
                        }).Task.Unwrap(),
                        (id, name) => ui.Invoke(() =>
                        {
                            if (attempt != stop) return;
                            var peer = new Peer(id, name, selected?.Host ?? "", selected?.Port ?? 0);
                            prefs.Remember(peer, server);
                            paired = true;
                            rejected = false;
                            Connected = peer;
                            Status = "已连接";
                            if (server)
                            {
                                var owner = new System.Windows.Interop.WindowInteropHelper(
                                    System.Windows.Application.Current.MainWindow).Handle;
                                controlAddress = (client.Client.RemoteEndPoint as IPEndPoint)?.Address;
                                receiver = new ReceiverSession(prefs.Mirror, prefs.ReceiveFiles, prefs.ChatAttachments,
                                    owner, fileTarget, peer.Id,
                                    body => !token.IsCancellationRequested && wire.Send(body),
                                    status => ui.InvokeAsync(() => { if (attempt == stop) TargetStatus?.Invoke(status); }),
                                    file => ui.InvokeAsync(() => { if (attempt == stop) FileArrived?.Invoke(file); }),
                                    wire, () => ui.InvokeAsync(() => { if (attempt == stop) DesktopChanged?.Invoke(); }),
                                    () => prefs.Pointer);
                            }
                            else if (foreground) Input.Resume(prefs.Mirror);
                            Changed?.Invoke();
                        }),
                        msg => ui.InvokeAsync(async () =>
                        {
                            if (attempt != stop) return;
                            if (msg.Str("type") == "pause")
                            {
                                fileTarget = new FileTarget();
                                skipAuto = true;
                                error = "对端已主动断开";
                                stop.Cancel();
                            }
                            else if (server)
                            {
                                if (receiver?.Post(msg) != true) stop.Cancel();
                            }
                            else if (msg.Str("type").StartsWith("file", StringComparison.Ordinal))
                                await (FileReply?.Invoke(msg) ?? Task.CompletedTask);
                            else if (foreground) Input.Receive(msg);
                        }).Task.Unwrap(), token), token);
                }
                finally { single.Release(); }
            }
        }
        catch (Exception ex)
        {
            if (rejected) error = "配对未完成，请重新连接";
            else if (ex is AuthenticationException) error = "设备身份验证失败，请重新核对配对信息";
            else if (!paired) error = "无法连接，请检查同一局域网及接收端状态";
        }
        finally
        {
            if (attempt == stop)
            {
                if (!server && !rejected && (paired || selected?.Id == prefs.Last) && error != "对端已主动断开")
                    skipAuto = false;
                retry = DateTime.UtcNow.AddSeconds(4);
                End();
                Status = error;
                Changed?.Invoke();
            }
        }
    }

    public void Confirm(bool yes)
    {
        approval?.TrySetResult(yes);
        approval = null;
        Code = null;
        Status = yes ? "等待对端确认" : "已取消配对";
        Changed?.Invoke();
    }
    public bool Send(object body) => !Receiving && Connected != null && wire.Send(body);
    public void UpdateAttachments() => receiver?.ConfigureFiles(prefs.ReceiveFiles, prefs.ChatAttachments);
    public void SetForeground(bool active)
    {
        foreground = active;
        if (Receiving) return;
        if (active && Connected != null) Input.Resume(prefs.Mirror);
        else if (!active) Input.Pause();
    }

    public void Disconnect()
    {
        skipAuto = true;
        if (!Receiving) { prefs.Paused = true; prefs.Save(); }
        Enter(Receiving, Receiving);
        Status = "已断开，请手动重新连接";
        Changed?.Invoke();
    }

    private void End()
    {
        var old = attempt;
        attempt = null;
        receiver?.Dispose();
        receiver = null;
        controlAddress = null;
        if (Connected != null && old != null && !old.IsCancellationRequested && wire.Send(new { type = "pause" }))
            old.CancelAfter(150);
        else old?.Cancel();
        Connected = null;
        approval?.TrySetResult(false);
        approval = null;
        PairName = Code = null;
        Input.Pause(false);
    }

    public void Dispose()
    {
        stopped = true;
        timer.Stop();
        listener?.Stop();
        discovery?.Dispose();
        End();
        wire.Dispose();
    }
}
