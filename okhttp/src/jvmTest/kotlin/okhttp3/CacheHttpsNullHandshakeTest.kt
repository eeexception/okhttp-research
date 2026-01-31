package okhttp3

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import java.io.File
import java.net.HttpURLConnection
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.junit5.StartStop
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.testing.PlatformRule
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.api.io.TempDir

class CacheHttpsNullHandshakeTest {
  @TempDir
  lateinit var tempDir: File

  @RegisterExtension
  val platform = PlatformRule()

  @StartStop
  private val server = MockWebServer()

  private lateinit var cache: Cache

  @BeforeEach
  fun setUp() {
    cache = Cache(tempDir, Long.MAX_VALUE)
  }

  @AfterEach
  fun tearDown() {
    cache.close()
  }

  /**
   * Regression: an HTTPS response with a null handshake must not crash when cached.
   * Before the fix, Cache.Entry.writeTo dereferences handshake!! at Cache.kt:633.
   */
  @Test
  fun httpsNullHandshakeDoesNotCrash() {
    val response = cacheableResponse("https://example.com:80/")
    cache.put(response)?.abort()
  }

  /**
   * The bug is not port-specific — the default HTTPS port (443) is equally affected.
   */
  @Test
  fun httpsDefaultPortNullHandshakeDoesNotCrash() {
    val response = cacheableResponse("https://example.com/")
    cache.put(response)?.abort()
  }

  /**
   * Another HTTPS URL form — the trigger is the null handshake, not the port.
   */
  @Test
  fun httpsExplicitPortNullHandshakeDoesNotCrash() {
    val response = cacheableResponse("https://example.com:8443/")
    cache.put(response)?.abort()
  }

  /**
   * Plain HTTP with a null handshake is normal — the response must still be cached.
   * This is a sanity check: the HTTPS guard must not block HTTP responses.
   */
  @Test
  fun httpNullHandshakeIsCached() {
    val response = cacheableResponse("http://example.com/")
    val cacheRequest = cache.put(response)
    assertThat(cacheRequest).isNotNull()
    cacheRequest!!.abort()
  }

  /**
   * When a 304 Not Modified arrives for an HTTPS URL without a TLS handshake, the cached entry
   * must be evicted. The 304 cannot be trusted to revalidate the cached response if TLS was not
   * used — so CacheInterceptor must remove the entry rather than updating it.
   */
  @Test
  fun https304WithoutHandshakeEvictsCachedEntry() {
    platform.assumeNotOpenJSSE()
    val handshakeCerts = platform.localhostHandshakeCertificates()
    server.useHttps(handshakeCerts.sslSocketFactory())

    // Initial 200 with ETag — cached but immediately stale so the next request revalidates.
    server.enqueue(
      MockResponse
        .Builder()
        .addHeader("ETag: v1")
        .addHeader("Cache-Control: max-age=0")
        .body("cached content")
        .build(),
    )
    // 304 Not Modified for the conditional revalidation request.
    server.enqueue(
      MockResponse
        .Builder()
        .code(HttpURLConnection.HTTP_NOT_MODIFIED)
        .build(),
    )

    val client =
      OkHttpClient
        .Builder()
        .cache(cache)
        .sslSocketFactory(handshakeCerts.sslSocketFactory(), handshakeCerts.trustManager)
        .hostnameVerifier { _, _ -> true }
        // Strip the handshake from 304 responses to simulate a revalidation that arrived
        // without completing TLS negotiation.
        .addNetworkInterceptor(
          Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == HttpURLConnection.HTTP_NOT_MODIFIED) {
              response.newBuilder().handshake(null).build()
            } else {
              response
            }
          },
        )
        .build()

    val url = server.url("/")

    // First request — the 200 is cached with a valid TLS handshake.
    client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
    assertThat(cache.size()).isGreaterThan(0L)

    // Second request — stale entry triggers revalidation. The 304 arrives without a handshake,
    // so CacheInterceptor must evict the entry rather than trusting the revalidation.
    client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
    assertThat(cache.size()).isEqualTo(0L)
  }

  /**
   * Builds a cacheable Response with a null handshake for the given URL.
   *
   * networkResponse is required because Cache.Entry's constructor calls response.varyHeaders(),
   * which dereferences networkResponse!!.  In production, CacheInterceptor always sets this
   * field before calling put.
   */
  private fun cacheableResponse(url: String): Response {
    val request = Request.Builder().url(url).build()
    // A bare network response — no nested networkResponse/cacheResponse/priorResponse.
    val networkResponse =
      Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body("test".toResponseBody())
        .build()
    // The outer response wraps it.  handshake is intentionally left null.
    return Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .body("test".toResponseBody())
      .networkResponse(networkResponse)
      .build()
  }
}
