package dev.jarhead.conformance

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** A raw HTTP response: status, headers (names lowercased), body. */
class Response(val status: Int, private val headers: Map<String, List<String>>, val body: ByteArray) {
    /** The first value of [name], or null; header names are case-insensitive. */
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()

    fun hasHeader(name: String): Boolean = headers.containsKey(name.lowercase())

    val text: String get() = body.decodeToString()
}

/** Minimal raw HTTP for the conformance checks: no client library, so nothing stands between us and the wire. */
object Http {
    private val following = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
    private val direct = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    fun get(url: String, followRedirects: Boolean = true): Response = request("GET", url, followRedirects = followRedirects)

    fun head(url: String): Response = request("HEAD", url)

    /** Send [method] to [url] with optional [headers] and [body]; follows redirects by default. */
    fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        followRedirects: Boolean = true,
    ): Response {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create(url)).method(method, publisher).apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        val response = (if (followRedirects) following else direct).send(request, HttpResponse.BodyHandlers.ofByteArray())
        return Response(response.statusCode(), response.headers().map(), response.body())
    }
}
