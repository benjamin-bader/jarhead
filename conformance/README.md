# Conformance suite

The executable definition of "Maven-compatible" for Jarhead (architecture Phase 0). The written contract is in [`docs/spec/`](../docs/spec); every requirement ID there is cited by a test, and `SpecCoverageTest` fails if one is not.

```sh
./gradlew :conformance:test
```

The tests need network access to Maven Central the first time (they download the Maven client and its dependency plugin).

## The wire-protocol table

The raw-HTTP checks live in one table: [`HttpConformanceTable.kt`](src/test/kotlin/dev/jarhead/conformance/HttpConformanceTable.kt). Each row is one request against the repository root and the response the spec demands — so the file reads as documentation of the wire protocol, and adding a conformance case means adding a row:

```kotlin
// LAY-2: GET returns the exact stored bytes. Release files also carry the CCH-1 caching rules.
get("g/a/1.0/a-1.0.jar", seed = gaSeed) {
    status(200)
    body(fixture("g:a:1.0").jar)
    header(longCacheable())
    header(noCookies())
    covers("LAY-2", "CCH-1", "CCH-3")
}
```

A row is: method (`get`/`head`), path relative to the repository root, optional request headers/body, the fixture seed to publish, and the expected response — status, header expectations and body rules. A body rule is:

- an exact value (`exact("…")`, `emptyBody`),
- a reference to generated fixture content in RepoContent GAV notation (`fixture("g:a:1.0").jar`, `.pom`, `.classifier("sources").jar`, `.metadata`; `fixtureFile("path")` for a literal path),
- or a rule: `checksumOf(fixture, algorithm)` (CHK-3 digest-of-sibling), `wellFormedXml()` (MET-6), `artifactMetadata(...)` / `snapshotMetadata(...)` (MET-1..MET-5 structure), `pgpSignatureOver(fixture)` (SIG-1, verified against the bytes the server serves), `matching(regex)`.

Every row cites its spec IDs with `covers(...)`, which `SpecCoverageTest` checks against `docs/spec` exactly as it checks `@Spec` annotations. The row model, the rules and the expectations are in [`ConformanceTable.kt`](src/test/kotlin/dev/jarhead/conformance/ConformanceTable.kt); `HttpConformanceTest` runs the table as one dynamic test per row, so a failure names the URL and the IDs it verifies.

## What runs

| Test class | Drives | Covers |
|---|---|---|
| `HttpConformanceTest` | the wire-protocol table + the LAY-4 redirect check | layout, checksums, signatures, metadata, caching |
| `ClientResolutionTest` | real `mvn` (3.9.x) and real Gradle (the build's 9.x via TestKit) — stays as code | release, transitive, ranges, `RELEASE`/`latest.release`, SNAPSHOT, classifiers, missing files, redirects, corrupt checksums |
| `ProxyConformanceTest` | raw HTTP and both clients — stays as code | fall-through to an upstream |
| `HarnessSelfTest` | deliberately broken fixtures | proves the checks (and the table's rules) fail when they should |

By default the target is the built-in `FixtureServer`: an in-JVM repository that records requests, can redirect and can fall through to an upstream. All tests pass against it.

The LAY-4 redirect check is not a table row: it needs the server reconfigured to redirect and two requests — one that must see the redirect itself, one that must end up with the same bytes.

## Running against another server

```sh
./gradlew :conformance:test \
  -Pjarhead.repo.url=http://localhost:8080 \
  -Pjarhead.repo.seedDir=/path/the/server/serves \
  -Pjarhead.upstream.port=9099   # optional: enables fall-through tests
```

The harness writes fixtures into `seedDir` (so the server must serve that directory) — every table row seeds its own fixtures — and asks the clients to resolve from `repo.url`. Limits in this mode:

- Request-log assertions are skipped (only the fixture server records requests).
- Tests needing a redirecting front end (`LAY-4`, `RES-8`) are skipped.
- Fall-through tests run only with `jarhead.upstream.port`: the harness starts its upstream fixture on that port, and the server must be configured to use `http://127.0.0.1:<port>` as its upstream.

As a check, a plain `python3 -m http.server` over a seed directory passes everything except the caching-header rows and the CCH-2 metadata checks.

## Client versions

Maven 3.9.x (`maven-client` in `gradle/libs.versions.toml`) and the Gradle version running the build. Gradle 9.0 itself cannot run on JDK 27, so a Gradle client matrix is not set up; the floor is "Gradle 9", exercised at the build's version.

## Known simplifications

- Fixture version ordering handles dotted numeric versions and `-SNAPSHOT` only, not the full Maven ordering (qualifiers such as `-rc1`).
- Signatures are verified with BouncyCastle against a throwaway key; clients do not verify them by default.
- Publish (`PUB-*`) has no tests until Phase 2.
