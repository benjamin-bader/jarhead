package dev.jarhead.conformance

import dev.jarhead.conformance.Checks.child
import dev.jarhead.conformance.Checks.children
import dev.jarhead.conformance.Checks.parse
import dev.jarhead.conformance.Checks.text

/** The HTTP methods the wire table uses; `PUT` arrives with publish, in Phase 2. */
enum class Method { GET, HEAD }

private val HEX_DIGEST = Regex("[0-9a-f]+")
private val WHITESPACE = Regex("\\s+")
private val TIMESTAMP_14 = Regex("""\d{14}""")
private val MAX_AGE = Regex("""max-age=(\d+)""")

/** One request row of the wire-protocol table: a URL and the response the spec demands for it. */
class HttpRow(
    val method: Method,
    /** Path relative to the repository root, e.g. `g/a/1.0/a-1.0.jar`. */
    val path: String,
    /** The requirement IDs from docs/spec this row verifies. */
    val specs: Set<String>,
    /** Publishes the fixture content this row's URL refers to. */
    val seed: RepoContent.() -> Unit,
    val requestHeaders: Map<String, String> = emptyMap(),
    val requestBody: ByteArray? = null,
    val expectedStatus: Int,
    val expectedHeaders: List<HeaderExpectation> = emptyList(),
    val expectedBodies: List<BodyExpectation> = emptyList(),
) {
    /** How the row reads in test output, e.g. `GET g/a/1.0/a-1.0.jar [CCH-1 LAY-2]`. */
    val label: String get() = "$method $path [${specs.sorted().joinToString(" ")}]"

    /** Send the request against [repo] and return every way the response deviates from this row. */
    fun violations(repo: RepoUnderTest): List<String> {
        val response = Http.request(method.name, "${repo.url}/$path", requestHeaders, requestBody)
        val evaluation = Evaluation(repo.url, repo.content)
        return buildList {
            if (response.status != expectedStatus) add("status was ${response.status}, expected $expectedStatus")
            expectedHeaders.forEach { addAll(it.violations(response, evaluation)) }
            expectedBodies.forEach { addAll(it.violations(response, evaluation)) }
        }
    }

    override fun toString() = label
}

/** What a body or header rule may consult: the repository base URL and the recorded fixture bytes. */
class Evaluation(val baseUrl: String, val fixtures: FixtureSource)

/** Read-only view of the fixture bytes a [RepoContent] published, by repository-relative path. */
fun interface FixtureSource {
    operator fun get(path: String): ByteArray?
}

/** One expectation about a response header. */
fun interface HeaderExpectation {
    fun violations(response: Response, evaluation: Evaluation): List<String>
}

/** CCH-1: release files must not be marked no-store/no-cache and should allow long caching. */
fun longCacheable() = HeaderExpectation { response, _ -> cacheControlViolations(response, mutable = false) }

/** CCH-2: metadata and SNAPSHOT files must not be marked immutable and should expire quickly. */
fun shortLived() = HeaderExpectation { response, _ -> cacheControlViolations(response, mutable = true) }

/** CCH-3: no Set-Cookie, so shared caches stay cacheable. */
fun noCookies() = HeaderExpectation { response, _ ->
    if (response.hasHeader("set-cookie")) listOf("set-cookie present: ${response.header("set-cookie")}") else emptyList()
}

/** LAY-2: the Content-Length must equal the stored size of the fixture file [of]. */
fun contentLength(of: FixtureRef) = HeaderExpectation { response, evaluation ->
    val expected = evaluation.fixtures[of.path]?.size
    val actual = response.header("content-length")
    when {
        expected == null -> listOf("no fixture content recorded for ${of.path}")
        actual != expected.toString() -> listOf("content-length: $actual, expected $expected")
        else -> emptyList()
    }
}

