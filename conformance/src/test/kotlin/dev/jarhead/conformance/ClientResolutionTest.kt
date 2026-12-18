package dev.jarhead.conformance

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.jar.JarFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A real build tool resolving from the repository under test. */
interface Client {
    val name: String
    /** The "newest release" version selector in this client's notation. */
    val latestRelease: String
    /** Whether the client rejects a file whose served checksum is wrong (Gradle only checks that with dependency verification). */
    val verifiesServerChecksums: Boolean
    fun resolve(repoUrl: String, dependencies: List<String>, strictChecksums: Boolean = false, asMirror: Boolean = false): Resolved
}

object Maven : Client {
    override val name = "maven"
    override val latestRelease = "RELEASE"
    override val verifiesServerChecksums = true
    override fun resolve(repoUrl: String, dependencies: List<String>, strictChecksums: Boolean, asMirror: Boolean) =
        MavenClient.resolve(repoUrl, dependencies, strictChecksums, asMirror)
}

object Gradle : Client {
    override val name = "gradle"
    override val latestRelease = "latest.release"
    override val verifiesServerChecksums = false
    override fun resolve(repoUrl: String, dependencies: List<String>, strictChecksums: Boolean, asMirror: Boolean) =
        GradleClient.resolve(repoUrl, dependencies)
}

val clients = listOf(Maven, Gradle)

/** The text a fixture jar carries: what it was published as, and which build was served. */
fun fixtureText(jar: File): String = JarFile(jar).use { it.getInputStream(it.getEntry("jarhead-fixture.txt")).readBytes().toString(Charsets.UTF_8).trim() }

class ClientResolutionTest {
    private lateinit var repo: RepoUnderTest

    @BeforeTest
    fun start() {
        repo = RepoUnderTest.create()
    }

    @AfterTest
    fun stop() = repo.close()

    private fun eachClient(block: (Client) -> Unit) = clients.forEach { client ->
        try {
            block(client)
        } catch (e: Throwable) {
            throw AssertionError("[${client.name}] ${e.message}", e)
        }
    }

    @Test
    @Spec("RES-1")
    fun resolvesAReleaseWithoutStrayRequests() = eachClient { client ->
        repo.clearRequests()
        repo.content.release("com.example:widget:1.2.3")
        val result = client.resolve(repo.url, listOf("com.example:widget:1.2.3"))
        assertTrue(result.success, result.output)
        assertEquals("com.example:widget:1.2.3  1.2.3", fixtureText(result.fileNamed("widget-1.2.3.jar")))
        repo.requests?.let { requests ->
            val found = requests.filter { it.status == 200 }.map { it.path }
            assertTrue(found.any { it.endsWith("widget-1.2.3.pom") } && found.any { it.endsWith("widget-1.2.3.jar") }, "$found")
            assertTrue(requests.none { it.status >= 500 }, "$requests")
            assertTrue(found.all { it.startsWith("com/example/widget/1.2.3/") }, "client asked for unrelated files: $found")
        }
    }

    @Test
    @Spec("RES-2")
    fun resolvesTransitiveDependenciesAndParentPoms() = eachClient { client ->
        repo.content.release("base:parent:1", pomOnly = true)
        repo.content.release("g:leaf:1.0")
        repo.content.release("g:lib:1.0", dependencies = listOf("g:leaf:1.0"), parent = "base:parent:1")
        repo.content.release("g:app:1.0", dependencies = listOf("g:lib:1.0"))
        val result = client.resolve(repo.url, listOf("g:app:1.0"))
        assertTrue(result.success, result.output)
        assertEquals(setOf("app-1.0.jar", "lib-1.0.jar", "leaf-1.0.jar"), result.files.map { it.name }.toSet())
        assertTrue(repo.requests?.any { it.path == "base/parent/1/parent-1.pom" && it.status == 200 } ?: true)
    }

    @Test
    @Spec("RES-3")
    fun resolvesVersionRangesViaMetadata() = eachClient { client ->
        listOf("1.0", "1.5", "2.0").forEach { repo.content.release("g:a:$it") }
        val result = client.resolve(repo.url, listOf("g:a:[1.0,2.0)"))
        assertTrue(result.success, result.output)
        assertEquals("g:a:1.5  1.5", fixtureText(result.fileNamed("a-1.5.jar")))
        assertTrue(repo.requests?.any { it.path == "g/a/maven-metadata.xml" && it.status == 200 } ?: true)
    }

