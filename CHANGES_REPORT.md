# CHANGES_REPORT.md — Bug Fix: NullPointerException when caching HTTPS response with null handshake

---

## Task Understanding

A `NullPointerException` occurs in `Cache$Entry.writeTo` (Cache.kt:633) when OkHttp attempts to
cache an HTTPS response whose `Handshake` is `null`.  The trigger is any HTTPS response whose TLS negotiation did not complete — leaving
`Response.handshake` as `null`.  A non-standard port such as `https://example.com:80/` is one way
this can occur, but the port is irrelevant to the crash: `url.isHttps` checks only the scheme, and
`Entry.writeTo` uses `handshake!!` (a Kotlin non-null assertion) guarded solely by that scheme
check, so it crashes whenever the handshake is absent.

---

## Questions and Clarifications

No external clarifications were needed.  The stack trace, the crash site, and the symmetry with
the existing read-side guard in `CacheStrategy` made the root cause and fix unambiguous.

---

## Summary

**Bug:** Two write-side paths allow an HTTPS `Response` with a `null` handshake to reach
`Entry.writeTo`, which unconditionally dereferences `handshake!!` for any HTTPS URL.

**Fix 1 — `Cache.put()`:** Early-return guard prevents an HTTPS response without a handshake
from being written at all:

```kotlin
if (response.request.url.isHttps && response.handshake == null) {
  return null
}
```

**Fix 2 — `CacheInterceptor` (304 revalidation path):** When a 304 Not Modified arrives for an
HTTPS URL without a TLS handshake, `CacheInterceptor` evicts the cached entry via
`cache.remove()` instead of calling `cache.update()`.  The guard must live here — not in
`Cache.update()` — because only `CacheInterceptor` has access to the raw `networkResponse` whose
handshake reflects whether TLS actually completed.  The merged response passed to `update()`
inherits the *cached* handshake and would never be null.

Both fixes mirror the policy on the *read* side: `CacheStrategy.Factory.computeCandidate()`
(CacheStrategy.kt:150–152) already discards cached HTTPS entries that lack a handshake.

---

## Step 1: Project Analysis

### Project structure
* Kotlin multiplatform Gradle project; the main library lives in the `:okhttp` module.
* Source layout uses `commonJvmAndroid` for shared code and `jvmTest` for JVM unit tests.
* Build system: Gradle 9.3.0 with Kotlin multiplatform plugin.

### Key files identified from the stack trace

| File | Role |
|------|------|
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt` | Contains `Entry.writeTo` (crash site, line 633) and `Cache.put` (line 241–251) |
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/cache/CacheInterceptor.kt` | Calls `cache.put` at line 145 |
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/cache/CacheStrategy.kt` | Read-side guard at line 150–152 |
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/http/CallServerInterceptor.kt` | Sets `response.handshake` from `exchange.connection.handshake()` (nullable) |
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/HttpUrl.kt` | `isHttps` is simply `scheme == "https"` |

### Build & baseline
* `./gradlew :okhttp:jvmTest` — all pre-existing tests pass.

---

## Step 2: Bug Reproduction

### Test file created
`okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsNullHandshakeTest.kt`

### Test methods and what they cover

| Method | Scenario |
|--------|----------|
| `httpsNullHandshakeDoesNotCrash` | Primary regression: any HTTPS response with a null handshake must not NPE |
| `httpsDefaultPortNullHandshakeDoesNotCrash` | Confirms the bug is not port-specific — default port 443 is equally affected |
| `httpsExplicitPortNullHandshakeDoesNotCrash` | Another HTTPS URL form; trigger is the null handshake, not the port |
| `httpNullHandshakeIsCached` | Sanity / negative test: plain HTTP with null handshake is normal and must still be cached |
| `https304WithoutHandshakeEvictsCachedEntry` | 304 revalidation path: a 304 arriving without TLS must evict the cached entry, not update it |

### Test design notes
* The first four tests call `Cache.put()` directly with a synthetically-constructed `Response` —
  no network or `MockWebServer` needed.  This isolates the `put()` bug precisely.
* The helper `cacheableResponse()` sets `networkResponse` on the response because
  `Cache.Entry`'s constructor calls `response.varyHeaders()`, which dereferences
  `networkResponse!!`.  In production this is always set by `CacheInterceptor` before `put`.
* `https304WithoutHandshakeEvictsCachedEntry` is an integration test: it uses an HTTPS
  `MockWebServer` to cache a real response, then a network interceptor strips the handshake from
  the 304 to simulate a revalidation that arrived without TLS.  This is necessary because only
  `CacheInterceptor` has access to the raw network response's handshake.
* Before the fix, the three HTTPS `put()` tests threw `NullPointerException` at `Cache.kt:633`.

---

## Step 3: Root Cause Analysis

### Why handshake can be null for an HTTPS URL

`CallServerInterceptor` sets the response handshake from
`exchange.connection.handshake()` (line 106).  `RealConnection.handshake()` returns the
connection's `Handshake?` field, which is `null` for non-TLS connections.

The handshake remains `null` whenever TLS negotiation does not complete — for example due to a
proxy tunnel failure, misconfiguration, or connection reuse from a plain-HTTP pool.  The URL's
scheme can still be `https` in all of these cases; the port plays no role in the crash.

### Where the crash occurs

`Cache.Entry.writeTo` (Cache.kt:631–637):

```kotlin
if (url.isHttps) {                                          // true — scheme is "https"
  sink.writeByte('\n'.code)
  sink.writeUtf8(handshake!!.cipherSuite.javaName)…         // NPE — handshake is null
  …
}
```

`url.isHttps` checks only the scheme string.  It does **not** verify that a TLS handshake was
actually performed.  The `!!` operator then crashes.

### Why the read side was already safe

`CacheStrategy.Factory.computeCandidate()` (CacheStrategy.kt:150–152) already guards against
this on cache *reads*:

```kotlin
if (request.isHttps && cacheResponse.handshake == null) {
  return CacheStrategy(request, null)   // drop the cached entry
}
```

The write side had no equivalent guard — an asymmetry that this fix closes.

### Impact
Any HTTPS response where TLS did not complete — regardless of port — would crash OkHttp at the
point of caching the response.  The crash is a hard `NullPointerException` that propagates out of
the interceptor chain.

---

## Step 4: Implementation

### File modified
`okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt`

### Change location
Inside `Cache.put()`, after the existing early-return checks and before `Entry` construction
(between lines 238 and 241 in the original file).

### Before (no guard)
```kotlin
    if (response.hasVaryAll()) {
      return null
    }

    val entry = Entry(response)
