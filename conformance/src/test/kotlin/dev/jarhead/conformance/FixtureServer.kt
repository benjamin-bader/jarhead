package dev.jarhead.conformance

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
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

private sealed interface Lookup {
    data class Found(val bytes: ByteArray) : Lookup
    data object Missing : Lookup
    data object UpstreamUnreachable : Lookup
}

private fun isMutable(path: String) = path.contains("maven-metadata.xml") || path.contains("-SNAPSHOT/")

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
    private val cached = ConcurrentHashMap<String, ByteArray>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val upstreamClient = HttpClient.newHttpClient()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply {
        createContext("/", ::handle)
        executor = Executors.newVirtualThreadPerTaskExecutor()
        start()
    }

    val port: Int get() = server.address.port
    val url: String get() = "http://127.0.0.1:$port"

    fun put(path: String, bytes: ByteArray) {
        files[path.trimStart('/')] = bytes
    }

    fun clearRequests() = requests.clear()

    private fun handle(exchange: HttpExchange) {
        val method = exchange.requestMethod
        var path = exchange.requestURI.path.trimStart('/')
        val status = try {
            if (method != "GET" && method != "HEAD") return reply(exchange, method, path, 405, null)
            if (redirectToStorage && !path.startsWith("storage/")) {
                exchange.responseHeaders.add("Location", "$url/storage/$path")
                return reply(exchange, method, path, 302, null)
            }
            path = path.removePrefix("storage/")
            when (val lookup = resolve(path)) {
                is Lookup.Found -> {
                    setCacheHeaders(exchange, path)
                    return reply(exchange, method, path, 200, lookup.bytes)
                }
                Lookup.Missing -> 404
                Lookup.UpstreamUnreachable -> 502
            }
        } catch (e: Exception) {
            e.printStackTrace()
            500
        }
        reply(exchange, method, path, status, null)
    }

    /** Local files first, then the cache of immutable upstream files, then upstream itself. */
    private fun resolve(path: String): Lookup {
        (files[path] ?: cached[path])?.let { return Lookup.Found(it) }
        if (upstream == null) return Lookup.Missing
        val response = try {
            upstreamClient.send(
                HttpRequest.newBuilder(URI.create("$upstream/$path")).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
        } catch (_: IOException) {
            return Lookup.UpstreamUnreachable
        }
        return when (response.statusCode()) {
            200 -> Lookup.Found(response.body()).also { if (!isMutable(path)) cached[path] = response.body() }
            404 -> Lookup.Missing
            else -> Lookup.UpstreamUnreachable
        }
    }

    private fun setCacheHeaders(exchange: HttpExchange, path: String) {
        exchange.responseHeaders.add("Cache-Control", if (isMutable(path)) "max-age=60" else "public, max-age=31536000, immutable")
        exchange.responseHeaders.add("Content-Type", "application/octet-stream")
    }

    private fun reply(exchange: HttpExchange, method: String, path: String, status: Int, body: ByteArray?) {
        requests += RecordedRequest(method, path, status)
        if (body == null) {
            exchange.sendResponseHeaders(status, -1)
        } else if (method == "HEAD") {
            exchange.responseHeaders.add("Content-Length", body.size.toString())
            exchange.sendResponseHeaders(status, -1)
        } else {
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        exchange.close()
    }

    override fun close() = server.stop(0)
}
