package co.kodo.sdk.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class HttpUrlConnectionTransport(
	private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
	private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) : KodoHttpTransport {
	private val closed = AtomicBoolean(false)
	private val activeConnections: MutableSet<HttpURLConnection> =
		Collections.newSetFromMap(ConcurrentHashMap<HttpURLConnection, Boolean>())

	override suspend fun post(request: HttpRequest): HttpResponse = suspendCancellableCoroutine { continuation ->
		val completed = AtomicBoolean(false)
		val stateLock = Any()
		var activeConnection: HttpURLConnection? = null
		var workerThread: Thread? = null
		var cancelled = false

		continuation.invokeOnCancellation {
			completed.set(true)
			val connToClose = synchronized(stateLock) {
				cancelled = true
				workerThread?.interrupt()
				activeConnection
			}
			if (connToClose != null) {
				disconnectAsync(connToClose)
			}
		}

		if (completed.get()) return@suspendCancellableCoroutine

		val task = Runnable {
			var enteredWorker = false
			var openedConnection: HttpURLConnection? = null
			try {
				val closedBeforeStart = synchronized(stateLock) {
					when {
						cancelled || completed.get() -> return@Runnable
						closed.get() -> true
						else -> {
							workerThread = Thread.currentThread()
							enteredWorker = true
							false
						}
					}
				}
				if (closedBeforeStart) {
					throw IOException("HTTP transport is closed")
				}

				val opened = URI(request.url).toURL().openConnection() as HttpURLConnection
				openedConnection = opened
				activeConnections.add(opened)

				val closedAfterOpen = synchronized(stateLock) {
					when {
						cancelled || completed.get() -> return@Runnable
						closed.get() -> true
						else -> {
							activeConnection = opened
							false
						}
					}
				}
				if (closedAfterOpen) {
					throw IOException("HTTP transport is closed")
				}

				opened.requestMethod = "POST"
				opened.instanceFollowRedirects = false
				opened.connectTimeout = connectTimeoutMs
				opened.readTimeout = readTimeoutMs
				opened.doOutput = true
				opened.useCaches = false
				for ((name, value) in request.headers) {
					opened.setRequestProperty(name, value)
				}

				val payloadBytes = request.body.toByteArray(Charsets.UTF_8)
				opened.setFixedLengthStreamingMode(payloadBytes.size)
				opened.outputStream.use { output ->
					output.write(payloadBytes)
					output.flush()
				}

				val statusCode = opened.responseCode
				val stream = try {
					if (statusCode in 200..399) opened.inputStream else opened.errorStream
				} catch (_: IOException) {
					opened.errorStream
				}
				val responseBody = stream?.use { readCappedUtf8(it) }
				if (completed.compareAndSet(false, true)) {
					continuation.resume(HttpResponse(statusCode = statusCode, body = responseBody))
				}
			} catch (ex: Throwable) {
				if (completed.compareAndSet(false, true)) {
					continuation.resumeWithException(ex)
				}
			} finally {
				if (enteredWorker) {
					synchronized(stateLock) {
						workerThread = null
						activeConnection = null
						Thread.interrupted()
					}
				}
				openedConnection?.let { conn ->
					activeConnections.remove(conn)
					runCatching { conn.disconnect() }
				}
			}
		}

		try {
			Dispatchers.IO.dispatch(EmptyCoroutineContext, task)
		} catch (ex: Throwable) {
			if (completed.compareAndSet(false, true)) {
				continuation.resumeWithException(ex)
			}
		}
	}

	override fun close() {
		if (!closed.compareAndSet(false, true)) return
		val snapshot = ArrayList<HttpURLConnection>()
		val iterator = activeConnections.iterator()
		while (iterator.hasNext()) {
			val conn = iterator.next()
			iterator.remove()
			snapshot.add(conn)
		}
		if (snapshot.isNotEmpty()) {
			disconnectAsync(snapshot)
		}
	}

	private fun disconnectAsync(connection: HttpURLConnection) {
		try {
			Dispatchers.IO.dispatch(
				EmptyCoroutineContext,
				Runnable {
					runCatching { connection.disconnect() }
				},
			)
		} catch (_: Throwable) {
			runCatching { connection.disconnect() }
		}
	}

	private fun disconnectAsync(connections: List<HttpURLConnection>) {
		try {
			Dispatchers.IO.dispatch(
				EmptyCoroutineContext,
				Runnable {
					for (connection in connections) {
						runCatching { connection.disconnect() }
					}
				},
			)
		} catch (_: Throwable) {
			for (connection in connections) {
				runCatching { connection.disconnect() }
			}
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
