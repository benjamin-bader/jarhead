package dev.jarhead.conformance

import java.nio.file.Files
import java.nio.file.Path

/**
 * The server a test runs against, plus a way to put files on it.
 *
 * By default that is a built-in [FixtureServer]. To test another server, run Gradle with
 * `-Pjarhead.repo.url=<base url> -Pjarhead.repo.seedDir=<dir the server serves>`; the harness
 * writes fixtures into that directory. Request-log assertions need the fixture server and are
 * skipped otherwise.
 */
interface RepoUnderTest : AutoCloseable {
    val url: String
    val content: RepoContent

    /** Requests the server saw, or null if this server doesn't record them. */
    val requests: List<RecordedRequest>?

    fun clearRequests() {}

    companion object {
        val externalUrl: String? get() = System.getProperty("jarhead.repo.url")

        val isFixture: Boolean get() = externalUrl == null

        /** The port an external server's upstream is configured to use, if any. */
        val upstreamPort: Int? get() = System.getProperty("jarhead.upstream.port")?.toInt()

        /** The upstream repository for fall-through tests: always a fixture server the harness controls. */
        fun createUpstream(): RepoUnderTest = FixtureRepo(FixtureServer(port = upstreamPort ?: 0))

        fun create(redirect: Boolean = false, upstream: RepoUnderTest? = null): RepoUnderTest {
            val external = externalUrl ?: return FixtureRepo(FixtureServer(redirectToStorage = redirect, upstream = upstream?.url))
            val seedDir = Path.of(requireNotNull(System.getProperty("jarhead.repo.seedDir")) {
                "jarhead.repo.url needs jarhead.repo.seedDir"
            })
            return ExternalRepo(external.trimEnd('/'), seedDir)
        }
    }
}

class FixtureRepo(val server: FixtureServer) : RepoUnderTest {
    override val url: String get() = server.url
    override val content = RepoContent(server::put)
    override val requests: List<RecordedRequest> get() = server.requests
    override fun clearRequests() = server.clearRequests()
    override fun close() = server.close()
}

private class ExternalRepo(override val url: String, private val seedDir: Path) : RepoUnderTest {
    override val content = RepoContent { path, bytes ->
        val target = seedDir.resolve(path)
        target.parent?.let(Files::createDirectories)
        Files.write(target, bytes)
    }
    override val requests: List<RecordedRequest>? = null
    override fun close() {}
}
