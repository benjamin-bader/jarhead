# Jarhead: A Federated Maven Repository — Architecture & Implementation Plan

**Names (provisional, placeholders while the design is refined):**

| Component | Name | Role |
|---|---|---|
| Central index plane (resolver, metadata, publish intake, trust/policy engine) | **Jarhead** | The "head" over many jars: holds metadata and storage pointers, not bytes |
| Publisher-run storage node (reference agent + the bucket behind it) | **Outpost** | A self-run station at the edge of the network, operating under the index's rules |
| Community/foundation-funded mirror that pins critical artifacts | **Depot** | Holds stock regardless of who produced it; keeps the commons available if an Outpost disappears |

Write "Jarhead Outpost" / `jarhead-outpost` in docs and artifact names to avoid confusion with AWS Outposts and authentik outposts. A themed name for the signed publish manifest (e.g. "Dispatch") is an open option; this document keeps the plain term.

**Design thesis:** Maven's resolution protocol is, on the read path, nothing more than HTTP `GET` against a deterministic directory layout plus a small number of `maven-metadata.xml` files. That simplicity is the whole opportunity. It means a replacement can split the system into two cheap, independently-scalable halves — a **metadata/index plane** that the central operator runs, and an **artifact storage plane** that publishers can host themselves (or delegate back to the central operator). The central operator's cost is then dominated by metadata, which is tiny and highly cacheable, rather than by terabytes of JARs and the egress to serve them.

This document covers: the constraints imposed by Maven compatibility, the federated architecture, the database design, the storage model, the publish and resolve data flows, security/integrity, the day-two operational model, and a phased implementation plan.

---

## 1. What Maven compatibility actually requires

Before designing anything, it's worth being precise about what an existing `mvn` or Gradle client demands, because it constrains the whole system. The good news is that the contract is small and the read path is trivial.

### 1.1 The resolve contract (read path)

A Maven client resolving `com.example:widget:1.2.3` does exactly this, against a configured base URL:

| Step | HTTP request | Purpose |
|------|-------------|---------|
| 1 (version ranges / `LATEST` / `RELEASE` only) | `GET /com/example/widget/maven-metadata.xml` | Enumerate available versions; pick `<release>`/`<latest>` or satisfy a range |
| 2 (SNAPSHOT only) | `GET /com/example/widget/1.2.3-SNAPSHOT/maven-metadata.xml` | Resolve the `-SNAPSHOT` placeholder to a concrete timestamped build, e.g. `1.2.3-20260616.063105-7` |
| 3 | `GET /com/example/widget/1.2.3/widget-1.2.3.pom` | Read the POM (dependencies, parent, properties) |
| 4 | `GET /com/example/widget/1.2.3/widget-1.2.3.jar` | Download the primary artifact |
| 5 | `GET …/widget-1.2.3.jar.sha1` (and/or `.md5`, `.sha256`, `.sha512`) | Verify integrity |
| 6 (verify, optional) | `GET …/widget-1.2.3.jar.asc` | PGP detached signature |

The path is a pure function of the coordinates: `groupId` with dots replaced by slashes, then `artifactId`, then `version`, then `artifactId-version[-classifier].extension`. **There is no negotiation, no API, no auth on the read path.** This is the single most important fact in the whole design: a release-artifact resolve is a deterministic, immutable, cacheable `GET`. A correctly-configured CDN can serve essentially all read traffic with the origin almost never touched.

The two complications:

- **`maven-metadata.xml` is mutable.** The artifact-level one (step 1) grows every time a new version is published; the version-level one (step 2) changes on every SNAPSHOT deploy. These files are the *only* mutable objects in a release repository, and they are the only thing that genuinely needs a fast, consistent, writable origin. Everything else is write-once-read-many.
- **`-SNAPSHOT` is a moving target.** SNAPSHOT publishing is exactly the "every CI build" pattern Sonatype is now pricing against, and it's the expensive-to-host case. The architecture below lets the central index decline to host SNAPSHOT *bytes* while still indexing them, pushing that cost to whoever actually wants it.

### 1.2 The publish contract (write path)

Here we have freedom. Maven has *two* publish mechanisms and we only need to be compatible with the ones we choose to expose:

- **Legacy `mvn deploy` over HTTP `PUT`** (the `maven-deploy-plugin` against a `distributionManagement` URL). This is a sequence of `PUT`s of the JAR, POM, checksums, signatures, and a server-recomputed `maven-metadata.xml`. Simple, ubiquitous, and the path of least resistance for publishers.
- **The newer Central Publisher Portal bundle upload** (a single zip in Maven repository layout, validated then promoted). This is what Sonatype moved to.

We will support **HTTP `PUT` deploy** as the primary publisher-facing protocol because it's what every build tool already speaks and it maps naturally onto "push to your own storage node." We do *not* need to replicate Sonatype's staging/promotion UI to be useful, though we add a lightweight validation gate.

### 1.3 Integrity expectations

Central-grade repositories require, per artifact: checksums (historically `.md5`/`.sha1`, increasingly `.sha256`/`.sha512`) and a PGP `.asc` detached signature with the public key discoverable on a keyserver. We keep all of this — and lean on it hard, because in a federated model where bytes may live on a publisher's own node, **content integrity is what lets us trust storage we don't control.** A SHA-256 in the index that the client independently verifies means a malicious or compromised storage node cannot serve altered bytes without detection.

---

## 2. The core idea: separate the index plane from the storage plane

Maven Central today is a monolith: one operator stores every byte and serves every request, so cost scales with the total size of the ecosystem times its download volume. The proposal here decomposes that.

```mermaid
flowchart TB
    subgraph clients["Maven / Gradle clients (unmodified)"]
        C1["mvn / gradle resolve"]
    end

    subgraph edge["Edge / CDN (stateless, cacheable)"]
        CDN["CDN + redirect resolver<br/>caches immutable artifacts &amp; metadata"]
    end

    subgraph index["INDEX PLANE — operated centrally (cheap)"]
        API["Resolver / Redirect service"]
        META["Metadata service<br/>(maven-metadata.xml generation)"]
        DB[("Index DB<br/>coordinates, versions,<br/>checksums, storage pointers")]
        PUBAPI["Publish intake &amp; validation"]
    end

    subgraph storage["STORAGE PLANE — federated"]
        direction LR
        SELF["Central object store<br/>(opt-in hosting)"]
        POD1["Publisher A's Outpost<br/>(their S3/R2/GCS)"]
        POD2["Publisher B's Outpost"]
    end

    C1 --> CDN
    CDN -->|cache miss| API
    API -->|"302 redirect to<br/>resolved storage URL"| C1
    API --> DB
    META --> DB
    CDN -->|metadata| META
    API -. "resolves pointer" .-> SELF
    API -. "resolves pointer" .-> POD1
    API -. "resolves pointer" .-> POD2
    C1 -->|"follows redirect,<br/>fetches bytes directly"| POD1

    PUBAPI --> DB
    POD1 -->|"publish notify +<br/>signed manifest"| PUBAPI
    SELF -->|"publish (hosted path)"| PUBAPI
```

