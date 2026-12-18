# Phase 0 options: spec and conformance harness

## What Phase 0 is

The repo already defines it ([architecture doc, §8](jarhead-architecture.md#phase-0--spec--conformance-harness-23-weeks)): a 2–3 week phase to

1. write a precise spec of the Maven resolve and publish contracts (§1), and
2. build a conformance suite of real `mvn` and `gradle` resolves against a server (releases, SNAPSHOT timestamps, version ranges, `LATEST`/`RELEASE`, classifiers, checksums, `.asc`).

Deliverable: "a failing-but-comprehensive test suite and a written protocol spec."

No other phase-0 definition exists in the repo (no issues, roadmap or PRs). The architecture doc is the source of truth, so this document does not redefine Phase 0. It compares *how* to build it.

## Assumptions

- The harness is written in this repo, in Kotlin on JDK 27, using the skeleton's Gradle build.
- The harness must be server-agnostic: it takes a base URL, so it can run against any repository, now and later against Jarhead itself.
- "Failing-but-comprehensive" means the suite has no server to pass against yet. A harness that has never gone green is unproven, so we want a way to validate it (see "Validating the harness").
- Publish-path conformance (`mvn deploy` PUTs, §1.2) is spec only in Phase 0; it is built in the architecture's Phase 2.

## Decision 1: how to drive the clients

| Option | How | Pros | Cons |
|---|---|---|---|
| **A. Shell scripts** around `mvn` / `gradle` | Fixture projects plus bash | Fastest start; closest to what users run | Hard to assert on fine detail; poor reporting; brittle on CI and Windows |
| **B. JUnit tests that spawn real `mvn`/`gradle` processes** (Gradle TestKit for Gradle, `ProcessBuilder` for Maven, pinned versions) | Fixture projects in `src/test/resources`, assertions on exit code, resolved files and the server's request log | Tests the real clients, which is the stated goal; good reports; runs in our CI; multiple client versions via a matrix | Slow (JVM spawn, cold caches); needs isolated local repos and `~/.m2` per test; client versions must be pinned and downloaded |
| **C. In-process Maven Resolver (Aether) / Gradle Tooling API** | Resolver library called directly | Fast; rich API; easy to assert | Not the real CLI. Gradle's resolution is not Maven Resolver, so it needs two code paths; misses CLI-level behaviors |
| **D. Raw HTTP-level tests only** | Assert on GET responses (status, headers, bodies, metadata XML) | Very fast; precise; doubles as the protocol spec's examples | Does not prove real clients are happy, which is the point of the suite |

## Decision 2: what the server under test is

| Option | Pros | Cons |
|---|---|---|
| **Fixture server owned by the harness** (an in-JVM HTTP server serving a canned repo tree, with a request recorder) | Deterministic; offline; can inject faults (404, bad checksum, missing `.asc`); records exactly which URLs clients request, which turns the spec into assertions | Not a real repo manager, so it can hide gaps |
| **A real repo manager as reference** (Reposilite, Nexus OSS or Artifactory OSS in a container) | Validates the suite against a known-good implementation | Heavy; needs Docker in CI; their quirks leak into expectations |
| **Maven Central itself (read-only)** | Real-world coverage, no setup | Network-dependent, flaky, rate limits, and the published tree can't be shaped for edge cases |

## Decision 3: spec format

| Option | Pros | Cons |
|---|---|---|
| **Markdown spec with numbered requirements** (e.g. `RES-012`) that tests reference by ID | Cheap; readable; traceability from test to requirement; no tooling | Can drift unless a test checks every requirement ID is covered |
| **Executable spec only** (tests are the spec) | No drift | Poor reading experience; the deliverable explicitly asks for a written spec |
| **Formal schema (OpenAPI)** | Machine-readable | A poor fit: the protocol is a path layout plus XML files, not an API |

## Validating the harness

Because the suite is meant to fail against Jarhead, run it against something that should pass:

1. The in-JVM fixture server (every test must pass against a correct fixture), and
2. optionally one real reference repo manager, run nightly rather than on every PR.

Also seed deliberately broken fixtures (bad checksum, malformed metadata) and assert that the suite fails on them, so the tests can't pass vacuously.

## Recommendation

- **Clients: B**, with **D** for fast, precise protocol checks. Real clients are the stated definition of compatibility. Pin Maven and Gradle versions and run a small client-version matrix in CI.
- **Server: the harness-owned fixture server** as the default, with request recording. Defer a real reference manager to a later optional nightly job.
- **Spec: Markdown with numbered requirement IDs**, plus a check that every ID is referenced by at least one test.
- **Scope:** read path first (releases, SNAPSHOT, ranges, `LATEST`/`RELEASE`, classifiers, checksums, `.asc`, metadata). The publish path is spec only, plus a PUT-conformance test if time allows.
- **Layout:** `conformance/` Gradle module (tests plus fixtures) and `docs/spec/` for the written spec. The server URL comes from a system property, so Phase 1 reuses it unchanged.

## Decisions (confirmed by the owner)

1. **Scope:** Phase 0 is the architecture doc's spec and conformance harness.
2. **Publish path:** spec only for now. No `mvn deploy` PUT tests in Phase 0.
3. **Client versions:** the harness targets the protocol, not specific tool versions. Gradle 9 is the floor. Maven floor: current major minus one. Maven 4 is the current major (4.0.0-rc-7 on Central, no GA yet), so the floor is Maven 3.9.x (latest 3.9.16). Maven 4 is a later addition once it is GA.
4. **Docker in CI:** acceptable, e.g. for a reference repo manager.
5. **Layout:** the suite lives in this repo as a `conformance` module.
6. **Central fall-through proxy:** yes, the harness tests it (and the spec covers it).

No open questions remain.
