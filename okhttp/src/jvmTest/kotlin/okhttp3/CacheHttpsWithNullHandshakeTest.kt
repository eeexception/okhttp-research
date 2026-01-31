/*
 * Copyright (C) 2024 Square, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package okhttp3

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import java.net.HttpURLConnection.HTTP_OK
import javax.net.ssl.HostnameVerifier
import kotlin.test.assertFailsWith
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.junit5.StartStop
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.testing.PlatformRule
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * Tests for caching HTTPS responses with null handshake.
 *
 * This reproduces a bug where caching a response with an HTTPS URL but null handshake
 * causes a NullPointerException in Cache$Entry.writeTo().
 *
 * See: https://github.com/square/okhttp/issues/8962
 */
class CacheHttpsWithNullHandshakeTest {
  private val fileSystem = FakeFileSystem()
  private lateinit var cache: Cache

  @RegisterExtension
  val clientTestRule = OkHttpClientTestRule()

  @RegisterExtension
  val platform = PlatformRule()

  @StartStop
  private val server = MockWebServer()

  @StartStop
  private val server2 = MockWebServer()

  private val handshakeCertificates by lazy { platform.localhostHandshakeCertificates() }

  private lateinit var client: OkHttpClient

  @BeforeEach
  fun setUp() {
    fileSystem.emulateUnix()
    cache = Cache(fileSystem, "/cache/".toPath(), Long.MAX_VALUE)
    client = clientTestRule.newClientBuilder()
      .cache(cache)
      .build()
  }

  @AfterEach
  fun tearDown() {
    cache.delete()
  }

  /**
   * Reproduces the bug: HTTP request with HTTPS cacheUrlOverride.
   *
   * Before fix: This caused NullPointerException at Cache$Entry.writeTo()
   * because the cache tried to write HTTPS URL but handshake was null.
   *
   * After fix: Cross-scheme cacheUrlOverride is rejected at API level.
   * IllegalArgumentException is thrown at build() time, preventing the
   * invalid request from being created.
   */
  @Test
  fun httpRequestWithHttpsCacheUrlOverrideIsRejected() {
    // HTTP request URL
    val httpUrl = server.url("/test")
    assertThat(httpUrl.isHttps).isEqualTo(false)

    // HTTPS cache URL override - cross-scheme is invalid
    val httpsCacheUrl = "https://example.com/test".toHttpUrl()
    assertThat(httpsCacheUrl.isHttps).isEqualTo(true)

    // Cross-scheme cacheUrlOverride should be rejected at build() time
    assertFailsWith<IllegalArgumentException> {
      Request.Builder()
        .url(httpUrl)
        .cacheUrlOverride(httpsCacheUrl)
        .build()
    }
  }

  /**
   * Verify that HTTP responses (non-HTTPS) still cache correctly.
   * This ensures the fix doesn't break normal HTTP caching.
   */
  @Test
  fun cachingHttpResponseShouldWorkNormally() {
    val httpUrl = "http://example.com/test".toHttpUrl()
    assertThat(httpUrl.isHttps).isEqualTo(false) // Confirm URL is HTTP

    val request = Request.Builder()
      .url(httpUrl)
      .build()

    val networkResponse = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .body("network".toResponseBody())
      .build()

    val response = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .header("Cache-Control", "max-age=60")
      .body("response body".toResponseBody())
      .networkResponse(networkResponse)
      .handshake(null) // HTTP doesn't have handshake
      .build()

    // HTTP response caching should work fine
    val cacheRequest = cache.put(response)
    assertThat(cacheRequest).isNotNull()
  }

  /**
   * Test that HTTPS responses with valid handshake still cache correctly.
   * This ensures the fix doesn't break normal HTTPS caching.
   */
  @Test
  fun cachingHttpsResponseWithValidHandshakeShouldWork() {
    val httpsUrl = "https://example.com/test".toHttpUrl()
    assertThat(httpsUrl.isHttps).isEqualTo(true)

    val request = Request.Builder()
      .url(httpsUrl)
      .build()

    val networkResponse = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .body("network".toResponseBody())
      .build()

    // Create a valid handshake
    val handshake = Handshake.get(
      TlsVersion.TLS_1_2,
      CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
      emptyList(), // peerCertificates
      emptyList()  // localCertificates
    )

    val response = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .header("Cache-Control", "max-age=60")
      .body("response body".toResponseBody())
      .networkResponse(networkResponse)
      .handshake(handshake)
      .build()

    assertThat(response.request.url.isHttps).isEqualTo(true)
    assertThat(response.handshake).isNotNull()

    // HTTPS response with valid handshake should cache normally
    val cacheRequest = cache.put(response)
    assertThat(cacheRequest).isNotNull()
  }

