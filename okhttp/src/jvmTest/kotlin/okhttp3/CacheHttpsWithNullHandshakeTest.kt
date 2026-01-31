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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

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

  @BeforeEach
  fun setUp() {
    fileSystem.emulateUnix()
    cache = Cache(fileSystem, "/cache/".toPath(), Long.MAX_VALUE)
  }

  @AfterEach
  fun tearDown() {
    cache.delete()
  }

  /**
   * Reproduces the bug: caching a response with HTTPS URL but null handshake should not crash.
   *
   * The bug occurs when:
   * 1. A Response has an HTTPS URL (url.isHttps returns true)
   * 2. The Response has a null handshake
   * 3. The cache tries to write this entry
   *
   * Previously this caused a NullPointerException at:
   *   Cache$Entry.writeTo(Cache.kt:633)
   *   sink.writeUtf8(handshake!!.cipherSuite.javaName)
   */
  @Test
  fun cachingHttpsResponseWithNullHandshakeShouldNotCrash() {
    // Create an HTTPS URL (e.g., https://example.com:80/ - HTTPS scheme with HTTP port)
    val httpsUrl = "https://example.com:80/test".toHttpUrl()
    assertThat(httpsUrl.isHttps).isEqualTo(true) // Confirm URL is HTTPS

    val request = Request.Builder()
      .url(httpsUrl)
      .build()

    // Create a network response (required for varyHeaders())
    val networkResponse = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .body("network".toResponseBody())
      .build()

    // Create a response with HTTPS URL but null handshake
    // This simulates the scenario where handshake is null for an HTTPS URL
    val response = Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(200)
      .message("OK")
      .header("Cache-Control", "max-age=60")
      .body("response body".toResponseBody())
      .networkResponse(networkResponse)
      .handshake(null) // Explicitly null handshake for HTTPS URL
      .build()

    // Verify the response has HTTPS URL but null handshake
    assertThat(response.request.url.isHttps).isEqualTo(true)
    assertThat(response.handshake).isNull()

    // This should NOT crash with NullPointerException
    // Before the fix, this would throw NPE at handshake!!.cipherSuite.javaName
    val cacheRequest = cache.put(response)

    // The cache should gracefully handle this case
    // Either by caching without handshake info, or by refusing to cache
    // The important thing is that it doesn't crash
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
}