private fun cacheControlViolations(response: Response, mutable: Boolean): List<String> {
    val control = response.header("cache-control").orEmpty()
    val maxAge = MAX_AGE.find(control)?.groupValues?.get(1)?.toLongOrNull()
    val allowsLongCaching = "immutable" in control || (maxAge ?: 0L) >= 86_400L
    val expiresQuickly = "no-cache" in control || (maxAge != null && maxAge <= 300L)
    return buildList {
        if (!mutable && ("no-store" in control || "no-cache" in control)) add("cache-control forbids caching an immutable file: $control")
        if (!mutable && !allowsLongCaching) add("cache-control should allow long caching: $control")
        if (mutable && "immutable" in control) add("cache-control marks a mutable file immutable: $control")
        if (mutable && !expiresQuickly) add("cache-control should expire quickly: $control")
    }
}

/** One expectation about a response body. */
fun interface BodyExpectation {
    fun violations(response: Response, evaluation: Evaluation): List<String>
}

/** The body must be empty, e.g. for `HEAD`. */
val emptyBody = BodyExpectation { response, _ ->
    if (response.body.isEmpty()) emptyList() else listOf("expected no body, got ${response.body.size} bytes")
}

/** The body must be exactly [text] (UTF-8). */
fun exact(text: String): BodyExpectation = exact(text.toByteArray(Charsets.UTF_8))

/** The body must be exactly [bytes]. */
fun exact(bytes: ByteArray) = BodyExpectation { response, _ ->
    if (response.body.contentEquals(bytes)) emptyList() else listOf("body differs from the expected ${bytes.size} bytes")
}

/** The body must contain a match of [regex] over its UTF-8 text, e.g. a timestamp format. */
fun matching(regex: String) = BodyExpectation { response, _ ->
    if (Regex(regex).containsMatchIn(response.text)) emptyList() else listOf("body does not match /$regex/")
}

/** A reference to fixture content, resolved to the bytes [RepoContent] published for [path]. */
class FixtureRef internal constructor(internal val path: String) : BodyExpectation {
    override fun violations(response: Response, evaluation: Evaluation): List<String> {
        val expected = evaluation.fixtures[path] ?: return listOf("no fixture content recorded for $path")
        return if (response.body.contentEquals(expected)) emptyList() else listOf("body differs from the fixture bytes of $path")
    }

    override fun toString() = "fixture $path"
}

/** Refers to generated fixture content in GAV notation: `fixture("g:a:1.0").jar` is `g/a/1.0/a-1.0.jar`. */
fun fixture(coordinates: String): FixtureCoordinates = FixtureCoordinates(gav(coordinates))

class FixtureCoordinates internal constructor(private val gav: Gav, private val classifier: String? = null) {
    /** `<artifactId>-<version>[-<classifier>].jar` in the version directory. */
    val jar: FixtureRef get() = at("$stem.jar")

    /** `<artifactId>-<version>[-<classifier>].pom`. */
    val pom: FixtureRef get() = at("$stem.pom")

    /** The artifact-level `maven-metadata.xml`; the version part of the coordinates is irrelevant to its URL. */
    val metadata: FixtureRef get() = FixtureRef("${gav.artifactDir}/maven-metadata.xml")

    /** A classifier artifact: `fixture("g:a:1.0").classifier("sources").jar`. */
    fun classifier(name: String) = FixtureCoordinates(gav, name)

    private val stem get() = "${gav.artifact}-${gav.version}${classifier?.let { "-$it" }.orEmpty()}"

    private fun at(name: String) = FixtureRef("${gav.dir}/$name")
}

/** Refers to fixture content by its literal path, e.g. a timestamped SNAPSHOT file. */
fun fixtureFile(path: String) = FixtureRef(path.trimStart('/'))

/**
 * CHK-3: the body must be the lowercase hex digest of the fixture bytes [of], per [algorithm],
 * optionally followed by whitespace and a file name.
 */
fun checksumOf(of: FixtureRef, algorithm: Checksum) = BodyExpectation { response, evaluation ->
    val expected = evaluation.fixtures[of.path]
    val token = response.text.trim().split(WHITESPACE, limit = 2).first()
    when {
        expected == null -> listOf("no fixture content recorded for ${of.path}")
        !token.matches(HEX_DIGEST) -> listOf("not a lowercase hex digest: ${response.text}")
        token != algorithm.hex(expected) -> listOf("${algorithm.extension} digest does not match the file")
        else -> emptyList()
    }
}

