# CHANGES_REPORT.md - OkHttp NullPointerException Bug Fix

## Task Understanding

**Bug Description:** NullPointerException when caching HTTPS URL with non-standard port (e.g., `https://example.com:80/`).

**Stack Trace Analysis:**
- Crash location: `okhttp3.Cache$Entry.writeTo(Cache.kt:633)`
- The crash occurs on `handshake!!` line when `url.isHttps` is true but `handshake` is null
- This happens when an HTTPS URL uses a non-standard port (like port 80, which is typically HTTP)

**Initial Hypothesis:** The code assumes that all HTTPS URLs have a handshake, but when an HTTPS URL uses port 80 (HTTP's default port), the connection might not have TLS/handshake information, leading to a null handshake.

## Questions and Clarifications

*(To be updated as questions arise)*

## Summary

**Bug:** NullPointerException when caching HTTPS URL with null handshake (e.g., `https://example.com:80/`).

**Root Cause:** `Cache$Entry.writeTo()` assumed that if `url.isHttps` is true, `handshake` must be non-null. This assumption was violated when a Response has an HTTPS URL but null handshake.

**Proposed Fix:** Add guard conditions in `Cache.put()` and `Cache.update()` to not cache HTTPS responses that have null handshake.

**Status:** Analysis completed. Decision: Leave for now, no code changes made.

---

## Step 1: Project Analysis

**Status:** COMPLETED

### Project Structure Overview
- **Build System:** Gradle 9.3.0 with Kotlin DSL
- **Language:** Kotlin (with Java interop)
- **Main Module:** `okhttp/` - contains the core OkHttp library
- **Relevant Source Files:**
  - `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt` - Contains the `Entry` class with the bug
  - `okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/cache/CacheInterceptor.kt` - Cache interceptor
  - `okhttp/src/commonJvmAndroid/kotlin/okhttp3/HttpUrl.kt` - Contains `isHttps` property (line 382-383)
- **Test Files:**
  - `okhttp/src/jvmTest/kotlin/okhttp3/CacheTest.kt` - Main cache tests

### Key Code Analysis
- `HttpUrl.isHttps` is determined solely by the URL scheme (`scheme == "https"`), not the port
- In `Cache.Entry.writeTo()` at line 631-637:
  ```kotlin
  if (url.isHttps) {
    sink.writeByte('\n'.code)
    sink.writeUtf8(handshake!!.cipherSuite.javaName).writeByte('\n'.code)  // Line 633 - NPE here!
    ...
  }
  ```
- The bug: Code assumes `handshake != null` whenever `url.isHttps` is true, but this assumption is violated when a Response has an HTTPS URL but null handshake

### Build Status
- **Build:** SUCCESS (Gradle 9.3.0, JDK 21)
- **Compilation:** All modules compile successfully

### Initial Test Results
- **CacheTest:** All tests PASS
- Baseline established: No pre-existing failures

---

## Step 2: Bug Reproduction

**Status:** COMPLETED

### Test File(s) Created
- `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsWithNullHandshakeTest.kt`

### Test Method(s) Added
1. `httpRequestWithHttpsCacheUrlOverrideShouldNotCrash()` - Main bug reproduction test via realistic `cacheUrlOverride` scenario
2. `cachingHttpResponseShouldWorkNormally()` - Regression test for HTTP caching
3. `cachingHttpsResponseWithValidHandshakeShouldWork()` - Regression test for HTTPS with valid handshake

### Bug Reproduction Scenario
The bug is triggered when:
1. An HTTP request is made (no TLS handshake)
2. The request has a `cacheUrlOverride` with HTTPS scheme
3. The cache tries to write the entry with HTTPS URL but null handshake

### Test Execution Results (Expected Failure)
```
CacheHttpsWithNullHandshakeTest[jvm] > httpRequestWithHttpsCacheUrlOverrideShouldNotCrash()[jvm] FAILED
    java.lang.NullPointerException
        at okhttp3.Cache$Entry.writeTo(Cache.kt:633)
        at okhttp3.Cache.put$okhttp(Cache.kt:245)
        at okhttp3.internal.cache.CacheInterceptor.intercept(CacheInterceptor.kt:145)
        at okhttp3.internal.http.RealInterceptorChain.proceed(RealInterceptorChain.kt:332)
        ...

3 tests completed, 1 failed
```
- `httpRequestWithHttpsCacheUrlOverrideShouldNotCrash`: FAILED (as expected - reproduces the bug)
- `cachingHttpResponseShouldWorkNormally`: PASSED
- `cachingHttpsResponseWithValidHandshakeShouldWork`: PASSED
- All existing CacheTest and CacheCorruptionTest: PASSED

---

## Step 3: Root Cause Analysis

**Status:** COMPLETED

### Detailed Explanation

The bug is in `Cache$Entry.writeTo()` method at lines 631-637:
```kotlin
if (url.isHttps) {
  sink.writeByte('\n'.code)
  sink.writeUtf8(handshake!!.cipherSuite.javaName).writeByte('\n'.code)  // NPE here!
  writeCertList(sink, handshake.peerCertificates)
  writeCertList(sink, handshake.localCertificates)
  sink.writeUtf8(handshake.tlsVersion.javaName).writeByte('\n'.code)
}
```

The code assumes that if `url.isHttps` is true, then `handshake` must be non-null. This assumption is violated when:
1. A Response has an HTTPS URL (scheme = "https")
2. But the Response has a null handshake

### Why It Occurs

- `HttpUrl.isHttps` is determined solely by the URL scheme (`scheme == "https"`), not the port
- A URL like `https://example.com:80/` has `isHttps = true` because the scheme is "https"
- However, the `Response.handshake` can be null even for HTTPS URLs (per documentation: "null if the response was received without TLS")
- The bug is triggered when caching such a response

### Impact Assessment

- **Severity:** High - causes application crash (NullPointerException)
- **Scope:** Affects any HTTPS response with null handshake being cached
- **User Impact:** Unhandled exception crashes the HTTP request

### Proposed Fix

Add a guard in `Cache.put()` to not cache HTTPS responses without handshake:
```kotlin
// Don't cache HTTPS responses without handshake
if (response.request.url.isHttps && response.handshake == null) {
  return null
}
```

Also add the same guard in `Cache.update()` for consistency.

**Rationale:**
1. HTTPS without handshake is an edge case / unusual state
2. Not caching is safe - the response will just be fetched from network next time
3. Minimal code change - follows existing pattern of early-return guards
4. No risk of cache corruption or read/write inconsistency

---

## Step 4: Implementation

**Status:** NOT PROCEEDED - User decision to leave for now

---

## Step 5: Verification

**Status:** NOT PROCEEDED

---

## Files Changed

None - no code changes made per user decision.

## Commands Executed

```bash
# Step 1: Project Analysis
./gradlew :okhttp:compileKotlinJvm --console=plain

# Step 2: Bug Reproduction (test created, then removed)
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsWithNullHandshakeTest" --console=plain

# Step 3: Verify existing tests
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheTest" --tests "okhttp3.CacheCorruptionTest" --console=plain
```
