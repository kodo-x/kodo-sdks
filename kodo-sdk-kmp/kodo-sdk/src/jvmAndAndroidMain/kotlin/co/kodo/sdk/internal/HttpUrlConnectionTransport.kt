package co.kodo.sdk.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

internal class HttpUrlConnectionTransport(
	private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
	private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) : KodoHttpTransport {
	override suspend fun post(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
		currentCoroutineContext().ensureActive()
		val connection = (URI(request.url).toURL().openConnection() as HttpURLConnection)
		val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
			if (cause != null) {
				runCatching { connection.disconnect() }
			}
		}
		try {
			connection.requestMethod = "POST"
			connection.instanceFollowRedirects = false
			connection.connectTimeout = connectTimeoutMs
			connection.readTimeout = readTimeoutMs
			connection.doOutput = true
			connection.useCaches = false
			for ((name, value) in request.headers) {
				connection.setRequestProperty(name, value)
			}

			val payloadBytes = request.body.toByteArray(Charsets.UTF_8)
			connection.setFixedLengthStreamingMode(payloadBytes.size)
			connection.outputStream.use { output ->
				output.write(payloadBytes)
				output.flush()
			}

			val statusCode = connection.responseCode
			val stream = try {
				if (statusCode in 200..399) connection.inputStream else connection.errorStream
			} catch (_: IOException) {
				connection.errorStream
			}
			val responseBody = stream?.use { readCappedUtf8(it) }
			HttpResponse(statusCode = statusCode, body = responseBody)
		} catch (ex: IOException) {
			currentCoroutineContext().ensureActive()
			throw ex
		} finally {
			cancelHandle?.dispose()
			connection.disconnect()
		}
	}

	private fun readCappedUtf8(stream: InputStream): String {
		val output = ByteArrayOutputStream()
		val buffer = ByteArray(1024)
		var remaining = MAX_RESPONSE_BYTES
		while (remaining > 0) {
			val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
			if (read <= 0) break
			output.write(buffer, 0, read)
			remaining -= read
		}
		return output.toByteArray().decodeToString()
	}

	companion object {
		const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
		const val DEFAULT_READ_TIMEOUT_MS = 15_000
		const val MAX_RESPONSE_BYTES = 4_096
	}
}
