using System.Net.Http;

namespace InputLink;

internal sealed class Updates
{
    internal static readonly Version Current = Version.Parse(typeof(Updates).Assembly.GetName().Version!.ToString(3));
    private const string Manifest = "https://raw.githubusercontent.com/BinaryLeos/InputLink/updates/windows/latest.json";
    internal const int MaxSize = 160 * 1024 * 1024;
    private readonly Lazy<HttpClient> client = new(CreateClient);
    private HttpClient http => client.Value;
    private string filename = "", checksum = "";
    private int size;
    public Version? Latest { get; private set; }
    public bool Available => Latest > Current;
    public bool Busy { get; private set; }
    public string Status { get; private set; } = "通过 GitHub 检查新版。";
    public bool Restarting { get; private set; }
    private bool failed;
    public string ActionText => Busy ? "请稍候" : failed ? "重试" : Available ? "立即更新" : "检查更新";
    private const string InUse = "请先断开连接并处理待收附件，再点击立即更新。";

    public void Resumed(bool recovered)
    {
        failed = recovered;
        if (!recovered) Latest = Current;
        Status = recovered ? "更新未完成，已恢复原版本。" : "更新完成";
    }

    private void Show(string message)
    {
        Status = message;
        Changed?.Invoke();
    }
    public event Action? Changed;

    private static HttpClient CreateClient()
    {
        var handler = new HttpClientHandler
        {
            AllowAutoRedirect = false, UseCookies = false, UseProxy = false, UseDefaultCredentials = false
        };
        return new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(30) };
    }

    private static bool AllowedLocation(Uri? uri) =>
        uri is { IsAbsoluteUri: true, Scheme: "https", IsDefaultPort: true }
        && uri.UserInfo.Length == 0 && uri.Fragment.Length == 0
        && uri.IdnHost is "release-assets.githubusercontent.com" or "objects.githubusercontent.com";

    private async Task<HttpResponseMessage> OpenRelease(CancellationToken token)
    {
        var link = new Uri($"https://github.com/BinaryLeos/InputLink/releases/download/v{Latest!.ToString(3)}/{filename}");
        for (int redirects = 0; ; redirects++)
        {
            var response = await http.GetAsync(link, HttpCompletionOption.ResponseHeadersRead, token);
            if (response.StatusCode == HttpStatusCode.OK &&
                (response.Content.Headers.ContentLength is not long length || length == size)) return response;

            using (response)
            {
                var next = response.Headers.Location;
                if (redirects >= 3 || (int)response.StatusCode is not (301 or 302 or 303 or 307 or 308)
                    || !AllowedLocation(next)) throw new InvalidDataException();
                link = next!;
            }
        }
    }

    public async Task Check(bool download, bool startup = false, Func<bool>? canInstall = null,
        CancellationToken stop = default)
    {
        if (Busy || Restarting) return;
        Busy = true;
        failed = false;
        Show("正在检查更新…");
        try
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
            timeout.CancelAfter(startup ? 3000 : 15000);
            using var stream = await http.GetStreamAsync(Manifest + "?t=" + DateTime.UtcNow.Ticks, timeout.Token);
            byte[] data = new byte[16385];
            int count = await stream.ReadAtLeastAsync(data, data.Length, false, timeout.Token);
            if (count > 16384) throw new InvalidDataException();
            var m = JsonElement.Parse(data.AsSpan(0, count));
            ReleaseSignature.Verify(m);
            var version = Version.Parse(m.Str("versionName"));
            if (version.ToString(3) != m.Str("versionName")) throw new InvalidDataException();
            string name = $"InputLink-Windows-{version.ToString(3)}-x64.exe", hash = m.Str("sha256");
            if (m.Str("file") != name || m.Num("size") is <= 0 or > MaxSize ||
                !Preferences.ValidId(hash) || m.Num("versionCode") < 1) throw new InvalidDataException();
            Latest = version;
            checksum = hash;
            filename = name;
            size = m.Num("size");
            Status = Available ? $"发现 v{Latest}" : "当前已是最新版本";
            if (!Available || !download) return;
            if (startup && UpdateInstall.FailedBefore(checksum))
            {
                failed = true;
                Status = "上次更新未完成，可在这里重试。";
                return;
            }
            if (canInstall?.Invoke() != true) { Status = InUse; return; }
            Show($"正在更新到 v{Latest}…");
            using var stage = UpdateInstall.Prepare();
            await Download(stage.Package, stop);
            if (!canInstall()) { Status = InUse; return; }
            Show($"正在启动 v{Latest}…");
            Restarting = await stage.HandOff(data.AsMemory(0, count), canInstall);
            if (!Restarting) Status = InUse;
        }
        catch (Exception ex)
        {
            failed = true;
            Status = ex switch
            {
                UnauthorizedAccessException => "当前目录不允许更新，请在可写目录中运行。",
                InvalidDataException or JsonException => "更新校验失败，已保留当前版本。",
                OperationCanceledException or HttpRequestException => "暂时无法连接更新服务，请稍后重试。",
                _ => "更新未完成，已保留当前版本。"
            };
        }
        finally { Busy = false; Changed?.Invoke(); }
    }

    private async Task Download(string temp, CancellationToken stop)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(stop);
        deadline.CancelAfter(TimeSpan.FromMinutes(3));
        {
            using var response = await OpenRelease(deadline.Token);
            using var src = await response.Content.ReadAsStreamAsync(deadline.Token);
            await using var output = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536, true);
            byte[] buf = new byte[65536];
            int n, last = -1;
            while ((n = await src.ReadAsync(buf, deadline.Token)) > 0)
            {
                if (output.Position + n > size) throw new InvalidDataException();
                await output.WriteAsync(buf.AsMemory(0, n), deadline.Token);
                int percent = (int)(output.Position * 100 / size);
                if (last == percent) continue;
                last = percent;
                Show($"正在更新到 v{Latest}   {percent}%");
            }
        }
        await Task.Run(() => UpdateInstall.VerifyPackage(temp, size, checksum));
    }
}
