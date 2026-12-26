using System.Net.Http;
using System.Security.Cryptography;

namespace InputLink;

internal sealed class Updates
{
    internal static readonly Version Current = Version.Parse(typeof(Updates).Assembly.GetName().Version!.ToString(3));
    private const string Manifest = "https://raw.githubusercontent.com/BinaryLeos/InputLink/updates/windows-latest.json";
    private const int MaxSize = 160 * 1024 * 1024;
    private readonly HttpClient http = CreateClient();
    private string filename = "", checksum = "";
    private int size;
    public Version? Latest { get; private set; }
    public bool Available => Latest > Current;
    public bool Busy { get; private set; }
    public string Status { get; private set; } = "通过 GitHub 检查新版。";
    public string? Local { get; private set; }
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
        var link = new Uri($"https://github.com/BinaryLeos/InputLink/releases/download/windows-v{Latest!.ToString(3)}/{filename}");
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

    public async Task Check(bool download)
    {
        if (Busy) return;
        Busy = true;
        Status = "正在检查更新…";
        Changed?.Invoke();
        try
        {
            using var timeout = new CancellationTokenSource(25_000);
            using var stream = await http.GetStreamAsync(Manifest + "?t=" + DateTime.UtcNow.Ticks, timeout.Token);
            byte[] data = new byte[16385];
            int count = await stream.ReadAtLeastAsync(data, data.Length, false, timeout.Token);
            if (count > 16384) throw new InvalidDataException();
            var m = JsonElement.Parse(data.AsSpan(0, count));
            var version = Version.Parse(m.Str("versionName"));
            if (version.ToString(3) != m.Str("versionName")) throw new InvalidDataException();
            string name = $"InputLink-Windows-{version.ToString(3)}-x64.exe", hash = m.Str("sha256");
            if (m.Str("file") != name || m.Num("size") is <= 0 or > MaxSize ||
                !Preferences.ValidId(hash) || m.Num("versionCode") < 1) throw new InvalidDataException();
            if (checksum != hash) Local = null;
            Latest = version;
            checksum = hash;
            filename = name;
            size = m.Num("size");
            Status = Available ? $"发现 v{Latest}。{m.Str("notes")}" : "当前已是最新版本";
            if (Available && download) await Download();
        }
        catch (Exception) { Status = "检查或下载更新失败，请检查网络连接后重试。"; }
        finally { Busy = false; Changed?.Invoke(); }
    }

    private async Task Download()
    {
        Status = "正在下载并校验安装包…";
        Changed?.Invoke();
        string directory = Path.Combine(Preferences.Home, "Updates");
        Directory.CreateDirectory(directory);
        string dest = Path.Combine(directory, filename), temp = dest + ".part";
        try
        {
            using var deadline = new CancellationTokenSource(TimeSpan.FromMinutes(3));
            using var response = await OpenRelease(deadline.Token);
            using var src = await response.Content.ReadAsStreamAsync(deadline.Token);
            await using (var output = new FileStream(temp, FileMode.Create, FileAccess.Write, FileShare.None, 65536, true))
            {
                byte[] buf = new byte[65536];
                int n;
                while ((n = await src.ReadAsync(buf, deadline.Token)) > 0)
                {
                    if (output.Position + n > size) throw new InvalidDataException();
                    await output.WriteAsync(buf.AsMemory(0, n), deadline.Token);
                }
            }
            await Verify(temp);
            File.Move(temp, dest, true);
            Local = dest;
            Status = "下载已校验。保存到新位置后，关闭旧版并运行新版即可。";
        }
        finally { if (File.Exists(temp)) File.Delete(temp); }
    }

    private async Task Verify(string path)
    {
        using var file = File.OpenRead(path);
        if (file.Length != size || Convert.ToHexStringLower(await SHA256.HashDataAsync(file)) != checksum)
            throw new InvalidDataException();
    }
    public async Task Save(string path)
    {
        if (Local == null) return;
        await Verify(Local);
        File.Copy(Local, path, true);
    }
}
