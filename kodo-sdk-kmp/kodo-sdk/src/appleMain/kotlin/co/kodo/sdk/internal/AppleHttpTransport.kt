package co.kodo.sdk.internal

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.Foundation.create
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.posix.memcpy
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ExperimentalAtomicApi::class)
internal class AppleHttpTransport(
	private val timeoutSeconds: Double = DEFAULT_TIMEOUT_SECONDS,
) : KodoHttpTransport {
	private class NoRedirectDelegate :
		NSObject(),
		NSURLSessionTaskDelegateProtocol {
		override fun URLSession(
			session: NSURLSession,
			task: NSURLSessionTask,
			willPerformHTTPRedirection: NSHTTPURLResponse,
			newRequest: NSURLRequest,
			completionHandler: (NSURLRequest?) -> Unit,
		) {
			completionHandler(null)
		}
	}

	private val session: NSURLSession = NSURLSession.sessionWithConfiguration(
		configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
			HTTPCookieStorage = null
			URLCache = null
			HTTPShouldSetCookies = false
			timeoutIntervalForRequest = timeoutSeconds
		},
		delegate = NoRedirectDelegate(),
		delegateQueue = null,
	)

	override suspend fun post(request: HttpRequest): HttpResponse = suspendCancellableCoroutine { continuation ->
		val nsUrl = NSURL.URLWithString(request.url)
			?: throw IllegalArgumentException("Invalid request URL")
		val nsRequest = NSMutableURLRequest(uRL = nsUrl).apply {
			setHTTPMethod("POST")
			setTimeoutInterval(timeoutSeconds)
			for ((name, value) in request.headers) {
				setValue(value, forHTTPHeaderField = name)
			}
			val bytes = request.body.encodeToByteArray()
			val bodyData = if (bytes.isEmpty()) {
				NSData()
			} else {
				bytes.usePinned { pinned ->
					NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
				}
			}
			setHTTPBody(bodyData)
		}

		val completed = AtomicBoolean(false)
		val task = session.dataTaskWithRequest(nsRequest) { data, response, error ->
			if (!completed.compareAndSet(expectedValue = false, newValue = true)) {
				return@dataTaskWithRequest
			}
			if (error != null) {
				continuation.resumeWithException(IllegalStateException(error.localizedDescription))
				return@dataTaskWithRequest
			}
			val statusCode = (response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 0
			val responseBody = data?.let { decodeCappedUtf8(it) }
			continuation.resume(HttpResponse(statusCode = statusCode, body = responseBody))
		}

		continuation.invokeOnCancellation {
			completed.store(true)
			task.cancel()
		}
		task.resume()
	}

	override fun close() {
		session.invalidateAndCancel()
	}

	private fun decodeCappedUtf8(data: NSData): String {
		val length = minOf(data.length.toInt(), MAX_RESPONSE_BYTES)
		if (length <= 0) return ""
		val bytesPtr = data.bytes ?: return ""
		val buffer = ByteArray(length)
		buffer.usePinned { pinned ->
			memcpy(pinned.addressOf(0), bytesPtr, length.toULong())
		}
		return buffer.decodeToString()
	}

	companion object {
		const val DEFAULT_TIMEOUT_SECONDS = 15.0
		const val MAX_RESPONSE_BYTES = 4_096
	}
}