**The two planes:**

- **Index plane (central, cheap to run).** Stores *metadata only*: the catalog of coordinates, every version, every artifact's checksums and PGP signature reference, and — critically — a **storage pointer** telling the resolver where the bytes actually live. It generates `maven-metadata.xml` on demand from the database. It validates and ingests publish events. This plane's data footprint is on the order of kilobytes per artifact version, not megabytes. The entire index for a Maven-Central-sized ecosystem (tens of millions of artifacts) fits comfortably in a single managed Postgres instance with room to spare.

- **Storage plane (federated, cost borne by whoever wants the bytes hosted).** The actual JARs/POMs/sources/javadoc live in object storage. Three modes coexist:
  1. **Self-hosted (Outpost):** the publisher points the index at their own S3/R2/GCS bucket (or any HTTP-reachable, immutable, content-addressed store). They pay their own storage and egress. This is the escape hatch from per-publish fees.
  2. **Central hosting (opt-in):** for publishers who don't want to run storage, the central operator hosts the bytes — and *this* is where the operator can legitimately charge or rate-limit, because it's the genuinely expensive resource. Crucially, it's now an explicit, opt-in cost rather than an unavoidable tax on all publishing.
  3. **Depot (mirror/pinned):** community-funded or foundation-funded pinning of important artifacts regardless of publisher, so the commons can guarantee availability of critical libraries even if a publisher's Outpost disappears.

### 2.1 Why redirect instead of proxy

The resolver returns an **HTTP 302 redirect** to the resolved storage URL rather than streaming bytes through itself. This is the linchpin of the cost model:

- The central plane never touches artifact bytes on the read path. It answers a tiny redirect (a few hundred bytes) and the client fetches gigabytes directly from the storage node. **Egress — the dominant cost of Maven Central — moves off the central operator entirely** for self-hosted and CDN-cached content.
- It's transparent to clients. `mvn`/Gradle/`curl` all follow 302s by default. No client changes.
- The redirect target for a *release* artifact is immutable and content-addressed, so it's infinitely CDN-cacheable. After first fetch, the central plane sees zero traffic for that artifact.

The trade-off: a redirect costs one extra round trip on cache-cold release fetches. Given how cacheable releases are, this is negligible in aggregate and a small price for removing egress from the operator's books.

There is a subtlety: some locked-down corporate proxies dislike cross-origin redirects. For those, the central operator can offer an optional **proxying mode** (stream-through) on the hosted tier only, where it's already bearing storage cost anyway — and charge for that egress, which is fair.

---

## 3. Storage plane: the Outpost and content addressing

### 3.1 Content-addressed layout

Within any storage node, artifacts are stored **content-addressed** by their SHA-256, not by Maven path:

```
/blobs/sha256/<first2>/<next2>/<full-hex-digest>
```

The Maven-layout path (`/com/example/widget/1.2.3/widget-1.2.3.jar`) is a *logical* name that the index maps to a content hash. This buys several things at once:

- **Automatic dedup.** Identical bytes (common for re-tagged releases, relocations, or the same artifact under multiple coordinates) are stored once.
- **Integrity by construction.** The address *is* the checksum. A storage node physically cannot serve corrupted bytes under a given address without the client detecting it (the client already verifies `.sha1`/`.sha256`).
- **Trustless federation.** Because the index records the expected SHA-256 and the client verifies it, the central operator does not have to trust publisher-run storage nodes. A compromised Outpost can withhold or delay bytes (availability), but cannot forge them (integrity). This is what makes self-hosting safe to allow.
- **Cheap mirroring.** Pinning an artifact elsewhere is just copying blobs by hash; no path rewriting.

The mapping from Maven path → content hash lives in the **index DB**, not on the storage node. The storage node is "dumb": a content-addressed blob store with an HTTP front door. A Outpost reference implementation is therefore thin — it can be a few hundred lines wrapping any S3-compatible bucket, plus a small "publish notify" client.

### 3.2 What a publisher runs

A self-hosting publisher needs:

1. An S3-compatible bucket (Cloudflare R2 is the standout choice: **zero egress fees**, which makes self-hosting nearly free for a typical library).
2. The Outpost agent, which: receives `mvn deploy` PUTs (or watches a bucket), computes hashes, writes blobs content-addressed, and sends a **signed publish manifest** to the central index.

That's it. No database, no server state beyond the bucket.

### 3.3 The signed publish manifest

When a publisher pushes a new version, their Outpost sends the index a manifest like:

```json
{
  "coordinates": { "groupId": "com.example", "artifactId": "widget", "version": "1.2.3" },
  "files": [
    { "classifier": null, "extension": "jar",
      "sha256": "9f2c…", "sha512": "…", "size": 184320,
      "blob_url": "https://cdn.example.com/blobs/sha256/9f/2c/9f2c…" },
    { "classifier": null, "extension": "pom",
      "sha256": "1a4b…", "size": 2048,
      "blob_url": "https://cdn.example.com/blobs/sha256/1a/4b/1a4b…" },
    { "classifier": "sources", "extension": "jar", "sha256": "…", "blob_url": "…" }
  ],
  "pgp": { "key_fingerprint": "ABCD…", "asc_sha256": "…" },
  "published_at": "2026-06-16T06:31:05Z",
  "manifest_signature": "<detached PGP sig over canonical manifest bytes>"
}
```

The index verifies the manifest signature against the namespace's registered key, verifies the POM is well-formed, optionally fetches-and-rehashes a sample of blobs to confirm the Outpost is actually serving them, then commits the version to the catalog. The bytes never pass through the index.

---

## 4. Index plane: database design

The index is the heart of the system and the only stateful component the central operator must run with strong consistency. It is deliberately a boring relational schema — PostgreSQL — because the access patterns are simple, the data is small, and operational maturity matters more than cleverness here.

### 4.1 Entity-relationship overview

