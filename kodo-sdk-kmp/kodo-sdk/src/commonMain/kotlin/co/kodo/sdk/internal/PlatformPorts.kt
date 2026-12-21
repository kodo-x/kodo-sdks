package co.kodo.sdk.internal

import co.kodo.sdk.KodoPlatformContext
import kotlinx.serialization.json.JsonObject

internal const val SDK_NAME = "kodo-sdk-kmp"
internal const val SDK_VERSION = "0.1.0"

internal data class HttpRequest(
	val url: String,
	val headers: Map<String, String>,
	val body: String,
)

internal data class HttpResponse(
	val statusCode: Int,
	val body: String? = null,
)

internal interface KodoHttpTransport {
	suspend fun post(request: HttpRequest): HttpResponse

	fun close() = Unit
}

internal interface KodoStorage {
	fun getString(key: String): String?

	fun putString(
		key: String,
		value: String,
	)

	fun remove(key: String)
}

internal interface KodoClock {
	fun nowEpochMs(): Long
}

internal interface KodoUuidGenerator {
	fun randomUuid(): String
}

internal interface KodoDeviceInfoProvider {
	fun deviceData(): JsonObject

	fun isEmulator(): Boolean
}

internal interface KodoNetworkMonitor {
	fun isConnected(): Boolean

	fun start(onConnected: () -> Unit)

	fun stop()
}

internal interface KodoLifecycleMonitor {
	fun start(
		onForeground: () -> Unit,
		onBackground: (onComplete: () -> Unit) -> Unit,
	)

	fun stop()
}

internal object AlwaysConnectedNetworkMonitor : KodoNetworkMonitor {
	override fun isConnected(): Boolean = true

	override fun start(onConnected: () -> Unit) = Unit

	override fun stop() = Unit
}

internal object NoOpLifecycleMonitor : KodoLifecycleMonitor {
	override fun start(
		onForeground: () -> Unit,
		onBackground: (onComplete: () -> Unit) -> Unit,
	) = Unit

	override fun stop() = Unit
}

internal data class PlatformBindings(
	val storage: KodoStorage,
	val transport: KodoHttpTransport,
	val clock: KodoClock,
	val uuidGenerator: KodoUuidGenerator,
	val deviceInfoProvider: KodoDeviceInfoProvider,
	val networkMonitor: KodoNetworkMonitor,
	val lifecycleMonitor: KodoLifecycleMonitor,
)

internal expect fun createPlatformBindings(context: KodoPlatformContext): PlatformBindings
