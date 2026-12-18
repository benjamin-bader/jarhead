package dev.jarhead.conformance

import dev.jarhead.conformance.Checks.child
import dev.jarhead.conformance.Checks.children
import dev.jarhead.conformance.Checks.text
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Protocol-level checks: layout, checksums, signatures, metadata and caching, asserted on raw HTTP. */
class HttpConformanceTest {
    private lateinit var repo: RepoUnderTest
    private val base get() = repo.url

    @BeforeTest
    fun start() {
        repo = RepoUnderTest.create()
    }

    @AfterTest
    fun stop() = repo.close()

    @Test
    @Spec("LAY-1")
    fun pathIsAFunctionOfTheCoordinates() {
        val gav = repo.content.release("com.example.deep:widget:1.2.3", classifiers = listOf("sources"))
        listOf("widget-1.2.3.pom", "widget-1.2.3.jar", "widget-1.2.3-sources.jar").forEach {
            assertEquals(200, Http.get("$base/com/example/deep/widget/1.2.3/$it").status, it)
        }
        assertEquals("com/example/deep/widget/1.2.3", gav.dir)
    }

    @Test
    @Spec("LAY-2")
    fun getReturnsExactBytesAndHeadMatches() {
        repo.content.release("g:a:1.0")
        val get = Http.get("$base/g/a/1.0/a-1.0.jar")
        assertEquals(200, get.status)
        assertTrue(get.body.isNotEmpty())
        val head = Http.head("$base/g/a/1.0/a-1.0.jar")
        assertEquals(200, head.status)
        assertEquals(get.body.size.toString(), head.header("content-length"))
        assertEquals(0, head.body.size)
    }

    @Test
    @Spec("LAY-3")
    fun missingFilesAre404() {
        repo.content.release("g:a:1.0")
        assertEquals(404, Http.get("$base/g/a/1.0/a-1.0-nope.jar").status)
        assertEquals(404, Http.head("$base/g/a/1.0/a-1.0-nope.jar").status)
        assertEquals(404, Http.get("$base/g/unknown/1.0/unknown-1.0.pom").status)
    }

    @Test
    @Spec("LAY-4")
    fun redirectsToStorageAreFollowed() {
        assumeTrue(RepoUnderTest.isFixture, "needs a server that redirects")
        repo.close()
        repo = RepoUnderTest.create(redirect = true)
        repo.content.release("g:a:1.0")
        val raw = Http.get("$base/g/a/1.0/a-1.0.jar", followRedirects = false)
        assertTrue(raw.status in setOf(301, 302, 307, 308), "status ${raw.status}")
        assertNotNull(raw.header("location"))
        val followed = Http.get("$base/g/a/1.0/a-1.0.jar")
        assertEquals(200, followed.status)
        assertTrue(followed.body.isNotEmpty())
    }

    @Test
    @Spec("LAY-5")
    fun readsNeedNoAuthentication() {
        repo.content.release("g:a:1.0")
        val response = Http.get("$base/g/a/1.0/a-1.0.pom")
        assertEquals(200, response.status)
        assertFalse(response.hasHeader("www-authenticate"))
    }

    @Test
    @Spec("CHK-1", "CHK-2", "CHK-3")
    fun checksumsAreServedAndCorrect() {
        repo.content.release("g:a:1.0")
        val paths = listOf("g/a/1.0/a-1.0.jar", "g/a/1.0/a-1.0.pom", "g/a/maven-metadata.xml")
        paths.forEach { assertEquals(emptyList(), Checks.checksumViolations(base, it), it) }
        // CHK-1 requires sha1 and md5 specifically.
        paths.forEach { path -> listOf("sha1", "md5", "sha256", "sha512").forEach { assertEquals(200, Http.get("$base/$path.$it").status, "$path.$it") } }
    }

    @Test
    @Spec("CHK-4")
    fun metadataChecksumTracksTheCurrentMetadata() {
        repo.content.release("g:a:1.0")
        val before = Http.get("$base/g/a/maven-metadata.xml").text
        repo.content.release("g:a:1.1")
        val after = Http.get("$base/g/a/maven-metadata.xml").text
        assertTrue(before != after)
        assertEquals(emptyList(), Checks.checksumViolations(base, "g/a/maven-metadata.xml"))
        assertEquals(Checksum.SHA1.hex(after.toByteArray()), Http.get("$base/g/a/maven-metadata.xml.sha1").text.trim().split(" ")[0])
    }

    @Test
    @Spec("CHK-6")
    fun checksumFilesHaveNoChecksums() {
        repo.content.release("g:a:1.0")
        assertEquals(404, Http.get("$base/g/a/1.0/a-1.0.jar.sha1.sha1").status)
    }