```mermaid
erDiagram
    NAMESPACE ||--o{ COORDINATE : owns
    NAMESPACE ||--o{ NAMESPACE_KEY : "authorized by"
    NAMESPACE ||--o{ STORAGE_BACKEND : "default storage"
    COORDINATE ||--o{ VERSION : has
    VERSION ||--o{ ARTIFACT_FILE : contains
    ARTIFACT_FILE }o--|| BLOB : "points to"
    BLOB ||--o{ BLOB_LOCATION : "stored at"
    STORAGE_BACKEND ||--o{ BLOB_LOCATION : hosts
    VERSION ||--o{ SNAPSHOT_BUILD : "(if snapshot)"
    PUBLISH_EVENT }o--|| VERSION : records

    NAMESPACE {
        bigint id PK
        text namespace "e.g. com.example (verified prefix)"
        text owner_account
        text verification_method "DNS TXT / OIDC / etc"
        timestamptz verified_at
        text hosting_mode "outpost | central | depot"
    }
    NAMESPACE_KEY {
        bigint id PK
        bigint namespace_id FK
        text pgp_fingerprint
        text public_key_armored
        timestamptz added_at
        timestamptz revoked_at "nullable"
    }
    COORDINATE {
        bigint id PK
        bigint namespace_id FK
        text group_id
        text artifact_id
        text latest_version "denormalized cache"
        text release_version "denormalized cache"
        timestamptz last_updated
    }
    VERSION {
        bigint id PK
        bigint coordinate_id FK
        text version "1.2.3 or 1.2.3-SNAPSHOT"
        bool is_snapshot
        text packaging "jar/pom/war/…"
        timestamptz published_at
        text status "active | yanked | quarantined"
    }
    SNAPSHOT_BUILD {
        bigint id PK
        bigint version_id FK
        text timestamp_value "20260616.063105"
        int build_number
        text resolved_version "1.2.3-20260616.063105-7"
        timestamptz updated
    }
    ARTIFACT_FILE {
        bigint id PK
        bigint version_id FK
        text classifier "nullable: sources, javadoc"
        text extension "jar, pom, jar.asc, …"
        bigint blob_id FK
        bigint size_bytes
    }
    BLOB {
        bigint id PK
        text sha256 UK
        text sha512
        text sha1 "legacy compat"
        text md5 "legacy compat"
        bigint size_bytes
        int refcount
    }
    STORAGE_BACKEND {
        bigint id PK
        text kind "r2 | s3 | gcs | http | central"
        text base_url
        bool operator_hosted
        timestamptz health_checked_at
        text health_status
    }
    BLOB_LOCATION {
        bigint id PK
        bigint blob_id FK
        bigint storage_backend_id FK
        text object_key "content-addressed path"
        bool is_primary
        timestamptz verified_at
    }
    PUBLISH_EVENT {
        bigint id PK
        bigint version_id FK
        bigint namespace_id FK
        text source_ip
        bigint total_bytes
        text manifest_sig_status
        timestamptz created_at
    }
```

### 4.2 Why this shape

A few deliberate design decisions:

- **`BLOB` is separated from `ARTIFACT_FILE`.** A blob is the physical content (identified by hash, deduplicated, refcounted). An artifact file is the *logical Maven name* that points at a blob. This is the metadata/artifact split rendered in the schema: the entire left side of the diagram (namespace → coordinate → version → artifact_file) is pure metadata the central operator always holds; `BLOB_LOCATION` is the bridge to the storage plane, and `STORAGE_BACKEND` describes plane membership.

- **`BLOB_LOCATION` is many-to-one with `BLOB`.** One blob can live in several places at once: the publisher's Outpost *and* a community Depot *and* the central store. The resolver picks the best location per request (healthiest, cheapest, geographically closest). This is what makes availability resilient even though storage is federated — losing a publisher's Outpost degrades to a mirror without any coordinate-level change.

- **`SNAPSHOT_BUILD` is a separate table.** Release versions are immutable and need none of this. SNAPSHOTs accrete builds; the version-level `maven-metadata.xml` is generated from the latest row here. Keeping it separate keeps the hot release path clean and lets us apply different retention (e.g., keep only the last N snapshot builds, or decline to host snapshot bytes centrally at all).

- **Denormalized `latest_version`/`release_version` on `COORDINATE`.** The artifact-level `maven-metadata.xml` needs `<latest>`, `<release>`, and the full `<versions>` list. The list comes from a `VERSION` query; the two pointers are cached on the coordinate row and updated transactionally on publish, so generating metadata is one indexed lookup plus one cheap version scan.