/** MET-6: the body must be well-formed XML, UTF-8. */
fun wellFormedXml() = BodyExpectation { response, _ ->
    runCatching { parse(response.body) }.fold(
        onSuccess = { emptyList() },
        onFailure = { listOf("not well-formed XML: ${it.message}") },
    )
}

/**
 * MET-1..MET-3 and MET-6: the body must be a well-formed artifact-level `maven-metadata.xml` for
 * [coordinates] (`group:artifact`), listing exactly [versions] in ascending Maven order, with the
 * `<release>`/`<latest>` the spec derives from them and a `yyyyMMddHHmmss` `lastUpdated`.
 */
fun artifactMetadata(coordinates: String, versions: List<String>) = BodyExpectation { response, _ ->
    val (group, artifact) = splitCoordinates(coordinates)
    val problems = Checks.artifactMetadataViolations(response, Gav(group, artifact, ""))
    val listed = runCatching { parse(response.body) }.getOrNull()
        ?.child("versioning")?.child("versions")?.children("version")?.map { it.textContent.trim() }
    if (listed != null && listed != versions) problems + "versions are $listed, expected $versions" else problems
}

private fun splitCoordinates(coordinates: String): Pair<String, String> {
    val parts = coordinates.split(':')
    require(parts.size >= 2) { "expected group:artifact, got $coordinates" }
    return parts[0] to parts[1]
}

/**
 * MET-4 and MET-5: the body must be a well-formed version-level `maven-metadata.xml` for the
 * SNAPSHOT [coordinates], declaring [timestamp] (`yyyyMMdd.HHmmss`) and [buildNumber], with a
 * `snapshotVersion` entry for every published extension and classifier — each pointing at a file
 * that exists (checked by fetching it from the repository root).
 */
fun snapshotMetadata(coordinates: String, timestamp: String, buildNumber: Int, classifiers: List<String> = emptyList()) = BodyExpectation { response, evaluation ->
    snapshotMetadataViolations(response, evaluation, coordinates, timestamp, buildNumber, classifiers)
}

private fun snapshotMetadataViolations(
    response: Response,
    evaluation: Evaluation,
    coordinates: String,
    timestamp: String,
    buildNumber: Int,
    classifiers: List<String>,
): List<String> {
    val gav = gav(coordinates)
    val expectedValue = "${gav.version.removeSuffix("-SNAPSHOT")}-$timestamp-$buildNumber"
    val root = runCatching { parse(response.body) }.getOrElse { return listOf("not well-formed XML: ${it.message}") }
    val versioning = root.child("versioning")
    val snapshot = versioning?.child("snapshot")
    val entries = versioning?.child("snapshotVersions")?.children("snapshotVersion").orEmpty()
    return buildList {
        if (snapshot?.text("timestamp") != timestamp) add("snapshot timestamp is ${snapshot?.text("timestamp")}, expected $timestamp")
        if (snapshot?.text("buildNumber") != buildNumber.toString()) add("snapshot buildNumber is ${snapshot?.text("buildNumber")}, expected $buildNumber")
        val lastUpdated = versioning?.text("lastUpdated")
        if (lastUpdated == null || !lastUpdated.matches(TIMESTAMP_14)) add("lastUpdated is not yyyyMMddHHmmss: $lastUpdated")
        val extensions = entries.mapNotNull { it.text("extension") }.toSet()
        if (extensions != setOf("jar", "pom")) add("snapshotVersions extensions are $extensions, expected [jar, pom]")
        classifiers.forEach { classifier ->
            if (entries.none { it.text("classifier") == classifier }) add("no snapshotVersion for classifier $classifier")
        }
        entries.forEach { entry ->
            val entryValue = entry.text("value")
            val entryClassifier = entry.text("classifier")
            val entryExtension = entry.text("extension")
            if (entryExtension == null) {
                add("snapshotVersion without extension")
                return@forEach
            }
            if (entryValue != expectedValue) add("snapshotVersion value is $entryValue, expected $expectedValue")
            val updated = entry.text("updated")
            if (updated == null || !updated.matches(TIMESTAMP_14)) add("snapshotVersion updated is not yyyyMMddHHmmss: $updated")
            val name = "${gav.artifact}-${entryValue ?: expectedValue}${entryClassifier?.let { "-$it" }.orEmpty()}.$entryExtension"
            val status = Http.get("${evaluation.baseUrl}/${gav.dir}/$name").status
            if (status != 200) add("$name: GET returned $status")
        }
    }
}

