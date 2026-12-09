package com.dchernykh.trainingrecorder.wear.connector

import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** One field of a multipart body: either a value or the file itself. */
sealed interface Part {
    data class Text(
        val name: String,
        val value: String,
    ) : Part

    data class File(
        val name: String,
        val fileName: String,
        val open: () -> java.io.InputStream,
    ) : Part
}

/**
 * The multipart POST both upload endpoints expect.
 *
 * Written by hand rather than pulled from a library: the watch APK is the one
 * place where a dependency's size is felt, and this is one request shape used
 * twice. The file is streamed rather than buffered - a six-hour ride is
 * megabytes, and holding it in memory on a watch is how an upload gets killed.
 */
object HttpUpload {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val BUFFER_BYTES = 8 * 1024
    private const val LINE = "\r\n"

    data class Response(
        val statusCode: Int,
        val body: String,
        /**
         * Where the answer points next. Garmin accepts most uploads with a 202
         * and puts the address to ask about the upload here, not in the body.
         */
        val location: String? = null,
    )

    /** A plain form post, for the token exchanges that are not file uploads. */
    fun form(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val body =
            fields.entries.joinToString("&") { (key, value) ->
                "${encode(key)}=${encode(value)}"
            }
        // The default first, so a caller that needs its own content type or an
        // authorization header gets the one it asked for.
        return exchange(
            "POST",
            url,
            mapOf("Content-Type" to "application/x-www-form-urlencoded") + headers,
            body.toByteArray(),
        )
    }

    /** A read, such as asking how an upload is getting on. */
    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): Response = exchange("GET", url, headers, body = null)

    /** A JSON body sent with PUT, which changes the fields it names and no others. */
    fun putJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
    ): Response = exchange("PUT", url, mapOf("Content-Type" to "application/json") + headers, json.toByteArray())

    private fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            // Bounded like the upload: a token endpoint that never answers would
            // otherwise hold the whole drain until WorkManager's ten-minute cap.
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            responseOf(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

    fun post(
        url: String,
        parts: List<Part>,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val boundary = "----trainingrecorder${UUID.randomUUID()}"
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            // Streamed in fixed chunks so the request body never has to be
            // buffered whole before the first byte goes out.
            connection.setChunkedStreamingMode(BUFFER_BYTES)
            connection.outputStream.use { writeBody(it, parts, boundary) }
            responseOf(connection)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * The body whatever the status: an OAuth error or a refused upload arrives
     * as JSON with a 4xx, and the caller needs to read it rather than guess.
     */
    private fun responseOf(connection: HttpURLConnection): Response {
        val status = connection.responseCode
        val stream = if (status in SUCCESS) connection.inputStream else connection.errorStream
        return Response(
            status,
            stream?.bufferedReader()?.use { it.readText() }.orEmpty(),
            connection.getHeaderField("Location"),
        )
    }

    private fun writeBody(
        out: OutputStream,
        parts: List<Part>,
        boundary: String,
    ) {
        parts.forEach { part ->
            out.write("--$boundary$LINE".toByteArray())
            when (part) {
                is Part.Text -> {
                    out.write("Content-Disposition: form-data; name=\"${part.name}\"$LINE$LINE".toByteArray())
                    out.write(part.value.toByteArray())
                }
                is Part.File -> {
                    out.write(
                        (
                            "Content-Disposition: form-data; name=\"${part.name}\"; " +
                                "filename=\"${part.fileName}\"$LINE" +
                                "Content-Type: application/octet-stream$LINE$LINE"
                        ).toByteArray(),
                    )
                    part.open().use { it.copyTo(out, BUFFER_BYTES) }
                }
            }
            out.write(LINE.toByteArray())
        }
        out.write("--$boundary--$LINE".toByteArray())
    }

    private val SUCCESS = 200..299
}
