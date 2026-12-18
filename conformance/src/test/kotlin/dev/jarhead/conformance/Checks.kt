package dev.jarhead.conformance

import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Spec checks that return violations instead of asserting, so the harness can be run against
 * deliberately broken servers to prove it fails when it should (see HarnessSelfTest).
 */
object Checks {
    /** CHK-1..CHK-4: every checksum sibling of [path] that is served is well-formed and correct. */
    fun checksumViolations(base: String, path: String): List<String> {
        val body = Http.get("$base/$path")
        if (body.status != 200) return listOf("$path: GET returned ${body.status}")
        return buildList {
            Checksum.entries.forEach { algorithm ->
                val response = Http.get("$base/$path.${algorithm.extension}")
                val required = algorithm == Checksum.SHA1 || algorithm == Checksum.MD5
                if (response.status == 404 && !required) return@forEach
                if (response.status != 200) {
                    add("$path.${algorithm.extension}: GET returned ${response.status}")
                    return@forEach
                }
                val token = response.text.trim().split(Regex("\\s+"), limit = 2)[0]
                if (!token.matches(Regex("[0-9a-f]+"))) add("$path.${algorithm.extension}: not lowercase hex: ${response.text}")
                else if (token != algorithm.hex(body.body)) add("$path.${algorithm.extension}: digest does not match the file")
            }
        }
    }

    /** MET-1..MET-3, MET-6 for an artifact-level maven-metadata.xml. */
    fun artifactMetadataViolations(base: String, gav: Gav): List<String> {
        val path = "${gav.artifactDir}/maven-metadata.xml"
        val response = Http.get("$base/$path")
        if (response.status != 200) return listOf("$path: GET returned ${response.status}")
        val root = try {
            parse(response.body)
        } catch (e: Exception) {
            return listOf("$path: not well-formed XML (${e.message})")
        }
        return buildList {
            if (root.text("groupId") != gav.group) add("groupId is ${root.text("groupId")}")
            if (root.text("artifactId") != gav.artifact) add("artifactId is ${root.text("artifactId")}")
            val versions = root.child("versioning")?.child("versions")?.children("version")?.map { it.textContent.trim() }.orEmpty()
            if (versions.isEmpty()) add("no versions listed")
            if (versions != versions.sortedWith(RepoContent.versionOrder)) add("versions not in ascending order: $versions")
            val versioning = root.child("versioning")
            val release = versioning?.text("release")
            val latest = versioning?.text("latest")
            val expectedRelease = versions.lastOrNull { !it.endsWith("-SNAPSHOT") }
            if (release != expectedRelease) add("release is $release, expected $expectedRelease")
            if (latest != versions.lastOrNull()) add("latest is $latest, expected ${versions.lastOrNull()}")
            val updated = versioning?.text("lastUpdated")
            if (updated == null || !updated.matches(Regex("\\d{14}"))) add("lastUpdated is not yyyyMMddHHmmss: $updated")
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
