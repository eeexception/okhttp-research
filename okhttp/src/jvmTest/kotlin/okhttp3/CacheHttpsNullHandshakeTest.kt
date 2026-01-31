package okhttp3

import assertk.assertThat
import assertk.assertions.isNotNull
import java.io.File
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CacheHttpsNullHandshakeTest {
  @TempDir
  lateinit var tempDir: File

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
