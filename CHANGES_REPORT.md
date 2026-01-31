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

**Bug:** NullPointerException when caching HTTPS URL with null handshake (e.g., via `cacheUrlOverride`).

**Root Cause:** Bug was **introduced in PR #8234** (March 2024) "Cache URL Override". The `cacheUrlOverride` feature allows setting a different URL for caching, but the code in `Cache$Entry.writeTo()` assumed URL scheme always matches the connection type. When HTTP request uses HTTPS `cacheUrlOverride`, the cache URL is HTTPS but handshake is null → NPE. The tests in PR #8234 only covered same-scheme scenarios, missing this edge case.

**Fix:** Added guard conditions in `Cache.put()` and `Cache.update()` to skip caching HTTPS responses with null handshake.

**Result:** Bug fixed. All tests pass including 7 new tests and full existing test suite.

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

**Bug Reproduction Tests (expect to FAIL before fix):**
1. `httpRequestWithHttpsCacheUrlOverrideShouldNotCrash()` - Main bug: HTTP request + HTTPS cacheUrlOverride
2. `directCachePutWithHttpsUrlAndNullHandshakeShouldNotCrash()` - Direct Cache.put() with HTTPS URL + null handshake

**Edge Case Tests (expect to PASS):**
3. `cachingHttpResponseShouldWorkNormally()` - HTTP caching (no handshake)
4. `cachingHttpsResponseWithValidHandshakeShouldWork()` - HTTPS caching with valid handshake
5. `httpRequestWithHttpCacheUrlOverrideShouldWork()` - HTTP request + HTTP cacheUrlOverride
6. `httpsRequestWithHttpsCacheUrlOverrideShouldWork()` - HTTPS request + HTTPS cacheUrlOverride
7. `httpsRequestWithHttpCacheUrlOverrideShouldWork()` - HTTPS request + HTTP cacheUrlOverride

### Bug Reproduction Scenario
The bug is triggered when:
1. An HTTP request is made (no TLS handshake)
2. The request has a `cacheUrlOverride` with HTTPS scheme
3. The cache tries to write the entry with HTTPS URL but null handshake

### Test Execution Results (Expected Failures)
```
CacheHttpsWithNullHandshakeTest[jvm] > httpRequestWithHttpsCacheUrlOverrideShouldNotCrash()[jvm] FAILED
    java.lang.NullPointerException at okhttp3.Cache$Entry.writeTo(Cache.kt:633)

CacheHttpsWithNullHandshakeTest[jvm] > directCachePutWithHttpsUrlAndNullHandshakeShouldNotCrash()[jvm] FAILED
    java.lang.NullPointerException at okhttp3.Cache$Entry.writeTo(Cache.kt:633)

7 tests completed, 2 failed
```

| Test | Result | Notes |
|------|--------|-------|
| `httpRequestWithHttpsCacheUrlOverrideShouldNotCrash` | FAILED | Bug reproduction via CacheInterceptor |
| `directCachePutWithHttpsUrlAndNullHandshakeShouldNotCrash` | FAILED | Bug reproduction via direct Cache.put() |
| `cachingHttpResponseShouldWorkNormally` | PASSED | HTTP caching works |
| `cachingHttpsResponseWithValidHandshakeShouldWork` | PASSED | HTTPS with handshake works |
| `httpRequestWithHttpCacheUrlOverrideShouldWork` | PASSED | HTTP + HTTP override works |
| `httpsRequestWithHttpsCacheUrlOverrideShouldWork` | PASSED | HTTPS + HTTPS override works |
| `httpsRequestWithHttpCacheUrlOverrideShouldWork` | PASSED | HTTPS + HTTP override works |
| All existing CacheTest and CacheCorruptionTest | PASSED | No regressions |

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

### Why It Occurs

**Bug was INTRODUCED in PR #8234** (March 22, 2024) "Cache URL Override" by Yuri Schimke.

**Before PR #8234:** The cache URL was always the actual request URL. Since the URL scheme always matched the connection type, `url.isHttps` and `handshake != null` were always consistent. No guard was needed.

**After PR #8234:** The `cacheUrlOverride` feature allows setting a **different URL** for caching. This broke the assumption that URL scheme matches the connection type.

