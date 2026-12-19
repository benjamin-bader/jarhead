package dev.jarhead.conformance

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fall-through to an upstream repository. The upstream is a fixture server the harness controls;
 * an external server must be configured to use it (jarhead.upstream.port). Stays as code: these
 * cases need a second repository and request-log assertions, not single requests.
 */
class ProxyConformanceTest {
    private lateinit var upstream: RepoUnderTest
    private lateinit var repo: RepoUnderTest

    @BeforeTest
    fun start() {
        assumeTrue(
            RepoUnderTest.isFixture || RepoUnderTest.upstreamPort != null,
            "an external server needs -Pjarhead.upstream.port to point at the harness's upstream",
        )
        upstream = RepoUnderTest.createUpstream()
        repo = RepoUnderTest.create(upstream = upstream)
    }

    @AfterTest
    fun stop() {
        if (::repo.isInitialized) repo.close()
        if (::upstream.isInitialized) upstream.close()
    }

    @Test
    @Spec("PRX-1")
    fun servesUpstreamFilesWithTheirChecksums() {
        upstream.content.release("up:lib:1.0", signed = true)
        listOf("up/lib/1.0/lib-1.0.jar", "up/lib/1.0/lib-1.0.pom", "up/lib/maven-metadata.xml").forEach { path ->
            val viaProxy = Http.get("${repo.url}/$path")
            assertEquals(200, viaProxy.status, path)
            assertContentEquals(Http.get("${upstream.url}/$path").body, viaProxy.body, path)
            assertEquals(emptyList(), Checks.checksumViolations(repo.url, path), path)
        }
    }

    @Test
    @Spec("PRX-2")
    fun localFilesWinOverUpstream() {
        repo.content.release("g:a:1.0")
        upstream.content.release("g:a:1.0", dependencies = listOf("x:y:1"))
        upstream.clearRequests()
        val local = Http.get("${repo.url}/g/a/1.0/a-1.0.pom")
        assertEquals(200, local.status)
        assertTrue("<dependencies>" !in local.text, "served the upstream copy: ${local.text}")
        assertTrue(checkNotNull(upstream.requests).none { it.path == "g/a/1.0/a-1.0.pom" }, "upstream was consulted")
    }

    @Test
    @Spec("PRX-3")
    fun absentEverywhereIs404() {
        assertEquals(404, Http.get("${repo.url}/no/such/1.0/such-1.0.jar").status)
        assertEquals(404, Http.head("${repo.url}/no/such/1.0/such-1.0.jar").status)
    }

    @Test
    @Spec("PRX-4")
    fun upstreamFailureIsNotReportedAsMissing() {
        upstream.close()
        val status = Http.get("${repo.url}/up/lib/1.0/lib-1.0.jar").status
        assertTrue(status in setOf(502, 503, 504), "status $status")
    }

    @Test
    @Spec("PRX-5")
    fun immutableUpstreamFilesAreCached() {
        upstream.content.release("up:lib:1.0")
        upstream.clearRequests()
        repeat(3) { assertEquals(200, Http.get("${repo.url}/up/lib/1.0/lib-1.0.jar").status) }
        assertEquals(1, checkNotNull(upstream.requests).count { it.path == "up/lib/1.0/lib-1.0.jar" })
    }

    @Test
    @Spec("PRX-6")
    fun clientsResolveThroughTheProxy() = clients.forEach { client ->
        upstream.content.release("up:leaf:1.0")
        upstream.content.release("up:app:1.0", dependencies = listOf("up:leaf:1.0"))
        val result = client.resolve(repo.url, listOf("up:app:1.0"), asMirror = true)
        assertTrue(result.success, "[${client.name}] ${result.output}")
        assertEquals(setOf("app-1.0.jar", "leaf-1.0.jar"), result.files.map { it.name }.toSet(), client.name)
    }
}
