package co.kodo.sdk.internal

import co.kodo.sdk.KodoPlatformContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

internal class InMemoryKodoStorage : KodoStorage {
	private val map = ConcurrentHashMap<String, String>()

	override fun getString(key: String): String? = map[key]

	override fun putString(
		key: String,
		value: String,
	) {
		map[key] = value
	}

	override fun remove(key: String) {
		map.remove(key)
	}
}

internal class JvmDeviceInfoProvider : KodoDeviceInfoProvider {
	private val cachedDeviceData: JsonObject = JsonObject(
		buildMap {
			put("platform", JsonPrimitive("jvm"))
			put("os", JsonPrimitive(System.getProperty("os.name") ?: "unknown"))
			put("osVersion", JsonPrimitive(System.getProperty("os.version") ?: "unknown"))
			put("arch", JsonPrimitive(System.getProperty("os.arch") ?: "unknown"))
			put("locale", JsonPrimitive(Locale.getDefault().toLanguageTag()))
			put("timezone", JsonPrimitive(TimeZone.getDefault().id))
			put("sdkName", JsonPrimitive(SDK_NAME))
			put("sdkVersion", JsonPrimitive(SDK_VERSION))
			put("isEmulator", JsonPrimitive(false))
		},
	)

	override fun deviceData(): JsonObject = cachedDeviceData

	override fun isEmulator(): Boolean = false
}

internal actual fun createPlatformBindings(context: KodoPlatformContext): PlatformBindings = PlatformBindings(
	storage = InMemoryKodoStorage(),
	transport = HttpUrlConnectionTransport(),
	clock = SystemKodoClock(),
	uuidGenerator = JvmUuidGenerator(),
	deviceInfoProvider = JvmDeviceInfoProvider(),
	networkMonitor = AlwaysConnectedNetworkMonitor,
	lifecycleMonitor = NoOpLifecycleMonitor,
)