**The bug scenario:**
1. **HTTP request** is made to server (no TLS handshake established)
2. Request has **`cacheUrlOverride` set to HTTPS URL**
3. In `CacheInterceptor.intercept()` at line 145:
   ```kotlin
   val cacheNetworkRequest = networkRequest.requestForCache()
   cache.put(response.newBuilder().request(cacheNetworkRequest).build())
   ```
4. The response's `request.url` becomes the HTTPS `cacheUrlOverride`
5. But `response.handshake` remains `null` (from the HTTP request)
6. `Cache$Entry.writeTo()` checks `url.isHttps` (true) and accesses `handshake!!` → **NPE**

**Why it wasn't caught:** The tests in PR #8234 only tested **same-scheme** scenarios (HTTP→HTTP, not HTTP→HTTPS).

### Code Path
```
CacheInterceptor.intercept()
  → requestForCache() returns request with cacheUrlOverride URL
  → cache.put(response with HTTPS URL but null handshake)
    → Entry(response)
    → entry.writeTo(editor)
      → if (url.isHttps) { handshake!!... }  ← NPE
```

### Impact Assessment

- **Severity:** High - causes application crash (NullPointerException)
- **Scope:** Affects HTTP requests with HTTPS `cacheUrlOverride`
- **User Impact:** Unhandled exception crashes the HTTP request

### Proposed Fix

**Option A (Recommended): Guard in `put()` and `update()` methods**

Add early-return guard after existing checks:
```kotlin
// In Cache.put() - after hasVaryAll() check (line 239):
if (response.request.url.isHttps && response.handshake == null) {
  return null
}

// In Cache.update() - at start of method (line 262):
if (network.request.url.isHttps && network.handshake == null) {
  return
}
```

**Rationale:**
1. Follows existing early-return guard pattern in `put()` method
2. Safe: responses with inconsistent URL/handshake state won't be cached
3. Minimal code change (2 guard conditions)
4. No cache format changes needed
5. No risk of read/write inconsistency

**Why NOT fix in `Entry.writeTo()`:**
- Changing `if (url.isHttps)` to `if (url.isHttps && handshake != null)` would cause read/write inconsistency
- The cache reader expects handshake info for HTTPS URLs

---

## Step 4: Implementation

**Status:** COMPLETED

### Files Modified
- `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt`

### Code Changes

**Cache.put() method (after line 238):**
```kotlin
if (response.request.url.isHttps && response.handshake == null) {
  return null
}
```

**Cache.update() method (after line 261):**
```kotlin
if (network.request.url.isHttps && network.handshake == null) {
  return
}
```

### Verification
- All 7 new tests: **PASSED**
- All existing cache tests (CacheTest, CacheCorruptionTest, CacheControlTest, CacheControlJvmTest): **PASSED**
- Full okhttp JVM test suite: **PASSED**

---

## Step 5: Verification

**Status:** COMPLETED

### Test Results After Fix
- `httpRequestWithHttpsCacheUrlOverrideShouldNotCrash`: **PASSED** (was FAILED)
- `directCachePutWithHttpsUrlAndNullHandshakeShouldNotCrash`: **PASSED** (was FAILED)
- All 5 edge case tests: **PASSED**
- All existing CacheTest: **PASSED**
- All existing CacheCorruptionTest: **PASSED**
- Full okhttp JVM test suite: **PASSED**

### No Regressions
All tests pass. The fix is minimal and follows existing patterns in the codebase.

---

## Files Changed

1. **Created:** `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsWithNullHandshakeTest.kt`
   - 7 test methods covering bug reproduction and edge cases

2. **Modified:** `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt`
   - Added guard in `put()` method (lines 241-243)
   - Added guard in `update()` method (lines 266-268)

## Commands Executed

```bash
# Step 1: Project Analysis
./gradlew :okhttp:compileKotlinJvm --console=plain

# Step 2: Bug Reproduction
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsWithNullHandshakeTest" --console=plain

# Step 3: Verify existing tests + edge cases
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheTest" --tests "okhttp3.CacheCorruptionTest" --console=plain

# Step 4: After fix - verify all tests pass
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsWithNullHandshakeTest" --console=plain
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheTest" --tests "okhttp3.CacheCorruptionTest" --tests "okhttp3.CacheControlTest" --tests "okhttp3.CacheControlJvmTest" --console=plain

# Step 5: Full test suite verification
./gradlew :okhttp:jvmTest --console=plain
```
