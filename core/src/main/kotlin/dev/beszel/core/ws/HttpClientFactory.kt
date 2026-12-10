package dev.beszel.core.ws

import dev.beszel.core.AgentConfig
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Builds the per-agent OkHttp client and knows how to tear it down without leaving threads behind. */
internal class HttpClients(config: AgentConfig, systemDns: okhttp3.Dns = okhttp3.Dns.SYSTEM) {
    private val counter = AtomicInteger()
    // Own dispatcher executor: threads are named, daemon, and die 5 s after going idle / on shutdown().
    private val executor = ThreadPoolExecutor(
        0, Int.MAX_VALUE, 5, TimeUnit.SECONDS, SynchronousQueue(),
        ThreadFactory { r -> Thread(r, "beszel-http-${counter.incrementAndGet()}").apply { isDaemon = true } },
    )

    /** Caps what an unverified hub can make OkHttp buffer; [WsSession] lifts it once the hub's signature checked out. */
    val readLimit = ReadLimitedSocketFactory(MAX_BYTES_BEFORE_VERIFICATION)

    val client: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher(executor))
        .socketFactory(readLimit)
        .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .pingInterval(config.pingIntervalMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        // Never follow redirects: OkHttp would resend X-Token and the HUB_HEADERS secrets to wherever Location points.
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(systemDns)
        .apply {
            if (config.restrictCleartextToLocalNetworks) {
                // Only local addresses may be dialled, and directly: an HTTP proxy would carry the token on to anywhere.
                dns(LocalNetworkOnlyDns(systemDns))
                proxy(java.net.Proxy.NO_PROXY)
            }
        }
        .apply {
            config.caCertificatesPem?.let { pem ->
                val tm = trustManagerWith(pem)
                val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
                sslSocketFactory(ctx.socketFactory, tm)
            }
        }
        .build()

    fun shutdown() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        executor.shutdown()
    }

    private fun trustManagerWith(pem: String): X509TrustManager {
        val cf = CertificateFactory.getInstance("X.509")
        val extra = cf.generateCertificates(ByteArrayInputStream(pem.toByteArray())).filterIsInstance<X509Certificate>()
        require(extra.isNotEmpty()) { "caCertificatesPem contains no certificates" }
        val system = defaultTrustManager(null)
        val custom = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            extra.forEachIndexed { i, c -> setCertificateEntry("extra-$i", c) }
        }.let { defaultTrustManager(it) }
        // Accept if either the platform roots or the extra CAs vouch for the chain (like appending to the system pool).
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try { system.checkServerTrusted(chain, authType) } catch (e: java.security.cert.CertificateException) {
                    custom.checkServerTrusted(chain, authType)
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + custom.acceptedIssuers
        }
    }

    companion object {
        /** Bytes a hub may send before it proved its identity (upgrade response + TLS + challenge are a few KiB). */
        const val MAX_BYTES_BEFORE_VERIFICATION = 1L shl 20
    }

    private fun defaultTrustManager(ks: KeyStore?): X509TrustManager {
        val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        f.init(ks)
        return f.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
