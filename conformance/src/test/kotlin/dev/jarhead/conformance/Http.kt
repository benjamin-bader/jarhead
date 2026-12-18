package dev.jarhead.conformance

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

class Response(val status: Int, private val headers: Map<String, List<String>>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    fun hasHeader(name: String) = headers.containsKey(name.lowercase())
    val text get() = body.toString(Charsets.UTF_8)
}

object Http {
    private val following = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
    private val plain = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    fun get(url: String, followRedirects: Boolean = true) = send("GET", url, followRedirects)

    fun head(url: String) = send("HEAD", url, true)

    private fun send(method: String, url: String, follow: Boolean): Response {
        val request = HttpRequest.newBuilder(URI.create(url)).method(method, HttpRequest.BodyPublishers.noBody()).build()
        val response = (if (follow) following else plain).send(request, HttpResponse.BodyHandlers.ofByteArray())
        return Response(response.statusCode(), response.headers().map(), response.body())
    }
}
