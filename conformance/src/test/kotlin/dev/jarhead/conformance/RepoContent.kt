package dev.jarhead.conformance

import java.io.ByteArrayOutputStream
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

/** Where fixture files go: the in-memory fixture server, or a directory an external server serves. */
fun interface FileSink {
    fun put(path: String, bytes: ByteArray)
}

data class Gav(val group: String, val artifact: String, val version: String) {
    val dir get() = "${group.replace('.', '/')}/$artifact/$version"
    val artifactDir get() = "${group.replace('.', '/')}/$artifact"
    override fun toString() = "$group:$artifact:$version"
}

fun gav(coordinates: String): Gav = coordinates.split(':').let { Gav(it[0], it[1], it[2]) }

/**
 * Writes Maven-layout repository content (files, checksums, signatures, metadata) to a [FileSink].
 * Keeps track of what it published so `maven-metadata.xml` can be regenerated after each publish.
 */
class RepoContent(private val sink: FileSink) {
    private val versions = sortedMapOf<String, MutableSet<String>>() // "group:artifact" -> base versions

    /** Publish a release (or, with a -SNAPSHOT version, use [snapshot]) with a POM, a jar and extras. */
    fun release(
        coordinates: String,
        dependencies: List<String> = emptyList(),
        classifiers: List<String> = emptyList(),
        parent: String? = null,
        pomOnly: Boolean = false,
        signed: Boolean = false,
    ): Gav {
        val gav = gav(coordinates)
        require(!gav.version.endsWith("-SNAPSHOT"))
        file("${gav.dir}/${gav.artifact}-${gav.version}.pom", pom(gav, dependencies, parent, pomOnly), signed)
        if (!pomOnly) {
            file("${gav.dir}/${gav.artifact}-${gav.version}.jar", jar(gav, null), signed)
            classifiers.forEach {
                file("${gav.dir}/${gav.artifact}-${gav.version}-$it.jar", jar(gav, it), signed)
            }
        }
        register(gav)
        return gav
    }

    /** Publish one timestamped SNAPSHOT build. [timestamp] is `yyyyMMdd.HHmmss`. */
    fun snapshot(coordinates: String, timestamp: String, buildNumber: Int, classifiers: List<String> = emptyList()): Gav {
        val gav = gav(coordinates)
        require(gav.version.endsWith("-SNAPSHOT"))
        val base = gav.version.removeSuffix("-SNAPSHOT")
        val value = "$base-$timestamp-$buildNumber"
        val stem = "${gav.dir}/${gav.artifact}-$value"
        file("$stem.pom", pom(gav, emptyList(), null, false))
        file("$stem.jar", jar(gav, null, value))
        classifiers.forEach { file("$stem-$it.jar", jar(gav, it, value)) }
        val entries = buildList {
            add(Triple("jar", null, value)); add(Triple("pom", null, value))
            classifiers.forEach { add(Triple("jar", it, value)) }
        }
        val updated = timestamp.replace(".", "")
        val xml = xml(
            """
            <metadata modelVersion="1.1.0">
              <groupId>${gav.group}</groupId>
              <artifactId>${gav.artifact}</artifactId>
              <version>${gav.version}</version>
              <versioning>
                <snapshot><timestamp>$timestamp</timestamp><buildNumber>$buildNumber</buildNumber></snapshot>
                <lastUpdated>$updated</lastUpdated>
                <snapshotVersions>
            ${entries.joinToString("\n") { (ext, classifier, v) ->
                "      <snapshotVersion>" + (classifier?.let { "<classifier>$it</classifier>" } ?: "") +
                    "<extension>$ext</extension><value>$v</value><updated>$updated</updated></snapshotVersion>"
            }}
                </snapshotVersions>
              </versioning>
            </metadata>
            """,
        )
        file("${gav.dir}/maven-metadata.xml", xml)
        register(gav, updated)
        return gav
    }

