# Conformance suite

The executable definition of "Maven-compatible" for Jarhead (architecture Phase 0). The written contract is in [`docs/spec/`](../docs/spec); every requirement ID there is cited by a `@Spec(...)` test, and `SpecCoverageTest` fails if one is not.

```sh
./gradlew :conformance:test
```

The tests need network access to Maven Central the first time (they download the Maven client and its dependency plugin).

## What runs

| Test class | Drives | Covers |
|---|---|---|
| `HttpConformanceTest` | raw HTTP | layout, checksums, signatures, metadata, caching |
| `ClientResolutionTest` | real `mvn` (3.9.x) and real Gradle (the build's 9.x via TestKit) | release, transitive, ranges, `RELEASE`/`latest.release`, SNAPSHOT, classifiers, missing files, redirects, corrupt checksums |
| `ProxyConformanceTest` | raw HTTP and both clients | fall-through to an upstream |
| `HarnessSelfTest` | deliberately broken fixtures | proves the checks fail when they should |

By default the target is the built-in `FixtureServer`: an in-JVM repository that records requests, can redirect and can fall through to an upstream. All tests pass against it.

## Running against another server

```sh
./gradlew :conformance:test \
  -Pjarhead.repo.url=http://localhost:8080 \
  -Pjarhead.repo.seedDir=/path/the/server/serves \
  -Pjarhead.upstream.port=9099   # optional: enables fall-through tests
```

The harness writes fixtures into `seedDir` (so the server must serve that directory) and asks the clients to resolve from `repo.url`. Limits in this mode:

- Request-log assertions are skipped (only the fixture server records requests).
- Tests needing a redirecting front end (`LAY-4`, `RES-8`) are skipped.
- Fall-through tests run only with `jarhead.upstream.port`: the harness starts its upstream fixture on that port, and the server must be configured to use `http://127.0.0.1:<port>` as its upstream.

As a check, a plain `python3 -m http.server` over a seed directory passes everything except the caching-header tests.

## Client versions

Maven 3.9.x (`maven-client` in `gradle/libs.versions.toml`) and the Gradle version running the build. Gradle 9.0 itself cannot run on JDK 27, so a Gradle client matrix is not set up; the floor is "Gradle 9", exercised at the build's version.

## Known simplifications

- Fixture version ordering handles dotted numeric versions and `-SNAPSHOT` only, not the full Maven ordering (qualifiers such as `-rc1`).
- Signatures are verified with BouncyCastle against a throwaway key; clients do not verify them by default.
- Publish (`PUB-*`) has no tests until Phase 2.