```

### After (with guard)
```kotlin
    if (response.hasVaryAll()) {
      return null
    }

    // Don't cache an HTTPS response that has no TLS handshake. This can happen whenever TLS
    // negotiation did not complete but the URL scheme is still https. Entry.writeTo requires the
    // handshake for HTTPS URLs, and the read side (CacheStrategy) already discards cached HTTPS
    // entries without a handshake, so skipping the write is consistent.
    if (response.request.url.isHttps && response.handshake == null) {
      return null
    }

    val entry = Entry(response)
```

### Design decisions & rationale

1. **Guard in `put`, not in `writeTo`.**  Putting the check in `writeTo` would only prevent the
   crash but would leave a partially-written, unreadable cache entry (the reader also gates on
   `url.isHttps` to decide whether to read handshake bytes).  Returning `null` from `put` skips
   the write entirely — clean and consistent.

2. **No changes to `Entry.writeTo` or the reader.**  The serialization format is unchanged.  Any
   existing cached entries are unaffected.

3. **Pattern mirrors `CacheStrategy`.**  The read side already drops HTTPS entries without a
   handshake.  Using the same condition on the write side makes the policy symmetric and
   self-documenting.

### 4b. CacheInterceptor — 304 revalidation path

`Cache.update()` is called from `CacheInterceptor` when a conditional request receives a
304 Not Modified.  The `network` parameter it receives is a *merged* response built from
`cacheResponse.newBuilder()`, so its `handshake` is the one from the original cached entry —
never null.  This means a guard inside `Cache.update()` cannot detect that the 304 itself
arrived without TLS.

The check therefore belongs in `CacheInterceptor`, which has direct access to `networkResponse`:

```kotlin
if (networkRequest.url.isHttps && networkResponse.handshake == null) {
  try {
    cache.remove(networkRequest)
  } catch (_: IOException) {
    // The cache cannot be written.
  }
} else {
  cache.update(cacheResponse, response)
}
```

When the guard fires, the cached entry is evicted via `cache.remove()` rather than silently
left in place.  A 304 that arrived without TLS cannot be trusted to revalidate the cached
response, so keeping it would risk serving data that was never securely confirmed.

---

## Step 5: Verification

### Regression tests
```
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsNullHandshakeTest" --rerun
BUILD SUCCESSFUL — all 5 tests pass
```

### Full test suite
```
./gradlew :okhttp:jvmTest --rerun
BUILD SUCCESSFUL — all tests pass, no regressions
```

---

## Files Changed

| File | Change |
|------|--------|
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt` | Added HTTPS-without-handshake guard in `put()` |
| `okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/cache/CacheInterceptor.kt` | Evict cached entry when 304 arrives without TLS handshake |
| `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsNullHandshakeTest.kt` | New test class — 5 regression tests |
| `CHANGES_REPORT.md` | This file |

---

## Commands Executed

| Command | Purpose |
|---------|---------|
| `./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsNullHandshakeTest" --rerun` | Run regression tests |
| `./gradlew :okhttp:jvmTest --rerun` | Full test suite — verify no regressions |
| `git diff okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt` | Confirm the fix diff |
