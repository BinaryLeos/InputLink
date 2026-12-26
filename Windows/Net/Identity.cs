using System.IO;
using System.Net.Security;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace InputLink;

internal static class Identity
{
    internal static X509Certificate2 Load(string directory)
    {
        Directory.CreateDirectory(directory);
        string path = Path.Combine(directory, "identity.dpapi");
        if (!File.Exists(path))
        {
            using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            var request = new CertificateRequest("CN=InputLink", key, HashAlgorithmName.SHA256);
            using var created = request.CreateSelfSigned(
                new DateTimeOffset(2020, 1, 1, 0, 0, 0, TimeSpan.Zero),
                new DateTimeOffset(2100, 1, 1, 0, 0, 0, TimeSpan.Zero));
            byte[] pfx = created.Export(X509ContentType.Pkcs12);
            try
            {
                // Never put a clear PKCS#12 on disk or replace an existing identity.
                string temp = path + "." + Guid.NewGuid().ToString("N");
                try
                {
                    File.WriteAllBytes(temp, ProtectedData.Protect(pfx, null, DataProtectionScope.CurrentUser));
                    try { File.Move(temp, path); }
                    catch (IOException) when (File.Exists(path)) { } // Another instance won first use.
                }
                finally { File.Delete(temp); }
            }
            finally { CryptographicOperations.ZeroMemory(pfx); }
        }

        return Open(File.ReadAllBytes(path));
    }

    internal static X509Certificate2 Open(byte[] protectedIdentity)
    {
        // Schannel needs a user key handle, not the ephemeral ECDsa created above.
        byte[] bytes = ProtectedData.Unprotect(protectedIdentity, null, DataProtectionScope.CurrentUser);
        try
        {
            return X509CertificateLoader.LoadPkcs12(bytes, null, X509KeyStorageFlags.UserKeySet);
        }
        finally { CryptographicOperations.ZeroMemory(bytes); }
    }

    internal static string Fingerprint(X509Certificate cert) =>
        Convert.ToHexStringLower(cert.GetCertHash(HashAlgorithmName.SHA256));

    [DllImport("crypt32.dll", ExactSpelling = true)]
    private static extern bool CryptVerifyCertificateSignatureEx(
        nint provider, uint encoding, uint subjectType, nint subject, uint issuerType, nint issuer,
        uint flags, nint extra);

    private static bool ValidDevice(X509Certificate2 cert)
    {
        DateTime now = DateTime.UtcNow;
        if (!cert.SubjectName.RawData.AsSpan().SequenceEqual(cert.IssuerName.RawData) ||
            now < cert.NotBefore.ToUniversalTime() || now > cert.NotAfter.ToUniversalTime()) return false;

        using var key = cert.GetECDsaPublicKey();
        if (key?.KeySize != 256 || key.ExportParameters(false).Curve.Oid.Value != ECCurve.NamedCurves.nistP256.Oid.Value) return false;
        // X509_ASN_ENCODING, CRYPT_VERIFY_CERT_SIGN_{SUBJECT,ISSUER}_CERT.
        // Matching names alone do not establish a valid self-signature.
        bool ok = CryptVerifyCertificateSignatureEx(0, 1, 2, cert.Handle, 2, cert.Handle, 0, 0);
        GC.KeepAlive(cert);
        return ok;
    }

    internal static async Task<string> AuthenticateAsync(SslStream tls, X509Certificate2 local,
        bool server, string? expectedId, CancellationToken token)
    {
        string? peerId = null;
        // InputLink uses device fingerprints and mutual approval in place of DNS and public CAs.
        bool Verify(object _, X509Certificate? presented, X509Chain? chain, SslPolicyErrors errors)
        {
            if (presented is not X509Certificate2 cert || chain?.ChainElements.Count != 1 ||
                !ValidDevice(cert)) return false;
            string id = Fingerprint(cert);
            if (id == Fingerprint(local) || (!server && id != expectedId)) return false;
            peerId = id;
            return true;
        }

        var policy = new X509ChainPolicy
        {
            DisableCertificateDownloads = true,
            RevocationMode = X509RevocationMode.NoCheck
        };
        const SslProtocols protocols = SslProtocols.Tls12 | SslProtocols.Tls13;
        if (server)
        {
            await tls.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
            {
                ServerCertificate = local,
                ClientCertificateRequired = true,
                EnabledSslProtocols = protocols,
                AllowTlsResume = false,
                AllowRenegotiation = false,
                CertificateChainPolicy = policy,
                RemoteCertificateValidationCallback = Verify
            }, token).ConfigureAwait(false);
        }
        else
        {
            await tls.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
            {
                TargetHost = "",
                ClientCertificates = new X509CertificateCollection { local },
                LocalCertificateSelectionCallback = (_, _, _, _, _) => local,
                EnabledSslProtocols = protocols,
                AllowTlsResume = false,
                AllowRenegotiation = false,
                CertificateChainPolicy = policy,
                RemoteCertificateValidationCallback = Verify
            }, token).ConfigureAwait(false);
        }
        if (peerId == null || !tls.IsMutuallyAuthenticated)
            throw new AuthenticationException("未能核对双方设备身份");
        return peerId;
    }
}