/**
 * SIG-1: the body must be an ASCII-armored detached OpenPGP signature over exactly the bytes the
 * server serves for [of] (the signature is checked with the fixture suite's own key).
 */
fun pgpSignatureOver(of: FixtureRef) = BodyExpectation { response, evaluation ->
    val served = Http.get("${evaluation.baseUrl}/${of.path}")
    when {
        served.status != 200 -> listOf("cannot verify the signature: GET ${of.path} returned ${served.status}")
        !response.text.startsWith("-----BEGIN PGP SIGNATURE-----") -> listOf("not an ASCII-armored OpenPGP signature")
        !Pgp.verify(served.body, response.body) -> listOf("signature does not verify over the bytes served for ${of.path}")
        else -> emptyList()
    }
}

internal class PendingRow(
    val method: Method,
    val path: String,
    val requestHeaders: Map<String, String>,
    val requestBody: ByteArray?,
    val seed: RepoContent.() -> Unit,
) {
    val specs = mutableSetOf<String>()
    val expectedHeaders = mutableListOf<HeaderExpectation>()
    val expectedBodies = mutableListOf<BodyExpectation>()
    var expectedStatus: Int? = null

    fun build(): HttpRow {
        val status = expectedStatus ?: error("row $method $path does not declare an expected status")
        return HttpRow(method, path, specs.toSet(), seed, requestHeaders, requestBody, status, expectedHeaders.toList(), expectedBodies.toList())
    }
}

/** The expected response of a row: status, headers, body, and the spec IDs the row verifies. */
class Respond internal constructor(private val pending: PendingRow) {
    /** Cites the requirement IDs from docs/spec that this row verifies. */
    fun covers(vararg ids: String) {
        pending.specs += ids
    }

    fun status(code: Int) {
        pending.expectedStatus = code
    }

    /** The named header must carry exactly [value]. */
    fun header(name: String, value: String) {
        pending.expectedHeaders += HeaderExpectation { response, _ ->
            val actual = response.header(name)
            if (actual != null && actual.equals(value, ignoreCase = true)) emptyList() else listOf("$name: ${actual ?: "<absent>"}, expected $value")
        }
    }

    fun header(expectation: HeaderExpectation) {
        pending.expectedHeaders += expectation
    }

    /** The named header must not be present. */
    fun noHeader(name: String) {
        pending.expectedHeaders += HeaderExpectation { response, _ ->
            if (response.hasHeader(name)) listOf("$name present: ${response.header(name)}") else emptyList()
        }
    }

    /** Adds a rule the body must satisfy; a row may impose several. */
    fun body(expectation: BodyExpectation) {
        pending.expectedBodies += expectation
    }
}

/** Collects the rows of a wire-protocol table. */
class TableBuilder internal constructor() {
    private val collected = mutableListOf<HttpRow>()

    /** A `GET` row: [path] relative to the repository root, fixtures published by [seed], response expected by [respond]. */
    fun get(
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        seed: RepoContent.() -> Unit = {},
        respond: Respond.() -> Unit,
    ) = add(Method.GET, path, headers, body, seed, respond)

    /** A `HEAD` row. */
    fun head(
        path: String,
        headers: Map<String, String> = emptyMap(),
        seed: RepoContent.() -> Unit = {},
        respond: Respond.() -> Unit,
    ) = add(Method.HEAD, path, headers, null, seed, respond)

    fun build(): List<HttpRow> = collected.toList()

    private fun add(method: Method, path: String, headers: Map<String, String>, body: ByteArray?, seed: RepoContent.() -> Unit, respond: Respond.() -> Unit) {
        val pending = PendingRow(method, path, headers, body, seed)
        Respond(pending).respond()
        collected += pending.build()
    }
}

/** Builds a wire-protocol table; the raw-HTTP table itself lives in HttpConformanceTable.kt. */
fun wireTable(build: TableBuilder.() -> Unit): List<HttpRow> = TableBuilder().apply(build).build()
