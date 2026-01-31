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
import javax.net.ssl.HostnameVerifier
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
   * Reproduces the bug: HTTP request with HTTPS cacheUrlOverride causes NPE.
   *
   * The bug occurs when:
   * 1. An HTTP request is made (no TLS handshake)
   * 2. The request has a cacheUrlOverride with HTTPS scheme
   * 3. The cache tries to write the entry with HTTPS URL but null handshake
   *
   * This causes a NullPointerException at:
   *   Cache$Entry.writeTo(Cache.kt:633)
   *   sink.writeUtf8(handshake!!.cipherSuite.javaName)
   */
  @Test
  fun httpRequestWithHttpsCacheUrlOverrideShouldNotCrash() {
    server.enqueue(
      MockResponse.Builder()
        .addHeader("Cache-Control", "max-age=60")
        .body("response body")
        .build()
    )

    // HTTP request URL
    val httpUrl = server.url("/test")
    assertThat(httpUrl.isHttps).isEqualTo(false)

    // HTTPS cache URL override
    val httpsCacheUrl = "https://example.com/test".toHttpUrl()
    assertThat(httpsCacheUrl.isHttps).isEqualTo(true)

    val request = Request.Builder()
      .url(httpUrl)
      .cacheUrlOverride(httpsCacheUrl)
      .build()

    // This should NOT crash with NullPointerException
    // Before the fix, this would throw NPE when caching
    val response = client.newCall(request).execute()
    response.body.string() // Consume body to trigger caching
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
   * The actual request is HTTPS (has handshake), but cache URL is HTTP.
   * Handshake info should be ignored when writing to cache since URL is HTTP.
   */
  @Test
  fun httpsRequestWithHttpCacheUrlOverrideShouldWork() {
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

    // Cache URL is HTTP even though actual request is HTTPS
    val httpCacheUrl = "http://example.com/cached".toHttpUrl()
    assertThat(httpCacheUrl.isHttps).isEqualTo(false)

    val request = Request.Builder()
      .url(httpsUrl)
      .cacheUrlOverride(httpCacheUrl)
      .build()

    val response = httpsClient.newCall(request).execute()
    assertThat(response.body.string()).isEqualTo("secure response")
    assertThat(response.handshake).isNotNull()

    // Should be cached successfully (handshake ignored for HTTP cache URL)
    assertThat(cache.requestCount()).isEqualTo(1)
  }

  /**
   * Edge case: Direct Cache.put() with HTTPS URL and null handshake.
   * This tests the Cache.put() method directly without going through interceptors.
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
      .handshake(null) // HTTPS URL but null handshake - the bug scenario
      .build()

    assertThat(response.request.url.isHttps).isEqualTo(true)
    assertThat(response.handshake).isNull()

    // This should NOT crash with NullPointerException
    // Before the fix, this throws NPE at handshake!!.cipherSuite.javaName
    val cacheRequest = cache.put(response)

    // After the fix, this should gracefully skip caching (return null)
    // or handle the case appropriately without crashing
  }
}
