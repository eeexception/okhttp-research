# CHANGES_REPORT.md - OkHttp NullPointerException Bug Fix

## Summary

**Bug:** NullPointerException when caching HTTPS URL with null handshake (via `cacheUrlOverride`).

**Root Cause:** Bug was **introduced in PR #8234** (March 2024) "Cache URL Override". The `cacheUrlOverride` feature allows setting a different URL for caching, but didn't validate scheme consistency. When HTTP request uses HTTPS `cacheUrlOverride`, the cache URL is HTTPS but handshake is null → NPE at `Cache$Entry.writeTo()`.

**Key Insight:** HTTPS handshake can NEVER be null by protocol definition - a TLS handshake either succeeds (non-null) or fails with exception. The only way to have HTTPS URL with null handshake is via misuse of `cacheUrlOverride` (HTTP request + HTTPS cacheUrlOverride). This is an invalid API state that should be prevented at the API level.

**Fix:** API Validation in `Request.kt` - Added validation in Request constructor to reject cross-scheme `cacheUrlOverride`. Throws `IllegalArgumentException` at build time.

**Result:** Bug fixed. All 14 new tests pass. No regressions in existing tests.

---

## Fix Implementation

### File Modified: `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Request.kt`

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

### 2. `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsWithNullHandshakeTest.kt` (6 tests)

| Test | Description |
|------|-------------|
| `httpRequestWithHttpsCacheUrlOverrideIsRejected` | Bug scenario - now rejected at API level |
| `httpsRequestWithHttpCacheUrlOverrideIsRejected` | Reverse cross-scheme - rejected at API level |
| `cachingHttpResponseShouldWorkNormally` | HTTP caching unchanged |
| `cachingHttpsResponseWithValidHandshakeShouldWork` | HTTPS caching unchanged |
| `httpRequestWithHttpCacheUrlOverrideShouldWork` | Same-scheme HTTP override works |
| `httpsRequestWithHttpsCacheUrlOverrideShouldWork` | Same-scheme HTTPS override works |

---

## Test Results

### TDD Verification

| State | Result |
|-------|--------|
| Without fix | 7 of 14 tests **FAILED** |
| With fix | All 14 tests **PASSED** |

### No Regressions

- All existing `CacheTest`: **PASSED**
- All existing `RequestTest`: **PASSED**

---

## Files Changed

1. **Modified:** `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Request.kt`
   - Added init block with scheme validation (lines 54-60)

2. **Created:** `okhttp/src/jvmTest/kotlin/okhttp3/RequestCacheUrlOverrideTest.kt`
   - 8 tests for API validation

3. **Created:** `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsWithNullHandshakeTest.kt`
   - 6 tests for cache behavior with cacheUrlOverride
