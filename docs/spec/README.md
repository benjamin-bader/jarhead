# Jarhead protocol spec

The written contract that a Jarhead server must meet to be Maven-compatible. It elaborates [§1 of the architecture doc](../jarhead-architecture.md#1-what-maven-compatibility-actually-requires).

Each requirement has a stable ID (`LAY-1`, `MET-4`, …). The conformance suite in [`conformance/`](../../conformance) references every ID from at least one test, and a test (`SpecCoverageTest`) fails if an ID in these files has no test or a test cites an unknown ID. Keywords MUST, SHOULD and MAY are used as in RFC 2119.

| File | Prefix | Covers |
|---|---|---|
| [resolve.md](resolve.md) | `LAY`, `CHK`, `SIG`, `MET`, `CCH`, `RES` | Read path: layout, checksums, signatures, metadata, caching, client resolution |
| [proxy.md](proxy.md) | `PRX` | Fall-through to an upstream repository (Maven Central) |
| [publish.md](publish.md) | `PUB` | Write path (HTTP `PUT` deploy). Spec only in Phase 0: no tests yet |

`PUB-*` requirements are exempt from the coverage check until publish tests exist (architecture Phase 2).

## Client floor

- Maven: the current major minus one, i.e. 3.9.x while Maven 4 is not GA.
- Gradle: 9.x.

The requirements are about the protocol, not tool versions. Where a client's behaviour differs, the requirement says so.
