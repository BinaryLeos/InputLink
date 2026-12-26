package io.inputlink.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/** One installation, one signing key. Its private half never leaves AndroidKeyStore. */
internal class LanIdentity private constructor(
    private val key: PrivateKey,
    private val cert: X509Certificate
) : X509KeyManager {
    val id: String = LanWire.fingerprint(cert.encoded)

    companion object {
        private const val ALIAS = "inputlink.tls.v1"

        fun load(): LanIdentity {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!store.containsAlias(ALIAS)) {
                val spec = KeyGenParameterSpec.Builder(
                    ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // The TLS provider can pass a precomputed digest to the signing key.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=InputLink"))
                    .setCertificateNotBefore(Date(1577836800000L))
                    .setCertificateNotAfter(Date(4102444800000L))
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .apply { initialize(spec) }
                    .generateKeyPair()
            }
            return LanIdentity(
                store.getKey(ALIAS, null) as PrivateKey,
                store.getCertificate(ALIAS) as X509Certificate
            )
        }
    }

    /** Fresh context per connection: no cross-peer session resumption. */
    fun secure(raw: Socket, expectedServer: String?): SSLSocket {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(this), arrayOf(DeviceVerifier(expectedServer)), null)
        return (ctx.socketFactory.createSocket(
            raw, raw.inetAddress.hostAddress, raw.port, true
        ) as SSLSocket).apply {
            useClientMode = expectedServer != null
            if (expectedServer == null) needClientAuth = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            startHandshake()
        }
    }

    override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(cert) else null
    override fun getPrivateKey(alias: String?) = key.takeIf { alias == ALIAS }
    override fun getClientAliases(type: String?, issuers: Array<out Principal>?) =
        if (type == "EC") arrayOf(ALIAS) else null
    override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
        getClientAliases(type, issuers)
    override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
        ALIAS.takeIf { types?.contains("EC") == true }
    override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
        ALIAS.takeIf { type == "EC" }

    /**
     * TLS proves possession of each self-signed device key. The client pins the
     * selected server, including on QR connections. On a listener the certificate
     * identifies a candidate only: Lan requires a stored fingerprint or explicit
     * numeric comparison on both devices before any editor data is exchanged.
     */
    private class DeviceVerifier(private val expectedServer: String?) : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) {
            if (expectedServer != null) throw CertificateException("Wrong peer role")
            checkDevice(chain)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) {
            val certificate = checkDevice(chain)
            if (LanWire.fingerprint(certificate.encoded) != expectedServer) {
                throw CertificateException("Unexpected device identity")
            }
        }

        private fun checkDevice(chain: Array<out X509Certificate>?): X509Certificate {
            val peer = chain?.singleOrNull() ?: throw CertificateException("Missing device certificate")
            if (peer.publicKey.algorithm != "EC" || peer.subjectX500Principal != peer.issuerX500Principal) {
                throw CertificateException("Expected self-signed EC certificate")
            }
            peer.checkValidity()
            try {
                peer.verify(peer.publicKey)
            } catch (e: java.security.GeneralSecurityException) {
                throw CertificateException(e)
            }
            return peer
        }
    }
}