    /** Write a file plus its checksum siblings (and `.asc` if [signed]). */
    fun file(path: String, bytes: ByteArray, signed: Boolean = false) {
        sink.put(path, bytes)
        Checksum.entries.forEach { sink.put("$path.${it.extension}", it.hex(bytes).toByteArray()) }
        if (signed) sink.put("$path.asc", Pgp.signArmored(bytes))
    }

    /** Write [bytes] with no checksums or signature, e.g. to plant a corrupt checksum over a good one. */
    fun overwrite(path: String, bytes: ByteArray) = sink.put(path, bytes)

    private fun file(path: String, text: String, signed: Boolean = false) = file(path, text.toByteArray(), signed)

    private fun register(gav: Gav, lastUpdated: String = "20260101000000") {
        val set = versions.getOrPut("${gav.group}:${gav.artifact}") { sortedSetOf(versionOrder) }
        set += gav.version
        val all = set.toList()
        val release = all.lastOrNull { !it.endsWith("-SNAPSHOT") }
        val xml = xml(
            """
            <metadata>
              <groupId>${gav.group}</groupId>
              <artifactId>${gav.artifact}</artifactId>
              <versioning>
                <latest>${all.last()}</latest>
            ${release?.let { "    <release>$it</release>" } ?: ""}
                <versions>
            ${all.joinToString("\n") { "      <version>$it</version>" }}
                </versions>
                <lastUpdated>$lastUpdated</lastUpdated>
              </versioning>
            </metadata>
            """,
        )
        file("${gav.artifactDir}/maven-metadata.xml", xml)
    }

    private fun xml(body: String) = """<?xml version="1.0" encoding="UTF-8"?>""" + "\n" +
        body.trimIndent().lines().filter { it.isNotBlank() }.joinToString("\n") + "\n"

    private fun pom(gav: Gav, deps: List<String>, parent: String?, pomOnly: Boolean): String {
        val parentXml = parent?.let { gav(it) }?.let {
            "<parent><groupId>${it.group}</groupId><artifactId>${it.artifact}</artifactId><version>${it.version}</version></parent>"
        } ?: ""
        val depXml = deps.map { gav(it) }.joinToString("") {
            "<dependency><groupId>${it.group}</groupId><artifactId>${it.artifact}</artifactId><version>${it.version}</version></dependency>"
        }
        return xml(
            """
            <project>
              <modelVersion>4.0.0</modelVersion>
              $parentXml
              <groupId>${gav.group}</groupId>
              <artifactId>${gav.artifact}</artifactId>
              <version>${gav.version}</version>
              <packaging>${if (pomOnly) "pom" else "jar"}</packaging>
              ${if (deps.isNotEmpty()) "<dependencies>$depXml</dependencies>" else ""}
            </project>
            """,
        )
    }

    private fun jar(gav: Gav, classifier: String?, resolvedVersion: String = gav.version): ByteArray {
        val out = ByteArrayOutputStream()
        JarOutputStream(out).use {
            it.putNextEntry(ZipEntry("jarhead-fixture.txt"))
            it.write("$gav ${classifier ?: ""} $resolvedVersion\n".toByteArray())
            it.closeEntry()
        }
        return out.toByteArray()
    }

    companion object {
        /** Ascending version order for the simple dotted-numeric versions the fixtures use; SNAPSHOT < release. */
        val versionOrder = Comparator<String> { a, b ->
            fun key(v: String) = v.removeSuffix("-SNAPSHOT").split('.').map { it.toIntOrNull() ?: 0 }
            val ka = key(a); val kb = key(b)
            for (i in 0 until maxOf(ka.size, kb.size)) {
                val c = (ka.getOrElse(i) { 0 }).compareTo(kb.getOrElse(i) { 0 })
                if (c != 0) return@Comparator c
            }
            a.endsWith("-SNAPSHOT").compareTo(b.endsWith("-SNAPSHOT")).let { -it }
        }
    }
}
