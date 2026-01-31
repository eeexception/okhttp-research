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
import kotlin.test.assertFailsWith
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Test

/**
 * Tests for Request.Builder.cacheUrlOverride() scheme validation.
 *
 * The cacheUrlOverride feature allows setting a different URL for caching purposes.
 * However, changing the scheme (HTTP ↔ HTTPS) should not be allowed because:
 *
 * 1. HTTP response cached as HTTPS misrepresents security (no TLS handshake occurred)
 * 2. HTTPS response cached as HTTP loses security metadata (handshake info)
 * 3. This causes NullPointerException in Cache$Entry.writeTo() when handshake is null for HTTPS URL
 *
 * Bug introduced in PR #8234 "Cache URL Override" which didn't validate scheme consistency.
 */
class RequestCacheUrlOverrideTest {

  // ==================== Tests that should PASS (valid configurations) ====================

  /**
   * HTTP URL with HTTP cacheUrlOverride should be allowed.
   * Same scheme - no security mismatch.
   */
  @Test
  fun httpUrlWithHttpCacheUrlOverrideIsAllowed() {
    val request = Request.Builder()
      .url("http://example.com/path?token=secret".toHttpUrl())
      .cacheUrlOverride("http://example.com/path".toHttpUrl())
      .build()

    assertThat(request.url.isHttps).isEqualTo(false)
    assertThat(request.cacheUrlOverride).isNotNull()
    assertThat(request.cacheUrlOverride!!.isHttps).isEqualTo(false)
  }

  /**
   * HTTPS URL with HTTPS cacheUrlOverride should be allowed.
   * Same scheme - no security mismatch.
   */
  @Test
  fun httpsUrlWithHttpsCacheUrlOverrideIsAllowed() {
    val request = Request.Builder()
      .url("https://example.com/path?token=secret".toHttpUrl())
      .cacheUrlOverride("https://example.com/path".toHttpUrl())
      .build()

    assertThat(request.url.isHttps).isEqualTo(true)
    assertThat(request.cacheUrlOverride).isNotNull()
    assertThat(request.cacheUrlOverride!!.isHttps).isEqualTo(true)
  }

  /**
   * Request without cacheUrlOverride should be allowed.
   */
  @Test
  fun requestWithoutCacheUrlOverrideIsAllowed() {
    val request = Request.Builder()
      .url("https://example.com/path".toHttpUrl())
      .build()

    assertThat(request.cacheUrlOverride).isEqualTo(null)
  }

  /**
   * Setting cacheUrlOverride to null should be allowed.
   */
  @Test
  fun settingCacheUrlOverrideToNullIsAllowed() {
    val request = Request.Builder()
      .url("https://example.com/path".toHttpUrl())
      .cacheUrlOverride("https://example.com/cached".toHttpUrl())
      .cacheUrlOverride(null) // Clear it
      .build()

    assertThat(request.cacheUrlOverride).isEqualTo(null)
  }

  // ==================== Tests that should FAIL before fix, PASS after fix ====================

  /**
   * HTTP URL with HTTPS cacheUrlOverride should be rejected.
   *
   * This is the bug scenario that causes NullPointerException:
   * - HTTP request has no TLS handshake (handshake = null)
   * - HTTPS cacheUrlOverride makes Cache think it's HTTPS
   * - Cache$Entry.writeTo() crashes on handshake!!.cipherSuite
   *
   * After fix: Should throw IllegalArgumentException at build() time.
   */
  @Test
  fun httpUrlWithHttpsCacheUrlOverrideShouldBeRejected() {
    assertFailsWith<IllegalArgumentException> {
      Request.Builder()
        .url("http://example.com/path".toHttpUrl())
        .cacheUrlOverride("https://example.com/path".toHttpUrl())
        .build()
    }
  }

  /**
   * HTTPS URL with HTTP cacheUrlOverride should be rejected.
   *
   * This is also problematic:
   * - HTTPS request has TLS handshake with security info
   * - HTTP cacheUrlOverride would lose this security metadata
   * - Cached response would appear less secure than it actually was
   *
   * After fix: Should throw IllegalArgumentException at build() time.
   */
  @Test
  fun httpsUrlWithHttpCacheUrlOverrideShouldBeRejected() {
    assertFailsWith<IllegalArgumentException> {
      Request.Builder()
        .url("https://example.com/path".toHttpUrl())
        .cacheUrlOverride("http://example.com/path".toHttpUrl())
        .build()
    }
  }

  /**
   * Builder order should not matter - URL set before cacheUrlOverride.
   * Cross-scheme should still be rejected.
   */
  @Test
  fun crossSchemeRejectedWhenUrlSetFirst() {
    assertFailsWith<IllegalArgumentException> {
      Request.Builder()
        .url("http://example.com/path".toHttpUrl()) // URL first
        .cacheUrlOverride("https://example.com/path".toHttpUrl()) // Override second
        .build()
    }
  }

  /**
   * Builder order should not matter - cacheUrlOverride set before URL.
   * Cross-scheme should still be rejected.
   */
  @Test
  fun crossSchemeRejectedWhenCacheUrlOverrideSetFirst() {
    assertFailsWith<IllegalArgumentException> {
      Request.Builder()
        .cacheUrlOverride("https://example.com/path".toHttpUrl()) // Override first
        .url("http://example.com/path".toHttpUrl()) // URL second
        .build()
    }
  }
}