  // ==================== Edge Case Tests ====================

  /**
   * Edge case: HTTP request with HTTP cacheUrlOverride should work normally.
   * Both URL and cacheUrlOverride are HTTP, no handshake involved.
   */
  @Test
  fun httpRequestWithHttpCacheUrlOverrideShouldWork() {
    server.enqueue(
      MockResponse.Builder()
        .addHeader("Cache-Control", "max-age=60")
        .body("response body")
        .build()
    )

    val httpUrl = server.url("/test")
    val httpCacheUrl = "http://example.com/cached".toHttpUrl()

    val request = Request.Builder()
      .url(httpUrl)
      .cacheUrlOverride(httpCacheUrl)
      .build()

    val response = client.newCall(request).execute()
    assertThat(response.body.string()).isEqualTo("response body")

    // Should be cached successfully
    assertThat(cache.requestCount()).isEqualTo(1)
  }

  /**
   * Edge case: HTTPS request with HTTPS cacheUrlOverride should work normally.
   * Both URL and cacheUrlOverride are HTTPS, handshake is present.
   */
  @Test
  fun httpsRequestWithHttpsCacheUrlOverrideShouldWork() {
    server.useHttps(handshakeCertificates.sslSocketFactory())
    server.enqueue(
      MockResponse.Builder()
        .addHeader("Cache-Control", "max-age=60")
        .body("secure response")
        .build()
    )

    val httpsClient = client.newBuilder()
      .sslSocketFactory(
        handshakeCertificates.sslSocketFactory(),
        handshakeCertificates.trustManager
      )
      .hostnameVerifier(HostnameVerifier { _, _ -> true })
      .build()

    val httpsUrl = server.url("/test")
    assertThat(httpsUrl.isHttps).isEqualTo(true)

    val httpsCacheUrl = "https://example.com/cached".toHttpUrl()

    val request = Request.Builder()
      .url(httpsUrl)
      .cacheUrlOverride(httpsCacheUrl)
      .build()

    val response = httpsClient.newCall(request).execute()
    assertThat(response.body.string()).isEqualTo("secure response")
    assertThat(response.handshake).isNotNull()

    // Should be cached successfully
    assertThat(cache.requestCount()).isEqualTo(1)
  }

  /**
   * Edge case: HTTPS request with HTTP cacheUrlOverride.
   *
   * Cross-scheme cacheUrlOverride is rejected at API level.
   * This prevents security metadata mismatches where an HTTPS response
   * would lose its handshake info when cached as HTTP.
   */
  @Test
  fun httpsRequestWithHttpCacheUrlOverrideIsRejected() {
    server.useHttps(handshakeCertificates.sslSocketFactory())

    val httpsUrl = server.url("/test")
    assertThat(httpsUrl.isHttps).isEqualTo(true)

    // Cache URL is HTTP even though actual request is HTTPS - cross-scheme is invalid
    val httpCacheUrl = "http://example.com/cached".toHttpUrl()
    assertThat(httpCacheUrl.isHttps).isEqualTo(false)

    // Cross-scheme cacheUrlOverride should be rejected at build() time
    assertFailsWith<IllegalArgumentException> {
      Request.Builder()
        .url(httpsUrl)
        .cacheUrlOverride(httpCacheUrl)
        .build()
    }
  }

  /**
   * Edge case: Direct Cache.put() with HTTPS URL and null handshake.
   * This tests the Cache.put() method directly without going through interceptors.
   * Tests the defense-in-depth guard in Cache.kt.
   */
  @Test
  fun directCachePutWithHttpsUrlAndNullHandshakeShouldNotCrash() {
    val httpsUrl = "https://example.com/test".toHttpUrl()
    assertThat(httpsUrl.isHttps).isEqualTo(true)

    val request = Request.Builder()
      .url(httpsUrl)
      .build()

    val networkResponse = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(HTTP_OK)
      .message("OK")
      .body("network".toResponseBody())
      .build()

    val response = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(HTTP_OK)
      .message("OK")
      .header("Cache-Control", "max-age=60")
      .body("response body".toResponseBody())
      .networkResponse(networkResponse)
      .handshake(null) // HTTPS URL but null handshake - the bug scenario
      .build()

    assertThat(response.request.url.isHttps).isEqualTo(true)
    assertThat(response.handshake).isNull()

    // This should NOT crash with NullPointerException.
    // The defense-in-depth guard in Cache.put() gracefully skips caching.
    val cacheRequest = cache.put(response)

    // Cache.put() returns null when it skips caching
    assertThat(cacheRequest).isNull()
  }
}
