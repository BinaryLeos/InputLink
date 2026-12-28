using System.Security.Cryptography;

namespace InputLink;

internal sealed partial class Preferences
{
    private const string FileName = "preferences.json", IdentityFile = "identity.dpapi", PairingFile = "pairings.dpapi";
    private static readonly JsonSerializerOptions Format = new()
    {
        WriteIndented = true, PropertyNameCaseInsensitive = true, AllowTrailingCommas = true,
        ReadCommentHandling = JsonCommentHandling.Skip
    };
    private sealed record Pairings(string? Last, List<Peer>? Trusted);
    private string directory = Home;
    private byte[]? identityBinding, savedSettings, savedPeers;

    public static Preferences Load() => Load(Home,
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "InputLink"));

    internal static Preferences Load(string home, string legacy)
    {
        Directory.CreateDirectory(home);
        string file = Path.Combine(home, FileName);
        string identity = Path.Combine(home, IdentityFile);
        string pairings = Path.Combine(home, PairingFile);
        bool configured = File.Exists(file), paired = File.Exists(pairings);
        var p = configured ? ReadSettings(file) : new Preferences();
        Pairings? peers = null;

        // A pristine release template requests a one-time migration. Only copy
        // a complete identity owned by this user. Never modify the old profile.
        if (p.ImportLegacy && !paired && !File.Exists(identity))
        {
            string oldIdentity = Path.Combine(legacy, IdentityFile), oldFile = Path.Combine(legacy, FileName);
            if (File.Exists(oldIdentity))
            {
                byte[] bytes = Read(oldIdentity);
                using var proof = Identity.Open(bytes);
                if (File.Exists(oldFile))
                {
                    var old = ReadSettings(oldFile);
                    peers = JsonSerializer.Deserialize<Pairings>(Read(oldFile), Format);
                    p.Mirror &= old.Mirror;
                    p.Reconnect &= old.Reconnect;
                    p.ReceiveFiles &= old.ReceiveFiles;
                    p.ChatAttachments &= old.ChatAttachments;
                    p.Paused |= old.Paused;
                    if (p.Size == 19) p.Size = old.Size;
                    if (p.LineSpacingPercent == DefaultLineSpacing) p.LineSpacingPercent = old.LineSpacingPercent;
                    if (p.Pointer == PointerSettings.Default) p.Pointer = old.Pointer;
                    if (p.Port == 0) p.Port = old.Port;
                }
                Write(identity, bytes, replace: false);
            }
        }
        else if (!paired && configured && File.Exists(identity) &&
                 Path.TrimEndingDirectorySeparator(Path.GetFullPath(home)).Equals(
                     Path.TrimEndingDirectorySeparator(Path.GetFullPath(legacy)), StringComparison.OrdinalIgnoreCase))
        {
            // An in-place legacy upgrade has no separate, encrypted trust store yet.
            peers = JsonSerializer.Deserialize<Pairings>(Read(file), Format);
        }

        if (!File.Exists(identity))
        {
            if (paired) throw new CryptographicException();
            using var created = Identity.Load(home);
        }
        p.directory = home;
        p.identityBinding = SHA256.HashData(Read(identity));
        if (paired)
        {
            p.savedPeers = ProtectedData.Unprotect(Read(pairings), p.identityBinding, DataProtectionScope.CurrentUser);
            peers = JsonSerializer.Deserialize<Pairings>(p.savedPeers) ?? throw new CryptographicException();
        }
        p.Trusted = peers?.Trusted?.Where(x => x != null && ValidId(x.Id) && x.Name != null && x.Host != null).ToList() ?? [];
        p.Last = p.Trusted.Any(peer => peer.Id == peers?.Last) ? peers!.Last! : "";
        p.Size = Math.Clamp(p.Size, 14, 32);
        if (p.LineSpacingPercent is < 100 or > 200) p.LineSpacingPercent = DefaultLineSpacing;
        if (p.Port is < 1024 or > 65535) p.Port = 0;
        if (configured && !p.ImportLegacy && (paired || peers == null))
            p.savedSettings = JsonSerializer.SerializeToUtf8Bytes(p, Format);
        p.ImportLegacy = false;
        p.Save();
        return p;
    }

    public void Save()
    {
        if (identityBinding == null) throw new InvalidOperationException();
        byte[] peers = JsonSerializer.SerializeToUtf8Bytes(new Pairings(Last, Trusted));
        if (!peers.AsSpan().SequenceEqual(savedPeers))
        {
            Write(Path.Combine(directory, PairingFile),
                ProtectedData.Protect(peers, identityBinding, DataProtectionScope.CurrentUser));
            savedPeers = peers;
        }
        byte[] settings = JsonSerializer.SerializeToUtf8Bytes(this, Format);
        if (!settings.AsSpan().SequenceEqual(savedSettings))
        {
            Write(Path.Combine(directory, FileName), settings);
            savedSettings = settings;
        }
    }

    private static Preferences ReadSettings(string path)
    {
        using var text = new StreamReader(new MemoryStream(Read(path)));
        return JsonSerializer.Deserialize<Preferences>(text.ReadToEnd(), Format) ?? throw new JsonException();
    }

    private static byte[] Read(string path)
    {
        if (File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint)) throw new UnauthorizedAccessException();
        using var file = File.OpenRead(path);
        if (file.Length is <= 0 or > 1024 * 1024) throw new InvalidDataException();
        var bytes = new byte[file.Length];
        file.ReadExactly(bytes);
        return bytes;
    }

    private static void Write(string path, byte[] bytes, bool replace = true)
    {
        string temp = path + "." + Fields.Token();
        try
        {
            using (var file = new FileStream(temp, FileMode.CreateNew, FileAccess.Write))
                file.Write(bytes);
            File.Move(temp, path, replace);
        }
        finally { File.Delete(temp); }
    }
}
