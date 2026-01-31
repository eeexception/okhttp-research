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

**Bug:** `Cache.put()` allows an HTTPS `Response` with a `null` handshake to reach
`Entry.writeTo`, which unconditionally dereferences `handshake!!` for any HTTPS URL.

**Fix:** Added an early-return guard in `Cache.put()`:

```kotlin
if (response.request.url.isHttps && response.handshake == null) {
  return null
}
```

This mirrors the policy already applied on the *read* side by
`CacheStrategy.Factory.computeCandidate()` (CacheStrategy.kt:150–152), which discards cached
HTTPS entries that lack a handshake.  Skipping the write entirely is both the simplest and the
most consistent fix.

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

### Test design notes
* Tests call `Cache.put()` directly with a synthetically-constructed `Response` — no network or
  `MockWebServer` needed.  This isolates the bug precisely.
* The helper `cacheableResponse()` sets `networkResponse` on the response because
  `Cache.Entry`'s constructor calls `response.varyHeaders()`, which dereferences
  `networkResponse!!`.  In production this is always set by `CacheInterceptor` before `put`.
* Before the fix, the three HTTPS tests threw `NullPointerException` at `Cache.kt:633`.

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

---

## Step 5: Verification

### Regression tests
```
./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsNullHandshakeTest" --rerun
BUILD SUCCESSFUL — all 4 tests pass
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
| `okhttp/src/jvmTest/kotlin/okhttp3/CacheHttpsNullHandshakeTest.kt` | New test class — 4 regression tests |
| `CHANGES_REPORT.md` | This file |

---

## Commands Executed

| Command | Purpose |
|---------|---------|
| `./gradlew :okhttp:jvmTest --tests "okhttp3.CacheHttpsNullHandshakeTest" --rerun` | Run regression tests |
| `./gradlew :okhttp:jvmTest --rerun` | Full test suite — verify no regressions |
| `git diff okhttp/src/commonJvmAndroid/kotlin/okhttp3/Cache.kt` | Confirm the fix diff |
