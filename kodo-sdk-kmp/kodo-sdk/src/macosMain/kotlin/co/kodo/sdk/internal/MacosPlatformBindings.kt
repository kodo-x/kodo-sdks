package co.kodo.sdk.internal

import co.kodo.sdk.KodoPlatformContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import platform.Foundation.NSProcessInfo

internal class MacosDeviceInfoProvider : KodoDeviceInfoProvider {
	private val cachedDeviceData: JsonObject = JsonObject(
		buildMap {
			putAll(appleCommonMetadata())
			put("platform", JsonPrimitive("macos"))
			put("os", JsonPrimitive("macOS"))
			put("osVersion", JsonPrimitive(NSProcessInfo.processInfo.operatingSystemVersionString))
			put("manufacturer", JsonPrimitive("Apple"))
			put("isEmulator", JsonPrimitive(false))
		},
	)

	override fun deviceData(): JsonObject = cachedDeviceData

	override fun isEmulator(): Boolean = false
}

internal actual fun createPlatformBindings(context: KodoPlatformContext): PlatformBindings = PlatformBindings(
	storage = AppleStorage(context.userDefaultsSuiteName),
	transport = AppleHttpTransport(),
	clock = AppleClock(),
	uuidGenerator = AppleUuidGenerator(),
	deviceInfoProvider = MacosDeviceInfoProvider(),
	networkMonitor = AlwaysConnectedNetworkMonitor,
	lifecycleMonitor = NoOpLifecycleMonitor,
)