    @Test
    @Spec("SIG-1", "SIG-2")
    fun signaturesVerifyAndUnsignedFilesHaveNone() {
        repo.content.release("g:signed:1.0", signed = true)
        repo.content.release("g:plain:1.0")
        val data = Http.get("$base/g/signed/1.0/signed-1.0.jar").body
        val signature = Http.get("$base/g/signed/1.0/signed-1.0.jar.asc")
        assertEquals(200, signature.status)
        assertTrue(signature.text.startsWith("-----BEGIN PGP SIGNATURE-----"))
        assertTrue(Pgp.verify(data, signature.body), "signature must verify over the served jar")
        assertFalse(Pgp.verify(data + 1, signature.body), "signature must not verify over other bytes")
        assertEquals(404, Http.get("$base/g/plain/1.0/plain-1.0.jar.asc").status)
    }

    @Test
    @Spec("MET-1", "MET-2", "MET-3", "MET-6")
    fun artifactMetadataListsVersionsInMavenOrder() {
        listOf("1.10", "1.9", "1.0").forEach { repo.content.release("g:a:$it") }
        assertEquals(emptyList(), Checks.artifactMetadataViolations(base, Gav("g", "a", "")))
        repo.content.snapshot("g:a:2.0-SNAPSHOT", "20260102.030405", 1)
        assertEquals(emptyList(), Checks.artifactMetadataViolations(base, Gav("g", "a", "")))
        val root = Checks.parse(Http.get("$base/g/a/maven-metadata.xml").body)
        val versioning = assertNotNull(root.child("versioning"))
        assertEquals(listOf("1.0", "1.9", "1.10", "2.0-SNAPSHOT"), versioning.child("versions")!!.children("version").map { it.textContent })
        assertEquals("1.10", versioning.text("release"))
        assertEquals("2.0-SNAPSHOT", versioning.text("latest"))
    }

    @Test
    @Spec("MET-4", "MET-5")
    fun snapshotMetadataPointsAtTimestampedFiles() {
        repo.content.snapshot("g:a:1.0-SNAPSHOT", "20260102.030405", 7, classifiers = listOf("sources"))
        val response = Http.get("$base/g/a/1.0-SNAPSHOT/maven-metadata.xml")
        assertEquals(200, response.status)
        val versioning = assertNotNull(Checks.parse(response.body).child("versioning"))
        val snapshot = assertNotNull(versioning.child("snapshot"))
        assertEquals("20260102.030405", snapshot.text("timestamp"))
        assertEquals("7", snapshot.text("buildNumber"))
        assertTrue(versioning.text("lastUpdated")!!.matches(Regex("\\d{14}")))
        val entries = versioning.child("snapshotVersions")!!.children("snapshotVersion")
        assertEquals(setOf("jar", "pom"), entries.map { it.text("extension") }.toSet())
        assertTrue(entries.any { it.text("classifier") == "sources" })
        entries.forEach {
            val classifier = it.text("classifier")?.let { c -> "-$c" } ?: ""
            val name = "a-${it.text("value")}$classifier.${it.text("extension")}"
            assertEquals("1.0-20260102.030405-7", it.text("value"))
            assertEquals(200, Http.get("$base/g/a/1.0-SNAPSHOT/$name").status, name)
            assertTrue(it.text("updated")!!.matches(Regex("\\d{14}")))
        }
    }

    @Test
    @Spec("CCH-1")
    fun releaseFilesAreCacheable() {
        repo.content.release("g:a:1.0")
        listOf("a-1.0.jar", "a-1.0.pom", "a-1.0.jar.sha1").forEach {
            val control = Http.get("$base/g/a/1.0/$it").header("cache-control").orEmpty()
            assertFalse("no-store" in control || "no-cache" in control, "$it: $control")
            val maxAge = Regex("max-age=(\\d+)").find(control)?.groupValues?.get(1)?.toLong()
            assertTrue("immutable" in control || (maxAge ?: 0) >= 86_400, "$it should allow long caching: $control")
        }
    }

    @Test
    @Spec("CCH-2")
    fun mutableFilesAreNotCachedLong() {
        repo.content.release("g:a:1.0")
        repo.content.snapshot("g:a:2.0-SNAPSHOT", "20260102.030405", 1)
        listOf("g/a/maven-metadata.xml", "g/a/2.0-SNAPSHOT/maven-metadata.xml", "g/a/2.0-SNAPSHOT/a-2.0-20260102.030405-1.jar").forEach {
            val control = Http.get("$base/$it").header("cache-control").orEmpty()
            assertFalse("immutable" in control, "$it: $control")
            val maxAge = Regex("max-age=(\\d+)").find(control)?.groupValues?.get(1)?.toLong()
            assertTrue("no-cache" in control || (maxAge != null && maxAge <= 300), "$it: $control")
        }
    }

    @Test
    @Spec("CCH-3")
    fun noCookies() {
        repo.content.release("g:a:1.0")
        listOf("g/a/1.0/a-1.0.jar", "g/a/maven-metadata.xml", "g/a/1.0/missing.jar").forEach {
            assertFalse(Http.get("$base/$it").hasHeader("set-cookie"), it)
        }
    }
}
