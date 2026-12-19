# Resolve contract (read path)

Terminology: a *repository root* is the base URL a client is configured with. `GAV` paths are relative to it. A *base version* is a version with any `-SNAPSHOT` kept, e.g. `1.0-SNAPSHOT`.

## Layout

- **LAY-1.** The path of a file is `<groupId with . → />/<artifactId>/<version>/<artifactId>-<version>[-<classifier>].<extension>`. For a timestamped snapshot, `<version>` in the file name is the timestamped version but the directory is the base version.
- **LAY-2.** `GET` of an existing file MUST return `200` with the exact stored bytes and a correct `Content-Length` (or chunked encoding). `HEAD` of the same path MUST return `200` with the same `Content-Length` and no body.
- **LAY-3.** `GET` or `HEAD` of a file that does not exist MUST return `404` (not `200` with an error page, not a redirect to a login or search page, not `403`). Clients rely on `404` meaning "not in this repository, try the next one".
- **LAY-4.** The server MAY answer `GET` with a redirect (`301`, `302`, `307`, `308`) to the real storage location (architecture §2.1). Clients MUST end up with the same bytes. A redirect target MAY be on another host.
- **LAY-5.** The server MUST NOT require authentication for the read path.

## Checksums

- **CHK-1.** For every artifact file and every `maven-metadata.xml`, the server MUST serve `.sha1` and `.md5` siblings.
- **CHK-2.** The server SHOULD serve `.sha256` and `.sha512` siblings. When served, they MUST be correct.
- **CHK-3.** A checksum file's content is the lowercase hex digest of the file, optionally followed by whitespace and a file name. Nothing else.
- **CHK-4.** A checksum MUST match the bytes served for its file at the same moment. For a mutable file (metadata) the checksum MUST describe the current version of the file.
- **CHK-5.** Clients that verify server-supplied checksums MUST reject a file whose checksum does not match. Maven does with `-C`/`--strict-checksums`. Gradle does not check them against the server by default (they only feed its cache; it verifies only with dependency verification metadata), so this is tested with Maven. This requirement describes the client behaviour the suite relies on to detect bad servers.
- **CHK-6.** Checksum files are not themselves checksummed (`foo.jar.sha1.sha1` is `404`).

## Signatures

- **SIG-1.** If a file is signed, `<file>.asc` MUST contain an ASCII-armored detached OpenPGP signature of exactly the bytes of `<file>`.
- **SIG-2.** `<file>.asc` of an unsigned file MUST be `404`.

Maven and Gradle do not verify signatures by default, so SIG tests check at the HTTP level.

## Metadata

- **MET-1.** An artifact-level `<groupId-path>/<artifactId>/maven-metadata.xml` MUST contain `groupId`, `artifactId` and `versioning` with `versions/version*` listing every published base version, and `lastUpdated`.
- **MET-2.** `versions` MUST be ordered ascending by Maven version ordering. `<release>` MUST be the highest non-SNAPSHOT version and `<latest>` the highest version including SNAPSHOTs. `<release>` is omitted if there is no release.
- **MET-3.** `lastUpdated` is `yyyyMMddHHmmss` in UTC.
- **MET-4.** A version-level `<…>/<artifactId>/<base-version>/maven-metadata.xml` for a SNAPSHOT MUST contain `versioning/snapshot/timestamp` (`yyyyMMdd.HHmmss`) and `buildNumber`, plus `snapshotVersions/snapshotVersion` entries with `extension`, optional `classifier`, `value` (the timestamped version) and `updated`.
- **MET-5.** Each `snapshotVersion` entry MUST point at a file that exists: `<artifactId>-<value>[-<classifier>].<extension>` in the base-version directory.
- **MET-6.** Metadata MUST be well-formed XML, UTF-8.

## Caching

- **CCH-1.** Release files (non-SNAPSHOT jars, poms, classifiers, and their checksums and signatures) are immutable. The server MUST NOT mark them `no-store` or `no-cache` and SHOULD allow long caching (`max-age` of at least a day, or `immutable`).
- **CCH-2.** `maven-metadata.xml` and SNAPSHOT files are mutable. The server MUST NOT mark them `immutable` and SHOULD use `Cache-Control` with `max-age` ≤ 300 s or `no-cache`.
- **CCH-3.** The server MUST NOT send `Set-Cookie`, so shared caches stay cacheable.

## Client resolution

Each requirement here is exercised with real `mvn` and `gradle`, and by asserting on the server's request log.

- **RES-1.** A release dependency resolves: the client fetches the POM and the jar (and nothing the layout does not call for) and gets the stored bytes.
- **RES-2.** Transitive dependencies declared in the POM resolve, including `<parent>` POMs.
- **RES-3.** A version range (`[1.0,2.0)`) resolves via artifact-level metadata to the highest matching release.
- **RES-4.** Maven `RELEASE` / `LATEST` and Gradle `latest.release` / `latest.integration` resolve via artifact-level metadata.
- **RES-5.** A `-SNAPSHOT` dependency resolves via version-level metadata to the timestamped files, and picks up a newer build after the metadata changes.
- **RES-6.** Classifier artifacts (`sources`, `javadoc`, or custom) resolve by classifier and extension.
- **RES-7.** A missing artifact fails the build, with the server having seen only `404`s for it.
- **RES-8.** A repository is usable behind a redirecting front end (LAY-4).
- **RES-9.** A corrupt checksum on a file fails resolution on clients that verify them (CHK-5, Maven), and the bad file does not land in the client's cache as valid.