- **`status` on `VERSION` (active/yanked/quarantined).** Maven Central famously does not allow deletes. We preserve that immutability guarantee for `active`, but add `yanked` (hidden from metadata, bytes may be GC'd) and `quarantined` (held pending malware/abuse review before first publication) as first-class states — addressing abuse without breaking reproducibility of already-resolved builds.

### 4.3 Indexing & sizing

Primary hot-path indexes:

- `COORDINATE (group_id, artifact_id)` unique — the resolve entry point.
- `VERSION (coordinate_id, version)` unique.
- `BLOB (sha256)` unique — dedup and integrity lookups.
- `ARTIFACT_FILE (version_id, classifier, extension)` unique — path resolution.

**Sizing reality check.** A generous estimate per version is ~2 KB of relational data (coordinate refs, a handful of artifact_file rows, blob hashes). Even at 100 million versions — several times today's Maven Central — that's ~200 GB of primary data plus indexes. That fits on a single well-provisioned managed Postgres node (e.g., a mid-tier RDS/Cloud SQL instance) with a read replica for safety. **The expensive thing about Maven Central was never the metadata; it was the bytes and the egress, and those have been moved off the central books.**

---

## 5. Data flows

### 5.1 Resolving a release artifact (the 99% path)

```mermaid
sequenceDiagram
    participant M as mvn / gradle
    participant CDN as CDN edge
    participant R as Resolver (index)
    participant DB as Index DB
    participant S as Storage node (Outpost / R2)

    M->>CDN: GET /com/example/widget/1.2.3/widget-1.2.3.jar
    alt cached at edge (warm)
        CDN-->>M: 200 + bytes (origin untouched)
    else cache miss (cold)
        CDN->>R: GET (same path)
        R->>DB: lookup coordinate+version+file → blob → best location
        DB-->>R: sha256, storage_backend, object_key
        R-->>CDN: 302 Location: https://outpost.example/blobs/sha256/9f/2c/…
        CDN->>S: GET blob
        S-->>CDN: 200 + bytes
        CDN-->>M: 200 + bytes (now cached)
    end
    M->>M: verify .sha1/.sha256 (independent integrity check)
```

The first fetch of a given release artifact costs the index one redirect; every subsequent fetch anywhere in the world is served from CDN edge with zero origin involvement. Because release artifacts are immutable, the cache TTL can be effectively infinite (`Cache-Control: public, immutable, max-age=31536000`).

### 5.2 Generating `maven-metadata.xml`

The mutable metadata files are generated on demand and cached briefly (short TTL, e.g. 60 s, or purged on publish):

```mermaid
sequenceDiagram
    participant M as mvn / gradle
    participant CDN as CDN edge
    participant Meta as Metadata service
    participant DB as Index DB

    M->>CDN: GET /com/example/widget/maven-metadata.xml
    alt cached (within short TTL)
        CDN-->>M: 200 + XML
    else miss or purged
        CDN->>Meta: GET (same path)
        Meta->>DB: SELECT versions, latest, release for coordinate
        DB-->>Meta: rows
        Meta->>Meta: render <metadata>…<versioning>…</metadata>
        Meta-->>CDN: 200 + XML (Cache-Control: max-age=60)
        CDN-->>M: 200 + XML
    end
```

On publish, the index issues a CDN purge for exactly the two affected metadata paths (artifact-level, and version-level if SNAPSHOT). Everything else stays cached.

### 5.3 Publishing (HTTP PUT deploy → self-hosted Outpost)

```mermaid
sequenceDiagram
    participant M as mvn deploy
    participant Pod as Outpost agent
    participant Bucket as R2 / S3 bucket
    participant Idx as Publish intake (index)
    participant DB as Index DB

    M->>Pod: PUT widget-1.2.3.jar, .pom, .asc, checksums
    Pod->>Pod: compute sha256/sha512/sha1/md5
    Pod->>Bucket: write blobs content-addressed
    Pod->>Idx: signed publish manifest (coords, hashes, blob URLs, PGP sig)
    Idx->>Idx: verify manifest signature vs namespace key
    Idx->>Idx: validate POM, coordinates within verified namespace
    Idx->>Bucket: (sampled) HEAD/GET to confirm blobs are live & hashes match
    Idx->>DB: BEGIN; upsert blobs, version, artifact_files, locations; update coordinate caches; COMMIT
    Idx->>Idx: purge CDN metadata paths
    Idx-->>Pod: 201 Created (or 422 with validation errors)
    Pod-->>M: 201 Created
```

For publishers who don't self-host, the same flow runs against the **central store** as the storage backend; the only difference is the operator is now paying for those bytes, which is the legitimate, opt-in basis for a hosted-tier fee or quota.

---

## 6. Security, integrity & abuse handling

A federated model widens the trust surface, so integrity is non-negotiable and is the thing that makes federation safe.

**Namespace ownership.** A namespace (e.g. `com.example`) is claimed and verified once — DNS TXT record (mirroring Sonatype's current approach), or OIDC for well-known forges (e.g., `io.github.<user>` verified via GitHub identity). Only registered PGP keys for that namespace may sign publish manifests. This prevents typosquatting at the namespace boundary and prevents a publisher from publishing into someone else's coordinates.

**Content integrity end to end.** Every blob is addressed and recorded by SHA-256/512. The index stores the expected hashes; the client independently verifies on download (it already does). The result: even if a storage node is malicious or compromised, it cannot serve altered bytes without the client rejecting them. A publisher-run Outpost is therefore *availability*-trusted but not *integrity*-trusted, which is exactly the right boundary for letting people host their own bytes.

**Signature continuity.** Publish manifests are PGP-signed; the per-namespace key set is append-only with explicit revocation timestamps, so the history of "who could sign what, when" is auditable. Artifact `.asc` files remain present for clients/tools that verify them directly.

**Abuse & malware.** New first-publications enter `quarantined` and are scanned (the open-source malware-scanning ecosystem is mature) before going `active`. This addresses the abuse-management cost Sonatype cites — without it falling on the read path or on honest publishers. Yanking moves a version to `yanked` (removed from metadata, eligible for blob GC) while never mutating already-published immutable coordinates that downstream builds may pin.

**Immutability guarantee preserved.** Like Central, an `active` release version's bytes never change. This is what makes the aggressive CDN caching safe and what makes builds reproducible.

---

## 7. The cost & operations model (the actual point)

The brief asked to optimize for minimal day-two operational burden and ongoing expense. Here is how each major Maven Central cost line is addressed:

| Cost driver (Maven Central today) | This design |
|---|---|
| **Egress of artifact bytes** (the dominant cost; ~83% of bandwidth from ~1% of consumers per Sonatype) | Removed from the central operator via 302-redirect + CDN. Self-hosted Outposts on zero-egress storage (R2) bear it for free; CDN absorbs the rest. The operator pays egress only for *opt-in* centrally-hosted bytes — and can price that. |
| **Storage growth of all artifacts forever** | Federated. Publishers store their own bytes. Central operator stores only metadata (hundreds of GB total) plus whatever it opts to host or the community opts to pin. |
| **Metadata processing / indexing** | A single managed Postgres + read replica. Small data, simple queries, no exotic infrastructure. |
| **Serving infrastructure** | Stateless resolver + metadata services behind a CDN; autoscaling to near-zero. The hard, always-on component is just the database. |
| **Validation / abuse management** | Quarantine-on-first-publish + scanning, on the write path only (low volume relative to reads). |

**Day-two burden.** The only genuinely stateful, must-not-lose, must-stay-consistent component is the index database. Everything else (resolver, metadata generator, publish intake, CDN, storage) is stateless and horizontally trivial, or is someone else's bucket. The operational on-call surface collapses to: *is Postgres healthy, and is the CDN healthy.* Backups are a standard managed-Postgres concern. There is no fleet of storage servers to babysit, no petabyte filesystem to fsck, no egress bill that scales with the ecosystem's popularity.

**Resilience of the commons.** Because `BLOB` can have multiple `BLOB_LOCATION`s, a foundation or community fund can pin critical artifacts independently of their publishers. If a publisher's Outpost vanishes, the resolver fails over to a Depot automatically. The commons gets a durability guarantee for what matters, funded deliberately, rather than an undifferentiated obligation to host everything anyone ever pushed.

---

## 8. Implementation plan

A phased plan that produces something useful early and defers the operationally heavy pieces.

### Phase 0 — Spec & conformance harness (2–3 weeks)
- Write a precise spec of the resolve and publish contracts (§1).
- Build a **conformance test suite**: a battery of real `mvn` and `gradle` resolves against a server, covering release resolution, SNAPSHOT timestamp resolution, version ranges, `LATEST`/`RELEASE`, classifiers (sources/javadoc), checksums, and `.asc`. This is the executable definition of "Maven-compatible" and the regression net for everything after.
- Deliverable: a failing-but-comprehensive test suite and a written protocol spec.

### Phase 1 — Read-path MVP, single hosted backend (4–6 weeks)
- Postgres schema (§4) with migrations.
- Resolver service: coordinate → version → file → blob → location, returning 302s.
- Metadata service: generate artifact-level and version-level `maven-metadata.xml` from the DB.
- One storage backend: a single S3/R2 bucket, content-addressed.
- CDN in front with immutable caching for artifacts, short TTL + purge-on-publish for metadata.
- **Goal:** the conformance suite from Phase 0 passes end to end for releases and SNAPSHOTs against a hosted backend. At this point it's a working (centralized) Maven repo.

### Phase 2 — Publish path via HTTP PUT (3–4 weeks)
- Publish intake accepting `mvn deploy` PUTs against the central store.
- Namespace model + DNS-TXT verification + PGP key registration.
- POM validation, coordinate-within-namespace enforcement, quarantine state machine.
- Transactional commit + CDN metadata purge.
- **Goal:** a publisher can `mvn deploy` to the system and immediately resolve, exactly as with Central.

### Phase 3 — Federation: the Outpost (4–6 weeks)
- Outpost reference agent: accepts PUTs (or watches a bucket), content-addresses blobs, emits signed manifests.
- Index-side manifest verification, sampled blob re-hashing, `BLOB_LOCATION` wiring to external backends.
- Resolver location selection (health, primary/mirror, geo).
- Storage backend health checks and automatic failover between locations.
- **Goal:** a publisher hosts their own bytes on their own R2 bucket; clients resolve transparently; the central operator stores none of those bytes.

### Phase 4 — Hardening & commons features (ongoing)
- Multi-location mirroring / Depot pinning workflow; blob refcount GC for yanked versions.
- Malware scanning integration on the quarantine gate.
- Bundle-zip publish path (Portal-style) for parity with current Sonatype tooling.
- Optional stream-through proxy mode for the hosted tier (for proxy-hostile corporate networks).
- Observability: per-namespace publish/resolve metrics, storage-node health dashboards.
- Read replicas, PITR backups, DR runbook for the one stateful component.

### Migration / bootstrap consideration
To be adoptable, the resolver should support a **fall-through to upstream Maven Central** for coordinates it doesn't yet index — acting as a caching proxy for the long tail while publishers migrate. New publishes land natively; unmigrated dependencies resolve through the proxy and can be opportunistically pinned. This lets the system be *useful as a mirror on day one* and grow into a primary over time, rather than requiring a flag-day cutover.

---

## 9. Open questions & honest trade-offs

A few things worth deciding explicitly rather than pretending they're free:

- **Redirect-hostile networks.** A minority of locked-down corporate proxies block cross-origin 302s. The proxy-mode fallback (§2.1, §8 Phase 4) handles this but reintroduces egress for those clients; scope it to the hosted tier.
- **Availability of self-hosted Outposts.** A publisher who lets their bucket lapse breaks resolution for their artifacts unless mirrored. The multi-location model mitigates this, but the *policy* question — who funds pinning of which artifacts — is organizational, not technical, and needs an owner (a foundation, most plausibly).
- **SNAPSHOT economics.** SNAPSHOTs are the expensive, high-churn case and exactly what triggered Sonatype's pricing. The clean answer here is: the central index can *index* SNAPSHOTs but decline to *host* their bytes, forcing them onto publisher Outposts where the cost lands on whoever wants them. Worth deciding whether central even accepts SNAPSHOT hosting at all.
- **Trust bootstrapping for namespaces.** DNS-TXT and OIDC cover most cases, but migrating the existing `groupId` ownership graph from Central's records (if not available) requires either cooperation or a re-verification campaign.
- **Governance.** The whole value proposition rests on the central operator being a neutral, sustainably-funded steward (foundation, consortium) rather than a single commercial entity that could later re-introduce the same incentives. That's the real long-term risk, and it's a governance problem, not an architecture one.

---

# Part II — Access Control: Authentication, Authorization & Key Trust

The original draft treated namespace ownership as a single verified flag and waved at "registered PGP keys." That is the part that decides whether the whole thing is trustworthy, so it deserves to be the most rigorous section, not the most hand-wavy. This part specifies three layered mechanisms:

1. **Authorization** — who may publish into which namespace (the `com.google` problem), with allow-listing and fast revocation/banning.
2. **Attestation** — a *pluggable, per-namespace* policy for how a human or workload proves they're an authorized contributor (Microsoft wants "active `@microsoft.com`"; a hobby project wants "the maintainer said so").
3. **Key trust** — a real chain of custody for signing keys, so that a signature means "this came from someone the namespace owner authorized," not merely "someone uploaded a key to a keyserver once."

The guiding principle throughout: **GPG signatures are the compatibility floor, not the trust root.** Maven clients require a valid `.asc`, so we always produce one. But the *trust* in that signature comes from a chain we control and can verify — and where the publisher opts in, from identity-based (Sigstore/OIDC) signing, which the broader ecosystem has already standardized on (Maven Central added native Sigstore support in Jan 2025; npm's OIDC trusted publishing went GA in Jul 2025). We meet the old world's requirements while letting publishers move to the new world's guarantees.

---

## 10. The three-layer trust model

```mermaid
flowchart TB
    subgraph L3["Layer 3 — KEY TRUST (what a signature means)"]
        direction TB
        K1["Namespace signing root<br/>(owner-controlled key OR Sigstore identity policy)"]
        K2["Contributor signing keys<br/>certified by the root"]
        K3["Per-artifact GPG .asc<br/>(Maven compat floor)"]
        K1 -->|certifies| K2
        K2 -->|produces| K3
    end

    subgraph L2["Layer 2 — ATTESTATION (how you prove you belong)"]
        direction TB
        A1["Pluggable policy per namespace"]
        A2["email-domain | oidc-org | manual-allowlist | github-org | …"]
    end

    subgraph L1["Layer 1 — AUTHORIZATION (who may publish where)"]
        direction TB
        AZ1["Namespace ↔ verified owner"]
        AZ2["Contributor grants (role-scoped)"]
        AZ3["Ban / revoke list (global + per-ns)"]
    end

    L1 -->|gates| L2
    L2 -->|admits identities into| L3
    L3 -->|signs publishes validated against| L1
```

The layers compose strictly downward at *grant* time and upward at *publish* time:

- **Granting access:** the namespace owner (Layer 1) configures an attestation policy (Layer 2); identities that satisfy the policy are admitted and their signing keys get certified by the namespace root (Layer 3).
- **Publishing:** an incoming publish carries a signature (Layer 3) → the index verifies the signing key chains to a currently-valid namespace root and the signer's grant hasn't been revoked (Layer 1) → and, for sensitive operations or policies that require it, re-checks live attestation (Layer 2).

Each layer is independently revocable, which is what gives you fast incident response: ban an account globally (L1), tighten a namespace's policy (L2), or revoke a single compromised key (L3) — without disturbing the others.

---

## 11. Layer 1 — Authorization

### 11.1 Namespace ownership (solving `com.google`)

A namespace is a verified-prefix claim. Verification methods, in increasing order of automation:

| Method | Proof | Who it's for |
|---|---|---|
| **DNS TXT** | TXT record on the reverse-DNS domain (`google.com` → `com.google.*`) matching a challenge | Anyone owning the domain. The strong, general case. |
| **OIDC org binding** | An OIDC token from a provider whose verified org/domain claim matches the namespace | Orgs already federated (Microsoft Entra, Google Workspace, GitHub orgs) |
| **Forge identity** | `io.github.<user>` auto-granted on GitHub login (mirrors Central) | Individual OSS authors — zero-friction onboarding |
| **Manual review** | Operator/foundation grants after human check | Edge cases, legacy migrations, disputed prefixes |

The `com.google` problem is solved at this layer by construction: claiming `com.google` requires proving control of `google.com` (DNS) or presenting a `google.com`-verified OIDC token. A random contributor cannot satisfy either, so they can never become the *owner* of that namespace — and only an owner can admit contributors to it (§11.2). Sub-namespace claims are constrained too: `com.google.cloud` can only be claimed by the `com.google` owner or someone independently proving `cloud.google.com`. **Prefix ownership is hierarchical and parent owners gate their subtree.**

### 11.2 Contributor grants

Ownership is distinct from publish rights. The owner of a namespace issues **grants** to identities (humans or workloads), each scoped by role and optionally by coordinate pattern and expiry:

```mermaid
erDiagram
    NAMESPACE ||--o{ NAMESPACE_GRANT : issues
    PRINCIPAL ||--o{ NAMESPACE_GRANT : holds
    NAMESPACE_GRANT ||--o{ GRANT_AUDIT : "logged in"

    PRINCIPAL {
        bigint id PK
        text kind "human | workload"
        text external_id "OIDC sub / email / gh:org/repo"
        text display_name
        timestamptz banned_at "nullable (global ban)"
        text ban_reason
    }
    NAMESPACE_GRANT {
        bigint id PK
        bigint namespace_id FK
        bigint principal_id FK
        text role "owner | publisher | release-manager | read"
        text coordinate_pattern "nullable, e.g. com.google.cloud.*"
        timestamptz granted_at
        bigint granted_by FK
        timestamptz expires_at "nullable"
        timestamptz revoked_at "nullable"
        text revoke_reason
    }
    GRANT_AUDIT {
        bigint id PK
        bigint grant_id FK
        text action "create | revoke | modify"
        text actor
        timestamptz at
    }
```

Roles, smallest blast radius first:

- **read** — relevant only for private/staged repos; public reads are unauthenticated.
- **publisher** — may publish new versions to coordinates matching `coordinate_pattern`.
- **release-manager** — may also yank, promote from quarantine, manage SNAPSHOT retention.
- **owner** — may issue/revoke grants and change the attestation policy. The dangerous role; held by few, ideally with step-up auth.

`coordinate_pattern` matters in practice: a CI workload identity for one repo gets `publisher` scoped to exactly `com.example.widget.*`, so a compromise of that one workload can't publish `com.example.billing`.

### 11.3 Banning & revocation

Three independent kill-switches, all fast and all audited:

- **Global ban** (`PRINCIPAL.banned_at`): a compromised or malicious account is locked out everywhere instantly. All its grants are inert while banned.
- **Grant revocation** (`NAMESPACE_GRANT.revoked_at`): remove one identity's access to one namespace without touching anything else.
- **Key revocation** (Layer 3, §13): invalidate a specific signing key while leaving the principal and grant intact (e.g. a leaked key, fresh key re-issued).

Critically, **revocation never mutates already-published immutable versions.** A banned publisher's existing `active` artifacts remain resolvable (reproducibility is sacred), but they can publish nothing new, and any version still in `quarantined` can be held or rejected. If artifacts were published *after* a key was known-compromised, they're flagged `quarantined` for review rather than silently trusted — the transparency log (§13.4) is what lets us determine "what was signed when, by which key."

---

## 12. Layer 2 — Pluggable attestation

This is the requirement that Microsoft and a hobby project have very different needs. The answer is a **per-namespace attestation policy**: a declarative document, set by the namespace owner, that defines what an identity must prove to be admitted as a contributor (and, optionally, to be re-checked at publish time).

### 12.1 Policy as configuration

```yaml
# attestation policy for namespace "com.microsoft"
namespace: com.microsoft
version: 1
admit:                      # an identity may be granted a contributor role only if it satisfies ALL of:
  - type: oidc-org
    issuer: https://login.microsoftonline.com/<tenant>/v2.0
    require_claims:
      hd: microsoft.com     # verified domain claim
  - type: email-domain
    domains: [microsoft.com]
    verified: true          # email must be IdP-verified, not self-asserted
recheck_at_publish:         # re-verify liveness on every publish, not just at grant time
  - type: oidc-org
    issuer: https://login.microsoftonline.com/<tenant>/v2.0
    max_token_age: 15m
key_policy:
  require_sigstore_identity: true     # see Layer 3
  allowed_san_patterns: ["*@microsoft.com"]
```

```yaml
# attestation policy for a small OSS project
namespace: io.github.somemaintainer
version: 1
admit:
  - type: manual-allowlist          # the owner just lists who's allowed
    principals: ["gh:somemaintainer", "gh:trusted-contributor"]
recheck_at_publish: []              # no liveness re-check; grants are durable
key_policy:
  require_sigstore_identity: false  # classic GPG is fine
  require_root_certification: true  # but the key must still chain to the namespace root (§13)
```

### 12.2 The provider interface

Each `type` is a pluggable **attestation provider** behind one interface, so new providers (a new IdP, an enterprise SSO, a corporate badge system) drop in without touching the core:

```
interface AttestationProvider {
  // Called when admitting a principal to a grant, and optionally at publish time.
  evaluate(principal, evidence, policyParams) -> AttestationResult { satisfied, claims, expires_at, audit_blob }
}
```

Built-in providers:

| Provider | Evidence it consumes | Typical use |
|---|---|---|
| `email-domain` | IdP-verified email claim | "must be `@microsoft.com`" |
| `oidc-org` | OIDC token with org/tenant/domain claim | Enterprise SSO, GitHub-org membership |
| `manual-allowlist` | Owner-maintained list of principal IDs | Small OSS projects |
| `github-org` | GitHub org membership via OIDC | Org-scoped projects |
| `domain-control` | DNS/HTTP challenge | Re-prove domain at intervals |
| `trusted-publisher` | CI workload OIDC (GitHub Actions, GitLab, CircleCI) bound to a specific repo/workflow | Keyless automated release (the npm model) |

`recheck_at_publish` is the important knob: a high-assurance namespace re-validates a fresh OIDC token on *every* publish (so revoking someone in the corporate IdP instantly stops their releases), while a low-friction namespace treats the grant as durable. **Policy stringency is the namespace owner's choice, not the registry's mandate** — which is exactly the spread between Microsoft and a weekend project you described.

---

## 13. Layer 3 — Key trust (the heart of the request)

The status quo you correctly object to: Maven Central accepts a `.asc` if the corresponding public key exists on a public keyserver, and *anyone* can upload *any* key to a keyserver. So a signature proves only that "whoever made this had a key," not "this is someone authorized for `com.google`." We fix this by requiring every signing key to **chain to a namespace-controlled root of trust**, while still emitting a standard GPG `.asc` so Maven clients are unaffected.

There are two roots a namespace can choose between (or combine), both expressed through one `key_policy`:

### 13.1 Option A — Namespace-rooted GPG web of trust (classic, self-contained)

The namespace owner registers a **namespace root key** at verification time. Every contributor signing key must be **certified (signed) by that root key** (or by an intermediate key that is itself certified by the root). The index records and enforces this chain.

```mermaid
flowchart TB
    R["Namespace Root Key<br/>(registered at ownership verification,<br/>fingerprint pinned in index)"]
    I["Optional Intermediate /<br/>Release-Signing Key"]
    C1["Contributor Key — Alice"]
    C2["Workload Key — CI runner"]
    S1["widget-1.2.3.jar.asc"]
    S2["billing-2.0.0.jar.asc"]

    R -->|"signs (UID + usage cert)"| I
    R -->|"signs"| C1
    I -->|"signs"| C2
    C1 -->|produces| S1
    C2 -->|produces| S2

    style R fill:#1f2937,color:#fff
```

On publish, the index verifies:
1. The artifact `.asc` validates against signing key *K*.
2. *K*'s fingerprint is recorded for this namespace **and** there exists a valid certification path from the pinned namespace root to *K* (the root's signature over *K*, not revoked, not expired).
3. The signer principal holds a non-revoked grant covering these coordinates.

This is a *closed* web of trust: the registry doesn't care what's on public keyservers at all. The only key that matters is the one cryptographically descended from the root the owner proved control of. Uploading a random key to a keyserver buys an attacker nothing, because that key has no certification path to the root.

**Key rotation / revocation** is handled with standard OpenPGP mechanics, recorded in the index: the root issues a revocation certificate for a compromised contributor key (e.g. leaked CI secret); the index marks that key `revoked` with a timestamp; signatures made *after* the revocation timestamp are rejected, signatures made *before* remain valid (so prior releases don't suddenly become unverifiable). The root key itself is the crown jewel — kept offline / in an HSM, used only to certify intermediates.

### 13.2 Option B — Identity-bound keyless signing (Sigstore/OIDC, the modern path)

For publishers who'd rather not manage long-lived keys at all (which is most of them, and where the ecosystem is going), the root of trust is an **identity policy** rather than a key. At publish time:

1. The CI workload (or human) authenticates via OIDC to the namespace's configured issuer.
2. Fulcio issues a short-lived (~10 min) certificate binding that *identity* to an ephemeral key.
3. The artifact is signed with the ephemeral key; the signing event (digest, cert, identity) is recorded in a transparency log (Rekor).
4. The ephemeral key is discarded.

The index's `key_policy` specifies which identities are acceptable (`allowed_san_patterns: ["*@microsoft.com"]`, or `repo:myorg/myrepo:ref:refs/tags/*` for a CI workflow). A signature is trusted iff the certificate's identity matches the policy *and* the transparency-log entry checks out. **There is no standing key to steal, leak, or have to revoke** — the certificate expires in minutes, and trust is anchored to a live, policy-checked identity. This directly satisfies "stronger guarantees on signing keys," because the guarantee is now "a specific, currently-authorized identity produced this," provable against a public append-only log.

### 13.3 Maintaining Maven (GPG `.asc`) compatibility in both options

This is the crucial compatibility bridge. Maven clients want a `.asc` resolvable alongside the artifact, verifiable against a discoverable public key. We satisfy that in both options without weakening the chain:

- **Option A** already produces a real GPG `.asc` from the contributor key; we additionally publish the namespace root's public key and the certification chain, so a client (or auditor) doing deep verification can confirm the chain, while a vanilla client just sees a valid signature and a resolvable key. No client change required.
- **Option B**: the index (or a publish-side helper) emits a **GPG-compatible `.asc` from a namespace-scoped signing key whose authority is itself attested by the Sigstore identity event**, so the byte-level Maven contract (`.jar.asc` + discoverable key) is met, while the *authoritative* provenance lives in the transparency log and the in-toto/SLSA attestation stored beside the artifact. Put plainly: **GPG remains the lingua franca on the wire; Sigstore is the source of truth for trust.** A legacy client is satisfied; a modern verifier gets the strong guarantee.

In neither case does a Maven client need to know which option a namespace chose — the `.asc` is always there and always verifies. The difference is entirely in what the *registry* checked before accepting the publish, and in what a security-conscious consumer *can* additionally verify.

### 13.4 Signature transparency log

Independently of which option a namespace uses, the index keeps an **append-only, publicly-auditable log** of every publish: coordinates, content digests, signing key/identity, attestation result, timestamp. This is the same idea as Rekor and it's what makes after-the-fact incident response possible: when a key or account is found compromised, you can answer precisely "what did this key sign, and when, relative to the compromise?" — and quarantine exactly those versions rather than nuking everything or trusting blindly. The log is also what lets external monitors (à la Rekor Monitor) catch a malicious release the registry itself missed.

---

## 14. Schema additions

Folding Layers 1–3 into the Part I schema:

```mermaid
erDiagram
    NAMESPACE ||--o{ NAMESPACE_GRANT : issues
    NAMESPACE ||--|| ATTESTATION_POLICY : configured-by
    NAMESPACE ||--o{ NAMESPACE_KEY : "roots of trust"
    NAMESPACE_KEY ||--o{ NAMESPACE_KEY : certifies
    PRINCIPAL ||--o{ NAMESPACE_GRANT : holds
    PRINCIPAL ||--o{ SIGNING_KEY : controls
    NAMESPACE_KEY ||--o{ SIGNING_KEY : "certifies (Option A)"
    SIGNING_KEY ||--o{ PUBLISH_EVENT : signs
    PRINCIPAL ||--o{ ATTESTATION_RECORD : "proven by"
    PUBLISH_EVENT ||--|| TRANSPARENCY_ENTRY : recorded-in

    ATTESTATION_POLICY {
        bigint id PK
        bigint namespace_id FK
        jsonb admit_rules
        jsonb recheck_at_publish
        jsonb key_policy
        int version
        timestamptz updated_at
        bigint updated_by FK
    }
    NAMESPACE_KEY {
        bigint id PK
        bigint namespace_id FK
        text role "root | intermediate"
        text pgp_fingerprint "nullable if pure-Sigstore ns"
        text public_key_armored
        bigint certified_by FK "nullable; self for root"
        timestamptz added_at
        timestamptz revoked_at "nullable"
    }
    SIGNING_KEY {
        bigint id PK
        bigint principal_id FK
        text kind "gpg | sigstore-identity"
        text pgp_fingerprint "nullable for keyless"
        text identity_san "nullable for gpg, e.g. *@microsoft.com / repo:org/r:ref:…"
        bigint certified_by_namespace_key FK "nullable; required if Option A"
        timestamptz valid_from
        timestamptz revoked_at "nullable"
    }
    ATTESTATION_RECORD {
        bigint id PK
        bigint principal_id FK
        bigint namespace_id FK
        text provider_type
        jsonb claims
        timestamptz proven_at
        timestamptz expires_at
    }
    TRANSPARENCY_ENTRY {
        bigint id PK
        bigint publish_event_id FK
        text content_digest
        text signer_ref "key fingerprint or identity SAN"
        text attestation_summary
        bytea inclusion_proof
        timestamptz logged_at
    }
```

Notes on how this enforces the model:

- `ATTESTATION_POLICY` is the executable Layer-2 config; the publish path loads it and runs the named providers.
- `NAMESPACE_KEY` with a self-referential `certified_by` models the root→intermediate chain (Option A). A pure-Sigstore namespace may have no `NAMESPACE_KEY` rows at all and rely entirely on `key_policy` + `SIGNING_KEY.identity_san`.
- `SIGNING_KEY.certified_by_namespace_key` is the enforced chain link for Option A; the publish path rejects a GPG key with no valid certification path to a non-revoked root.
- `TRANSPARENCY_ENTRY` is append-only (enforced at the DB layer — no `UPDATE`/`DELETE` grant on the table) and is what §13.4 describes.

### 14.1 The publish authorization decision, end to end

```mermaid
sequenceDiagram
    participant P as Publisher (human or CI workload)
    participant Idx as Publish intake
    participant Pol as Policy engine
    participant DB as Index DB
    participant TLog as Transparency log

    P->>Idx: publish manifest (coords, digests, signature, OIDC token?)
    Idx->>DB: load namespace, grant for principal, attestation policy, key trust config
    alt principal globally banned OR no valid grant covering coords
        Idx-->>P: 403 (authorization failure)
    else authorized
        Idx->>Pol: run admit/recheck providers (Layer 2)
        alt attestation fails (e.g. OIDC token stale / domain claim missing)
            Idx-->>P: 403 (attestation failure)
        else attestation ok
            Idx->>Idx: verify artifact signature (Layer 3)
            alt Option A: GPG key has no valid cert path to namespace root, or key revoked
                Idx-->>P: 422 (untrusted signing key)
            else Option B: cert identity ∉ key_policy SANs, or no tlog entry
                Idx-->>P: 422 (identity not authorized to sign)
            else signature trusted
                Idx->>DB: commit version (quarantined → scan → active)
                Idx->>TLog: append transparency entry
                Idx-->>P: 201 Created
            end
        end
    end
```

Three independent gates — authorization, attestation, signature trust — each of which can fail closed, each independently revocable. That layering is what turns "a human reads a Jira ticket" into something automatic, auditable, and far stronger than the manual process it replaces.

---

## 15. How this maps to your three requirements

| Your requirement | Mechanism |
|---|---|
| **GPG signatures required (Maven compat)** | Every published artifact carries a standard GPG `.asc` with a resolvable public key, in both trust options (§13.3). Vanilla Maven/Gradle clients are unaffected and need no configuration. GPG is the wire-format floor. |
| **Configurable per-contributor attestation** | Per-namespace `ATTESTATION_POLICY` with pluggable providers (§12). Microsoft sets `oidc-org` + verified `@microsoft.com` with `recheck_at_publish`; a hobby project sets `manual-allowlist` with durable grants. Same engine, owner's choice of stringency. |
| **Stronger guarantees on signing keys** | Keys must chain to a namespace-controlled root — either GPG certification from a pinned root key (Option A, §13.1) or an identity policy enforced via Sigstore/OIDC short-lived certs + transparency log (Option B, §13.2). "Any key on a keyserver" is worthless because it has no path to the root. A public, append-only transparency log (§13.4) makes every signing event auditable and compromise scoping precise. |

And implicitly:

- **The `com.google` problem** is solved at Layer 1 by hierarchical, ownership-gated prefix verification (§11.1): you cannot own `com.google` without proving control of `google.com`, and only the owner admits contributors.
- **Banning bad actors** is three independent, instant, audited kill-switches (§11.3) that never violate the immutability of already-published artifacts.
- **Killing the manual Jira step** falls out for free: the human review is replaced by the policy engine, with manual review retained only as one provider among many, for the genuine edge cases.

---

## 16. Implementation sequencing for access control

Slotting into the Part I phases:

- **Phase 2 (publish path)** gains: `PRINCIPAL`/`NAMESPACE_GRANT`/`ATTESTATION_POLICY` tables; the `manual-allowlist`, `email-domain`, and `oidc-org` providers; the three-gate publish decision (§14.1); the global ban switch.
- **Phase 2.5 (new) — Key trust, Option A:** `NAMESPACE_KEY` root registration at namespace verification; GPG certification-path enforcement; key revocation handling; the transparency log table with append-only DB grants.
- **Phase 3 (federation)** gains: `trusted-publisher` (CI workload OIDC) and `github-org` providers — natural fit since Outposts are already CI-driven.
- **Phase 4 (hardening)** gains: Option B (Sigstore/Fulcio/Rekor integration) end to end, external transparency-log monitoring hooks, step-up auth for `owner`-role actions, and policy-change audit/notification.

The ordering is deliberate: Option A (self-contained GPG chain) ships first because it has no external dependencies and immediately beats the status quo; Option B (keyless) follows once the foundational identity plumbing exists, letting publishers opt into the stronger, lower-maintenance model as they're ready.
