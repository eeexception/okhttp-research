# CHANGES_REPORT.md - OkHttp NullPointerException Bug Fix

## Summary

**Bug:** NullPointerException when caching HTTPS URL with null handshake (via `cacheUrlOverride`).

**Root Cause:** Bug was **introduced in PR #8234** (March 2024) "Cache URL Override". The `cacheUrlOverride` feature allows setting a different URL for caching, but didn't validate scheme consistency. When HTTP request uses HTTPS `cacheUrlOverride`, the cache URL is HTTPS but handshake is null → NPE at `Cache$Entry.writeTo()`.

**Key Insight:** HTTPS handshake can NEVER be null by protocol definition - a TLS handshake either succeeds (non-null) or fails with exception. The only way to have HTTPS URL with null handshake is via misuse of `cacheUrlOverride` (HTTP request + HTTPS cacheUrlOverride). This is an invalid API state that should be prevented at the API level.

**Fix (Defense-in-Depth):**
1. **Primary:** API Validation in `Request.kt` - Reject cross-scheme `cacheUrlOverride` at build time with `IllegalArgumentException`.
2. **Secondary:** Guard clauses in `Cache.kt` - Skip caching if HTTPS URL has null handshake (protects against edge cases like directly constructed Response objects).

**Result:** Bug fixed. All 15 new tests pass. No regressions in existing tests.

---

## Fix Implementation

### 1. Primary Fix: `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Request.kt`

Added `init` block in Request constructor (lines 54-60):

```kotlin
init {
  if (cacheUrlOverride != null) {
    require(cacheUrlOverride.isHttps == url.isHttps) {
      "cacheUrlOverride scheme must match request URL scheme"
    }
  }
}
```

**Behavior:**
- Same-scheme `cacheUrlOverride` (HTTP→HTTP, HTTPS→HTTPS): **Allowed**
- Cross-scheme `cacheUrlOverride` (HTTP→HTTPS, HTTPS→HTTP): **Rejected with IllegalArgumentException**
- No `cacheUrlOverride`: **Allowed** (unchanged behavior)

### 2. Secondary Fix: `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt`

Added guard clauses in `put()` and `update()` methods:

```kotlin
// In put() method:
if (response.request.url.isHttps && response.handshake == null) {
  return null
}

// In update() method:
if (network.request.url.isHttps && network.handshake == null) {
  return
}
```

**Purpose:** Defense-in-depth protection for edge cases where Response objects are constructed directly (bypassing Request validation).

---

## Test Files Created

### 1. `okhttp/src/jvmTest/kotlin/okhttp3/RequestCacheUrlOverrideTest.kt` (8 tests)

| Test | Description |
|------|-------------|
| `httpUrlWithHttpCacheUrlOverrideIsAllowed` | Same-scheme HTTP allowed |
| `httpsUrlWithHttpsCacheUrlOverrideIsAllowed` | Same-scheme HTTPS allowed |
| `requestWithoutCacheUrlOverrideIsAllowed` | No override is OK |
| `settingCacheUrlOverrideToNullIsAllowed` | Null override is OK |
| `httpUrlWithHttpsCacheUrlOverrideShouldBeRejected` | Cross-scheme HTTP→HTTPS rejected |
| `httpsUrlWithHttpCacheUrlOverrideShouldBeRejected` | Cross-scheme HTTPS→HTTP rejected |
| `crossSchemeRejectedWhenUrlSetFirst` | Order doesn't matter (URL first) |
| `crossSchemeRejectedWhenCacheUrlOverrideSetFirst` | Order doesn't matter (override first) |

### 2. `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsWithNullHandshakeTest.kt` (7 tests)

| Test | Description |
|------|-------------|
| `httpRequestWithHttpsCacheUrlOverrideIsRejected` | Bug scenario - now rejected at API level |
| `httpsRequestWithHttpCacheUrlOverrideIsRejected` | Reverse cross-scheme - rejected at API level |
| `cachingHttpResponseShouldWorkNormally` | HTTP caching unchanged |
| `cachingHttpsResponseWithValidHandshakeShouldWork` | HTTPS caching unchanged |
| `httpRequestWithHttpCacheUrlOverrideShouldWork` | Same-scheme HTTP override works |
| `httpsRequestWithHttpsCacheUrlOverrideShouldWork` | Same-scheme HTTPS override works |
| `directCachePutWithHttpsUrlAndNullHandshakeShouldNotCrash` | Tests Cache.kt guard clause (defense-in-depth) |

---

## Test Results

### TDD Verification

| State | Result |
|-------|--------|
| Without fix | 8 of 15 tests **FAILED** |
| With fix | All 15 tests **PASSED** |

### No Regressions

- All existing `CacheTest`: **PASSED**
- All existing `RequestTest`: **PASSED**

---

## Files Changed

1. **Modified:** `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Request.kt`
   - Added init block with scheme validation (lines 54-60)

2. **Modified:** `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt`
   - Added guard clauses in `put()` and `update()` methods (defense-in-depth)

3. **Created:** `okhttp/src/jvmTest/kotlin/okhttp3/RequestCacheUrlOverrideTest.kt`
   - 8 tests for API validation

4. **Created:** `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsWithNullHandshakeTest.kt`
   - 7 tests for cache behavior with cacheUrlOverride
