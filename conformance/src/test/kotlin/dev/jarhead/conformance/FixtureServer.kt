package dev.jarhead.conformance

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

data class RecordedRequest(val method: String, val path: String, val status: Int)

/**
 * An in-JVM Maven repository that serves files from memory, records every request, and can
 * redirect to a "storage" location or fall through to an upstream repository.
 *
 * It is the reference implementation of the spec: every test must pass against it.
 */
class FixtureServer(
    port: Int = 0,
    /** Serve every file via a 302 to `/storage/<path>` (spec LAY-4). */
    private val redirectToStorage: Boolean = false,
    /** Base URL of an upstream repository to fall through to for files not held locally. */
    private val upstream: String? = null,
) : AutoCloseable {
    private val files = ConcurrentHashMap<String, ByteArray>()
    private val cache = ConcurrentHashMap<String, ByteArray>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val http = HttpClient.newHttpClient()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply {
        createContext("/", ::handle)
        executor = Executors.newVirtualThreadPerTaskExecutor()
        start()
    }

    val port get() = server.address.port
    val url get() = "http://127.0.0.1:$port"

    fun put(path: String, bytes: ByteArray) {
        files[path.trimStart('/')] = bytes
    }

    fun clearRequests() = requests.clear()

    private fun handle(ex: HttpExchange) {
        val method = ex.requestMethod
        var path = ex.requestURI.path.trimStart('/')
        val status = try {
            if (method != "GET" && method != "HEAD") return reply(ex, method, path, 405, null)
            if (redirectToStorage && !path.startsWith("storage/")) {
                ex.responseHeaders.add("Location", "$url/storage/$path")
                return reply(ex, method, path, 302, null)
            }
            path = path.removePrefix("storage/")
            val body = files[path] ?: cache[path] ?: fetchUpstream(path)
            when {
                body == null -> 404
                body === UPSTREAM_FAILED -> 502
                else -> {
                    cacheHeaders(ex, path)
                    return reply(ex, method, path, 200, body)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            500
        }
        reply(ex, method, path, status, null)
    }

    private fun cacheHeaders(ex: HttpExchange, path: String) {
        val mutable = path.contains("maven-metadata.xml") || path.contains("-SNAPSHOT/")
        ex.responseHeaders.add("Cache-Control", if (mutable) "max-age=60" else "public, max-age=31536000, immutable")
        ex.responseHeaders.add("Content-Type", "application/octet-stream")
    }

    private fun fetchUpstream(path: String): ByteArray? {
        if (upstream == null) return null
        val response = try {
            http.send(
                HttpRequest.newBuilder(URI.create("$upstream/$path")).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
        } catch (e: java.io.IOException) {
            return UPSTREAM_FAILED
        }
        return when (response.statusCode()) {
            200 -> response.body().also {
                val mutable = path.contains("maven-metadata.xml") || path.contains("-SNAPSHOT/")
                if (!mutable) cache[path] = it
            }
            404 -> null
            else -> UPSTREAM_FAILED
        }
    }

    private fun reply(ex: HttpExchange, method: String, path: String, status: Int, body: ByteArray?) {
        requests += RecordedRequest(method, path, status)
        if (body == null) {
            ex.sendResponseHeaders(status, -1)
        } else if (method == "HEAD") {
            ex.responseHeaders.add("Content-Length", body.size.toString())
            ex.sendResponseHeaders(status, -1)
        } else {
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        ex.close()
    }

    override fun close() = server.stop(0)

    private companion object {
        val UPSTREAM_FAILED = ByteArray(0)
    }
}
