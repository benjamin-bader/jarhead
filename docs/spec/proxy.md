# Fall-through proxy

For coordinates Jarhead does not host, it MAY serve the file from an upstream repository (Maven Central), so it works as a mirror on day one (architecture, "Migration / bootstrap consideration"). The suite tests this against an upstream the harness controls.

In fixture mode the harness wires the fixture server to a second fixture server acting as upstream. Against another server, the operator configures that server's upstream to the harness's upstream (`-Pjarhead.upstream.port=…`). Without that, the `PRX` tests are skipped.

- **PRX-1.** A file not hosted locally but present upstream MUST be served with the upstream's exact bytes, and its checksum siblings MUST verify against those bytes (whether proxied or computed).
- **PRX-2.** When a file is hosted locally, the local copy MUST be served and upstream MUST NOT be consulted for that file.
- **PRX-3.** A file absent both locally and upstream MUST be `404`. An upstream `404` MUST NOT become a `5xx`.
- **PRX-4.** An upstream error (`5xx` or connection failure) for a file not hosted locally SHOULD NOT be reported as `404`, so clients don't cache absence. It SHOULD be `502`, `503` or `504`.
- **PRX-5.** Immutable upstream files (non-SNAPSHOT artifacts and their checksums) SHOULD be cached, so a repeated request does not reach upstream.
- **PRX-6.** Real clients resolve a dependency, including its transitive dependencies, from a repository whose only content is the proxy (RES-1, RES-2 through the proxy).

Not yet specified (open): how artifact-level `maven-metadata.xml` is merged when versions exist both locally and upstream. Until decided, tests do not cover it.
