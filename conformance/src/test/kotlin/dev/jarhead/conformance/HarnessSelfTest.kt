package dev.jarhead.conformance

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Proves the checks can fail: each deliberately broken fixture must produce violations, so the
 * suite cannot pass vacuously. Always runs against the built-in fixture server.
 */
class HarnessSelfTest {
    private fun withServer(block: (FixtureServer, RepoContent) -> Unit) =
        FixtureServer().use { server -> block(server, RepoContent { path, bytes -> server.put(path, bytes) }) }

    @Test
    fun aCorrectRepoHasNoViolations() = withServer { server, content ->
        content.release("g:a:1.0")
        assertEquals(emptyList(), Checks.checksumViolations(server.url, "g/a/1.0/a-1.0.jar"))
        assertEquals(emptyList(), Checks.artifactMetadataViolations(server.url, Gav("g", "a", "")))
    }

    @Test
    fun aWrongChecksumIsCaught() = withServer { server, content ->
        content.release("g:a:1.0")
        content.overwrite("g/a/1.0/a-1.0.jar.sha1", "0".repeat(40).toByteArray())
        assertContains(Checks.checksumViolations(server.url, "g/a/1.0/a-1.0.jar").single(), "does not match")
    }

    @Test
    fun aMissingChecksumIsCaught() = withServer { server, _ ->
        server.put("g/a/1.0/a-1.0.jar", byteArrayOf(1))
        assertTrue(Checks.checksumViolations(server.url, "g/a/1.0/a-1.0.jar").isNotEmpty())
    }

    @Test
    fun malformedMetadataIsCaught() = withServer { server, _ ->
        server.put("g/a/maven-metadata.xml", "<metadata><oops>".toByteArray())
        assertContains(Checks.artifactMetadataViolations(server.url, Gav("g", "a", "")).single(), "not well-formed")
    }

    @Test
    fun wrongVersionOrderAndReleaseAreCaught() = withServer { server, _ ->
        val xml = """<metadata><groupId>g</groupId><artifactId>a</artifactId><versioning>
            <latest>1.9</latest><release>1.9</release>
            <versions><version>1.10</version><version>1.9</version></versions>
            <lastUpdated>2026</lastUpdated></versioning></metadata>"""
        server.put("g/a/maven-metadata.xml", xml.toByteArray())
        val violations = Checks.artifactMetadataViolations(server.url, Gav("g", "a", ""))
        assertTrue(violations.any { "ascending" in it }, "$violations")
        assertTrue(violations.any { "lastUpdated" in it }, "$violations")
    }

    @Test
    fun aWrongReleaseIsCaught() = withServer { server, _ ->
        val xml = """<metadata><groupId>g</groupId><artifactId>a</artifactId><versioning>
            <latest>1.10</latest><release>1.9</release>
            <versions><version>1.9</version><version>1.10</version></versions>
            <lastUpdated>20260101000000</lastUpdated></versioning></metadata>"""
        server.put("g/a/maven-metadata.xml", xml.toByteArray())
        assertContains(Checks.artifactMetadataViolations(server.url, Gav("g", "a", "")).single(), "release is 1.9, expected 1.10")
    }

    @Test
    fun aBadSignatureIsCaught() {
        val data = "hello".toByteArray()
        val signature = Pgp.signArmored(data)
        assertTrue(Pgp.verify(data, signature))
        assertTrue(!Pgp.verify("other".toByteArray(), signature))
    }

    // The wire table's own rules, against deliberately broken fixtures.

    @Test
    fun theTableChecksumRuleCatchesAWrongDigest() = withServer { server, content ->
        content.release("g:a:1.0")
        content.overwrite("g/a/1.0/a-1.0.jar.sha1", "0".repeat(40).toByteArray())
        val response = Http.get("${server.url}/g/a/1.0/a-1.0.jar.sha1")
        val violations = checksumOf(fixture("g:a:1.0").jar, Checksum.SHA1).violations(response, Evaluation(server.url, content))
        assertContains(violations.single(), "does not match")
    }

    @Test
    fun theTableChecksumRuleCatchesAMissingSibling() {
        FixtureServer().use { server ->
            // Publish as usual, but drop the .sha1 sibling on the way into the server.
            val publisher = RepoContent { path, bytes -> if (!path.endsWith(".sha1")) server.put(path, bytes) }
            publisher.release("g:a:1.0")
            val response = Http.get("${server.url}/g/a/1.0/a-1.0.jar.sha1")
            val violations = checksumOf(fixture("g:a:1.0").jar, Checksum.SHA1).violations(response, Evaluation(server.url, publisher))
            assertTrue(violations.isNotEmpty(), "a missing checksum sibling must be caught")
        }
    }

    @Test
    fun theTableMetadataRuleCatchesABadVersionList() = withServer { server, content ->
        content.release("g:a:1.0")
        server.put(
            "g/a/maven-metadata.xml",
            """<metadata><groupId>g</groupId><artifactId>a</artifactId><versioning>
               <latest>1.1</latest><release>1.1</release>
               <versions><version>1.1</version></versions>
               <lastUpdated>20260101000000</lastUpdated></versioning></metadata>""".toByteArray(),
        )
        val response = Http.get("${server.url}/g/a/maven-metadata.xml")
        val violations = artifactMetadata("g:a", versions = listOf("1.0", "1.1")).violations(response, Evaluation(server.url, content))
        assertTrue(violations.isNotEmpty(), "a metadata file missing a published version must be caught")
    }

    @Test
    fun theTableSignatureRuleCatchesATamperedFile() = withServer { server, content ->
        content.release("g:signed:1.0", signed = true)
        content.overwrite("g/signed/1.0/signed-1.0.jar", "tampered".toByteArray())
        val response = Http.get("${server.url}/g/signed/1.0/signed-1.0.jar.asc")
        val violations = pgpSignatureOver(fixture("g:signed:1.0").jar).violations(response, Evaluation(server.url, content))
        assertContains(violations.single(), "does not verify")
    }
}