    @Test
    @Spec("RES-4")
    fun resolvesNewestRelease() = eachClient { client ->
        listOf("1.0", "1.9", "1.10").forEach { repo.content.release("g:a:$it") }
        val result = client.resolve(repo.url, listOf("g:a:${client.latestRelease}"))
        assertTrue(result.success, result.output)
        assertEquals("g:a:1.10  1.10", fixtureText(result.fileNamed("a-1.10.jar")))
    }

    @Test
    @Spec("RES-5")
    fun resolvesSnapshotsToTheNewestBuild() = eachClient { client ->
        repo.content.snapshot("g:a:1.0-SNAPSHOT", "20260102.030405", 1)
        val first = client.resolve(repo.url, listOf("g:a:1.0-SNAPSHOT"))
        assertTrue(first.success, first.output)
        assertEquals("g:a:1.0-SNAPSHOT  1.0-20260102.030405-1", fixtureText(first.files.single()))
        repo.content.snapshot("g:a:1.0-SNAPSHOT", "20260103.040506", 2)
        val second = client.resolve(repo.url, listOf("g:a:1.0-SNAPSHOT"))
        assertEquals("g:a:1.0-SNAPSHOT  1.0-20260103.040506-2", fixtureText(second.files.single()), second.output)
    }

    @Test
    @Spec("RES-6")
    fun resolvesClassifiers() = eachClient { client ->
        repo.content.release("g:a:1.0", classifiers = listOf("sources", "javadoc", "tests"))
        val result = client.resolve(repo.url, listOf("g:a:1.0", "g:a:1.0:sources", "g:a:1.0:javadoc"))
        assertTrue(result.success, result.output)
        assertEquals("g:a:1.0 sources 1.0", fixtureText(result.fileNamed("a-1.0-sources.jar")))
        assertEquals("g:a:1.0 javadoc 1.0", fixtureText(result.fileNamed("a-1.0-javadoc.jar")))
        assertFalse(result.files.any { it.name.endsWith("tests.jar") })
    }

    @Test
    @Spec("RES-7")
    fun aMissingArtifactFailsTheBuild() = eachClient { client ->
        repo.clearRequests()
        repo.content.release("g:other:1.0")
        val result = client.resolve(repo.url, listOf("g:missing:1.0"))
        assertFalse(result.success, result.output)
        repo.requests?.let { requests ->
            val forMissing = requests.filter { "g/missing/" in it.path }
            assertTrue(forMissing.isNotEmpty() && forMissing.all { it.status == 404 }, "$forMissing")
        }
    }

    @Test
    @Spec("RES-8")
    fun resolvesBehindARedirectingFrontEnd() {
        assumeTrue(RepoUnderTest.isFixture, "needs a server that redirects")
        repo.close()
        repo = RepoUnderTest.create(redirect = true)
        eachClient { client ->
            repo.content.release("g:a:1.0")
            val result = client.resolve(repo.url, listOf("g:a:1.0"))
            assertTrue(result.success, result.output)
            assertEquals("g:a:1.0  1.0", fixtureText(result.fileNamed("a-1.0.jar")))
            assertTrue(repo.requests!!.any { it.status in 301..308 })
        }
    }

    @Test
    @Spec("CHK-5", "RES-9")
    fun aCorruptChecksumFailsStrictClientsAndIsNotCached() = eachClient { client ->
        if (!client.verifiesServerChecksums) return@eachClient
        repo.content.release("g:a:1.0")
        repo.content.overwrite("g/a/1.0/a-1.0.jar.sha1", "0".repeat(40).toByteArray())
        val bad = client.resolve(repo.url, listOf("g:a:1.0"), strictChecksums = true)
        assertFalse(bad.success, "a wrong checksum must fail resolution\n${bad.output}")
        // Repair the checksum: the same client must now succeed, so the bad file was not cached as valid.
        val jar = Http.get("${repo.url}/g/a/1.0/a-1.0.jar").body
        repo.content.overwrite("g/a/1.0/a-1.0.jar.sha1", Checksum.SHA1.hex(jar).toByteArray())
        val repaired = client.resolve(repo.url, listOf("g:a:1.0"), strictChecksums = true)
        assertTrue(repaired.success, repaired.output)
    }
}
