package dev.jarhead.conformance

import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.parsers.DocumentBuilderFactory

private val HEX_TOKEN = Regex("[0-9a-f]+")
private val WHITESPACE = Regex("\\s+")
private val TIMESTAMP_14 = Regex("""\d{14}""")

/**
 * Spec checks that return violations instead of asserting, so the harness can be run against
 * deliberately broken servers to prove it fails when it should (see HarnessSelfTest).
 */
object Checks {
    /** CHK-1..CHK-4: every checksum sibling of [path] that is served is well-formed and correct. */
    fun checksumViolations(base: String, path: String): List<String> {
        val body = Http.get("$base/$path")
        if (body.status != 200) return listOf("$path: GET returned ${body.status}")
        return Checksum.entries.flatMap { algorithm -> siblingViolations(base, path, body.body, algorithm) }
    }

    private fun siblingViolations(base: String, path: String, bytes: ByteArray, algorithm: Checksum): List<String> {
        val response = Http.get("$base/$path.${algorithm.extension}")
        val required = algorithm == Checksum.SHA1 || algorithm == Checksum.MD5
        if (response.status == 404 && !required) return emptyList()
        if (response.status != 200) return listOf("$path.${algorithm.extension}: GET returned ${response.status}")
        val token = response.text.trim().split(WHITESPACE, limit = 2).first()
        return when {
            !token.matches(HEX_TOKEN) -> listOf("$path.${algorithm.extension}: not lowercase hex: ${response.text}")
            token != algorithm.hex(bytes) -> listOf("$path.${algorithm.extension}: digest does not match the file")
            else -> emptyList()
        }
    }

    /** MET-1..MET-3, MET-6 for an artifact-level maven-metadata.xml, fetched from [base]. */
    fun artifactMetadataViolations(base: String, gav: Gav): List<String> =
        artifactMetadataViolations(Http.get("$base/${gav.artifactDir}/maven-metadata.xml"), gav)

    /** MET-1..MET-3, MET-6 for an already-fetched artifact-level maven-metadata.xml. */
    fun artifactMetadataViolations(response: Response, gav: Gav): List<String> {
        val path = "${gav.artifactDir}/maven-metadata.xml"
        if (response.status != 200) return listOf("$path: GET returned ${response.status}")
        val root = try {
            parse(response.body)
        } catch (e: Exception) {
            return listOf("$path: not well-formed XML (${e.message})")
        }
        val versioning = root.child("versioning")
        val versions = versioning?.child("versions")?.children("version")?.map { it.textContent.trim() }.orEmpty()
        val release = versioning?.text("release")
        val latest = versioning?.text("latest")
        val updated = versioning?.text("lastUpdated")
        val expectedRelease = versions.lastOrNull { !it.endsWith("-SNAPSHOT") }
        return buildList {
            if (root.text("groupId") != gav.group) add("groupId is ${root.text("groupId")}")
            if (root.text("artifactId") != gav.artifact) add("artifactId is ${root.text("artifactId")}")
            if (versions.isEmpty()) add("no versions listed")
            if (versions != versions.sortedWith(RepoContent.versionOrder)) add("versions not in ascending order: $versions")
            if (release != expectedRelease) add("release is $release, expected $expectedRelease")
            if (latest != versions.lastOrNull()) add("latest is $latest, expected ${versions.lastOrNull()}")
            if (updated == null || !updated.matches(TIMESTAMP_14)) add("lastUpdated is not yyyyMMddHHmmss: $updated")
        }
    }

    fun parse(bytes: ByteArray): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(bytes.inputStream()).documentElement

    fun Element.children(name: String): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }
            .filter { it.nodeType == Node.ELEMENT_NODE && it.nodeName == name }.map { it as Element }

    fun Element.child(name: String): Element? = children(name).firstOrNull()

    fun Element.text(name: String): String? = child(name)?.textContent?.trim()
}
