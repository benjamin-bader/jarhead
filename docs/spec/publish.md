# Publish contract (write path, spec only)

Phase 0 specifies the publish path; it is built and tested from architecture Phase 2. This describes legacy `mvn deploy` over HTTP `PUT` (architecture §1.2).

- **PUB-1.** The server MUST accept `PUT <path>` for every file in the layout (LAY-1) from an authorized publisher, answering `201` (created) or `200`/`204` (replaced).
- **PUB-2.** Write requests MUST be authenticated (HTTP Basic is what `mvn deploy` sends from `settings.xml`; Gradle `maven-publish` supports Basic as well). Unauthenticated writes MUST be `401` with `WWW-Authenticate`. Authorization failures MUST be `403`.
- **PUB-3.** A client uploads the jar, the POM, checksum files, optional `.asc` files, and a `maven-metadata.xml` it computed. The server MAY discard the client's metadata and recompute (MET-1..MET-5), which is the expected behaviour.
- **PUB-4.** After a successful deploy, the files are visible to the read path (LAY-2) with checksums that verify (CHK-4) and metadata that includes the new version (MET-1, MET-2).
- **PUB-5.** A release file MUST NOT be overwritten: a `PUT` of a different body to an existing release path MUST be `409` (or `403`). An identical re-`PUT` MAY succeed. SNAPSHOT files and metadata are overwritable.
- **PUB-6.** A SNAPSHOT deploy MUST yield a new timestamped build (MET-4, MET-5) without breaking resolution of previous builds.
- **PUB-7.** The server MUST verify a client-sent checksum against the received bytes and reject (`400` or `409`) a mismatch.
- **PUB-8.** The server MUST handle `Expect: 100-continue` and chunked request bodies, which Maven's transport uses.
- **PUB-9.** Publishing an unreferenced signature (`.asc` without a signed file) or a malformed signature SHOULD be rejected; full key-trust rules are in architecture Part II and out of scope here.
