package dev.jarhead.conformance

/**
 * The raw-HTTP wire surface as a compatibility-test table: every row is one request against the
 * repository root and the response the spec requires for it. The sections follow docs/spec/
 * resolve.md, and each row cites the requirement IDs it verifies. Adding a conformance case means
 * adding a row here; the file is meant to be readable as documentation of the protocol.
 *
 * Row anatomy: `get(path, seed = { publish }) { status(...); header(...); body(...); covers(...) }`
 * — the seed publishes the fixture content the path refers to, the block states the expected
 * response (status, headers, body rules) and the spec IDs.
 *
 * LAY-4 is not a row: its check needs the server reconfigured to redirect and two requests — one
 * that must see the redirect itself, one that must end up with the same bytes (HttpConformanceTest).
 */
val httpConformanceRows: List<HttpRow> = wireTable {
    val widgetSeed: RepoContent.() -> Unit = { release("com.example.deep:widget:1.2.3", classifiers = listOf("sources")) }

    // The fixture set behind the `g/a` family below: three releases and one timestamped snapshot.
    val gaSeed: RepoContent.() -> Unit = {
        release("g:a:1.0")
        release("g:a:1.9")
        release("g:a:1.10")
        snapshot("g:a:2.0-SNAPSHOT", timestamp = "20260102.030405", buildNumber = 7, classifiers = listOf("sources"))
    }

    val signedSeed: RepoContent.() -> Unit = {
        release("g:signed:1.0", signed = true)
        release("g:plain:1.0")
    }

    // -- Layout (docs/spec/resolve.md, "Layout") ------------------------------------------------

    // LAY-1: the path of a file is a function of its coordinates.
    get("com/example/deep/widget/1.2.3/widget-1.2.3.pom", seed = widgetSeed) {
        status(200)
        body(fixture("com.example.deep:widget:1.2.3").pom)
        covers("LAY-1")
    }
    get("com/example/deep/widget/1.2.3/widget-1.2.3.jar", seed = widgetSeed) {
        status(200)
        body(fixture("com.example.deep:widget:1.2.3").jar)
        covers("LAY-1")
    }
    get("com/example/deep/widget/1.2.3/widget-1.2.3-sources.jar", seed = widgetSeed) {
        status(200)
        body(fixture("com.example.deep:widget:1.2.3").classifier("sources").jar)
        covers("LAY-1")
    }

    // LAY-2: GET returns the exact stored bytes. Release files also carry the CCH-1 caching rules
    // and the CCH-3 no-cookie rule.
    get("g/a/1.0/a-1.0.jar", seed = gaSeed) {
        status(200)
        body(fixture("g:a:1.0").jar)
        header(longCacheable())
        header(noCookies())
        covers("LAY-2", "CCH-1", "CCH-3")
    }

    // LAY-2: HEAD carries the same Content-Length and no body.
    head("g/a/1.0/a-1.0.jar", seed = gaSeed) {
        status(200)
        header(contentLength(of = fixture("g:a:1.0").jar))
        body(emptyBody)
        covers("LAY-2")
    }

    // LAY-2, LAY-5 (no authentication) and the release-file caching rules, for the POM.
    get("g/a/1.0/a-1.0.pom", seed = gaSeed) {
        status(200)
        body(fixture("g:a:1.0").pom)
        header(longCacheable())
        header(noCookies())
        noHeader("www-authenticate")
        covers("LAY-2", "LAY-5", "CCH-1", "CCH-3")
    }

    // CHK-1, CHK-2, CHK-3: every checksum sibling of a stored release file is served and correct,
    // and itself follows the CCH-1/CCH-3 release-file rules.
    checksumSiblings("g/a/1.0/a-1.0.jar", fixture("g:a:1.0").jar, seed = gaSeed) {
        header(longCacheable())
        header(noCookies())
    }
    checksumSiblings("g/a/1.0/a-1.0.pom", fixture("g:a:1.0").pom, seed = gaSeed) {
        header(longCacheable())
        header(noCookies())
    }

    // CHK-1..CHK-4: the metadata's checksum siblings are served and correct, and the `.sha1` must
    // describe the current metadata — the seed publishes several versions, so the metadata was
    // rewritten after it first appeared.
    checksumSiblings("g/a/maven-metadata.xml", fixture("g:a").metadata, seed = gaSeed, specs = { algorithm ->
        when (algorithm) {
            Checksum.SHA1 -> setOf("CHK-1", "CHK-3", "CHK-4")
            Checksum.MD5 -> setOf("CHK-1", "CHK-3")
            else -> setOf("CHK-2", "CHK-3")
        }
    })

    // CHK-6: checksum files are not themselves checksummed.
    get("g/a/1.0/a-1.0.jar.sha1.sha1", seed = gaSeed) {
        status(404)
        covers("CHK-6")
    }

    // LAY-3: a missing file is 404, not an error page, not a redirect — even an unknown coordinate.
    get("g/a/1.0/a-1.0-nope.jar", seed = gaSeed) {
        status(404)
        header(noCookies())
        covers("LAY-3", "CCH-3")
    }
    head("g/a/1.0/a-1.0-nope.jar", seed = gaSeed) {
        status(404)
        covers("LAY-3")
    }
    get("g/unknown/1.0/unknown-1.0.pom") {
        status(404)
        covers("LAY-3")
    }

    // SIG-1: a signed file's `.asc` is an armored signature over exactly the served bytes.
    get("g/signed/1.0/signed-1.0.jar", seed = signedSeed) {
        status(200)
        body(fixture("g:signed:1.0").jar)
        covers("SIG-1")
    }
    get("g/signed/1.0/signed-1.0.jar.asc", seed = signedSeed) {
        status(200)
        body(pgpSignatureOver(fixture("g:signed:1.0").jar))
        covers("SIG-1")
    }
    // SIG-2: an unsigned file has no `.asc`.
    get("g/plain/1.0/plain-1.0.jar.asc", seed = signedSeed) {
        status(404)
        covers("SIG-2")
    }

    // -- Metadata (docs/spec/resolve.md, "Metadata") ---------------------------------------------

    // MET-1, MET-2, MET-3, MET-6: artifact-level metadata lists every version in Maven order, with
    // the derived release/latest and a yyyyMMddHHmmss lastUpdated. Mutable, so it also carries the
    // CCH-2/CCH-3 rules.
    get("g/a/maven-metadata.xml", seed = gaSeed) {
        status(200)
        body(artifactMetadata("g:a", versions = listOf("1.0", "1.9", "1.10", "2.0-SNAPSHOT")))
        header(shortLived())
        header(noCookies())
        covers("MET-1", "MET-2", "MET-3", "MET-6", "CCH-2", "CCH-3")
    }

    // MET-4, MET-5: version-level metadata points at the timestamped files, which all exist.
    get("g/a/2.0-SNAPSHOT/maven-metadata.xml", seed = gaSeed) {
        status(200)
        body(snapshotMetadata("g:a:2.0-SNAPSHOT", timestamp = "20260102.030405", buildNumber = 7, classifiers = listOf("sources")))
        header(shortLived())
        header(noCookies())
        covers("MET-4", "MET-5", "CCH-2", "CCH-3")
    }

    // LAY-2 and CCH-2: a timestamped SNAPSHOT file is served exactly and expires quickly.
    get("g/a/2.0-SNAPSHOT/a-2.0-20260102.030405-7.jar", seed = gaSeed) {
        status(200)
        body(fixtureFile("g/a/2.0-SNAPSHOT/a-2.0-20260102.030405-7.jar"))
        header(shortLived())
        header(noCookies())
        covers("LAY-2", "CCH-2", "CCH-3")
    }
}

/**
 * Four rows: the `.sha1`/`.md5`/`.sha256`/`.sha512` siblings of one stored file. [more] adds
 * further response expectations (e.g. the caching rules for release files); [specs] maps each
 * algorithm to the requirement IDs its row verifies.
 */
private fun TableBuilder.checksumSiblings(
    path: String,
    of: FixtureRef,
    seed: RepoContent.() -> Unit = {},
    specs: (Checksum) -> Set<String> = ::requiredChecksumSpecs,
    more: Respond.() -> Unit = {},
) = Checksum.entries.forEach { algorithm ->
    get("$path.${algorithm.extension}", seed = seed) {
        status(200)
        body(checksumOf(of, algorithm))
        more()
        covers(*specs(algorithm).toTypedArray())
    }
}

/** CHK-1 requires sha1 and md5; sha256/sha512 are CHK-2 (served correctly, when served); CHK-3 all. */
private fun requiredChecksumSpecs(algorithm: Checksum) =
    if (algorithm == Checksum.SHA1 || algorithm == Checksum.MD5) setOf("CHK-1", "CHK-3") else setOf("CHK-2", "CHK-3")
