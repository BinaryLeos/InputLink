using System.Security.Cryptography;

namespace InputLink;

// The signed payload is independent of JSON formatting. Each build accepts
// manifests for its own channel only. No downloaded executable supplies a key.
internal static class ReleaseSignature
{
    private const string Channel = "github";
    private const string PublicKey = "MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAtOMBRGNcFo4qPhL4Ddbcz1zgKa8vUNy172EZ3TT8XmftNnoChrc68xJpk8kNViKrCgQmJFehurfhsfxI1Wq0+0JI0X/gQkpMgqBfM5bwZeqTVGutlUy/F3UTrbEbaDJAwCczWsdrnFJg99qG2KTRy7c/ZJWt9bGvzjaANIJx2ADLyRqeYU6c+2aAue68xPLIVgPffThZ3cdhf3BZK+fdd4IdGe1Db06B/zUY6W+9RGhMPSe2dWEHBlzS2KO+84mYj7EcDBdrFP9Eei5c5R1rZSl6T71goxUx568vRHe1wh4vLS2FHion5+n4/s8pC1U6SY5/rxNTA1N1ltrqQHGP5ah0ReXUXEHX0M9jhmd2okUHmibWDpwYjNDhoTjaAgtk7w9wkAo9x9SaLLiDKldiIME98Wa7Tq9eaG4034Ss/Xiy8zrLxd6Jmm3zfAuhwjUbKt8sCMqxHdOoLPlsrH+AUMvKpEuKmGWvovupdUUzgAhEkZtzzyQpcAbGtT2AGJX5AgMBAAE=";

    internal static void Verify(JsonElement m)
    {
        try
        {
            var code = m.GetProperty("versionCode").GetInt32();
            var size = m.GetProperty("size").GetInt32();
            var name = m.GetProperty("versionName").GetString();
            var file = m.GetProperty("file").GetString();
            var hash = m.GetProperty("sha256").GetString()!;
            var notes = m.GetProperty("notes").GetString();
            if (code < 4 || size <= 0 || notes == null || !Preferences.ValidId(hash) ||
                !Version.TryParse(name, out var parsed) || parsed.Build < 0 || parsed.ToString(3) != name ||
                file != $"InputLink-Windows-{name}-x64.exe") throw new InvalidDataException();
            var payload = FormattableString.Invariant(
                $"InputLink.Windows.1\n{Channel}\n{code}\n{name}\n{file}\n{size}\n{hash}\n{notes}");
            var signature = Convert.FromBase64String(m.GetProperty("signature").GetString() ?? "");
            using var rsa = RSA.Create();
            rsa.ImportSubjectPublicKeyInfo(Convert.FromBase64String(PublicKey), out _);
            if (!rsa.VerifyData(Encoding.UTF8.GetBytes(payload), signature,
                    HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1)) throw new InvalidDataException();
        }
        catch (Exception ex) when (ex is CryptographicException or KeyNotFoundException
            or FormatException or InvalidOperationException or ArgumentException)
        {
            throw new InvalidDataException("更新签名无效", ex);
        }
    }
}
