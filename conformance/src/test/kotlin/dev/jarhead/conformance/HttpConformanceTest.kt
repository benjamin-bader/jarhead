package dev.jarhead.conformance

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The raw-HTTP conformance suite: the wire-protocol table in HttpConformanceTable, plus the
 * LAY-4 redirect check, which needs a server reconfigured mid-test and stays as code.
 */
class HttpConformanceTest {
    /** One dynamic test per table row, so a failure names the URL and the spec IDs it verifies. */
    @TestFactory
    fun wireProtocolTable(): List<DynamicTest> = httpConformanceRows.map { row ->
        dynamicTest(row.label) {
            RepoUnderTest.create().use { repo ->
                row.seed.invoke(repo.content)
                val problems = row.violations(repo)
                assertEquals(emptyList(), problems, "${row.label}: ${problems.joinToString("; ")}")
            }
        }
    }

    // LAY-4 stays as code: the check needs the server reconfigured to redirect before the request,
    // then two GETs — one that must see the redirect itself, one that must end up with the bytes.
    @Test
    @Spec("LAY-4")
    fun redirectsToStorageAreFollowed() {
        assumeTrue(RepoUnderTest.isFixture, "needs a server that redirects")
        RepoUnderTest.create(redirect = true).use { repo ->
            repo.content.release("g:a:1.0")
            val raw = Http.get("${repo.url}/g/a/1.0/a-1.0.jar", followRedirects = false)
            assertTrue(raw.status in setOf(301, 302, 307, 308), "status ${raw.status}")
            assertNotNull(raw.header("location"), "the redirect names a storage location")
            val followed = Http.get("${repo.url}/g/a/1.0/a-1.0.jar")
            assertEquals(200, followed.status)
            assertTrue(followed.body.isNotEmpty(), "the client ends up with the stored bytes")
        }
    }
}
