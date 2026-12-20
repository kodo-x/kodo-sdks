package co.kodo.sdk

import co.kodo.sdk.internal.HttpRequest
import co.kodo.sdk.internal.HttpResponse
import co.kodo.sdk.internal.KodoClock
import co.kodo.sdk.internal.KodoDeviceInfoProvider
import co.kodo.sdk.internal.KodoHttpTransport
import co.kodo.sdk.internal.KodoLifecycleMonitor
import co.kodo.sdk.internal.KodoNetworkMonitor
import co.kodo.sdk.internal.KodoStorage
import co.kodo.sdk.internal.KodoUuidGenerator
import co.kodo.sdk.internal.PlatformBindings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class FakeStorage : KodoStorage {
	val entries: MutableMap<String, String> = LinkedHashMap()
	var putCount: Int = 0
		private set

	override fun getString(key: String): String? = entries[key]

	override fun putString(
		key: String,
		value: String,
	) {
		putCount++
		entries[key] = value
	}

	override fun remove(key: String) {
		entries.remove(key)
	}
}

internal class FakeClock(
	var nowMs: Long = 1_735_000_000_000L,
) : KodoClock {
	override fun nowEpochMs(): Long = nowMs

	fun advanceBy(deltaMs: Long) {
		nowMs += deltaMs
	}
}

internal class FakeUuidGenerator(
	private val prefix: String = "uuid",
) : KodoUuidGenerator {
	private var counter = 0

	override fun randomUuid(): String = "$prefix-${++counter}"
}

internal class FakeDeviceInfoProvider(
	private val emulator: Boolean = false,
	private val extra: Map<String, JsonPrimitive> = emptyMap(),
	private val onDeviceData: (() -> JsonObject)? = null,
) : KodoDeviceInfoProvider {
	override fun deviceData(): JsonObject = onDeviceData?.invoke() ?: JsonObject(
		buildMap {
			put("platform", JsonPrimitive("test"))
			put("isEmulator", JsonPrimitive(emulator))
			putAll(extra)
		},
	)

	override fun isEmulator(): Boolean = emulator
}

internal class FakeNetworkMonitor(
	var connected: Boolean = true,
) : KodoNetworkMonitor {
	private var callback: (() -> Unit)? = null
	var stopped: Boolean = false

	override fun isConnected(): Boolean = connected

	override fun start(onConnected: () -> Unit) {
		callback = onConnected
	}

	override fun stop() {
		stopped = true
		callback = null
	}

	fun emitReconnect() {
		connected = true
		callback?.invoke()
	}
}

internal class FakeLifecycleMonitor : KodoLifecycleMonitor {
	private var foregroundCallback: (() -> Unit)? = null
	private var backgroundCallback: ((() -> Unit) -> Unit)? = null
	var stopped: Boolean = false
	var backgroundCompletedCount: Int = 0

	override fun start(
		onForeground: () -> Unit,
		onBackground: (onComplete: () -> Unit) -> Unit,
	) {
		foregroundCallback = onForeground
		backgroundCallback = onBackground
	}

	override fun stop() {
		stopped = true
		foregroundCallback = null
		backgroundCallback = null
	}

	fun emitForeground() {
		foregroundCallback?.invoke()
	}

	fun emitBackground() {
		backgroundCallback?.invoke { backgroundCompletedCount++ }
	}
}

internal class FakeHttpTransport(
	private var handler: suspend (HttpRequest) -> HttpResponse = { HttpResponse(204) },
) : KodoHttpTransport {
	val requests: MutableList<HttpRequest> = mutableListOf()
	var closed: Boolean = false
		private set

	fun setHandler(next: suspend (HttpRequest) -> HttpResponse) {
		handler = next
	}

	override suspend fun post(request: HttpRequest): HttpResponse {
		requests.add(request)
		return handler(request)
	}

	override fun close() {
		closed = true
	}
}

internal class RecordingLogger : KodoLogger {
	val messages: MutableList<String> = mutableListOf()

	override fun log(
		level: KodoLogLevel,
		message: String,
		throwable: Throwable?,
	) {
		messages.add("[${level.name}] $message")
	}
}

internal class TestHarness(
	val storage: FakeStorage = FakeStorage(),
	val transport: FakeHttpTransport = FakeHttpTransport(),
	val clock: FakeClock = FakeClock(),
	val uuidGenerator: FakeUuidGenerator = FakeUuidGenerator(),
	val deviceInfoProvider: FakeDeviceInfoProvider = FakeDeviceInfoProvider(),
	val networkMonitor: FakeNetworkMonitor = FakeNetworkMonitor(),
	val lifecycleMonitor: FakeLifecycleMonitor = FakeLifecycleMonitor(),
) {
	fun toBindings(): PlatformBindings = PlatformBindings(
		storage = storage,
		transport = transport,
		clock = clock,
		uuidGenerator = uuidGenerator,
		deviceInfoProvider = deviceInfoProvider,
		networkMonitor = networkMonitor,
		lifecycleMonitor = lifecycleMonitor,
	)
}
