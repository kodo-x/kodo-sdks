package co.kodo.sdk.internal

import co.kodo.sdk.KodoPlatformContext
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import platform.CoreGraphics.CGRectGetHeight
import platform.CoreGraphics.CGRectGetWidth
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSThread
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_monitor_t
import platform.Network.nw_path_status_satisfied
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import platform.UIKit.UIDevice
import platform.UIKit.UIScreen
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalForeignApi::class)
internal class IosDeviceInfoProvider : KodoDeviceInfoProvider {
	private val emulator: Boolean = detectSimulator()

	@Volatile
	private var cachedDeviceData: JsonObject

	init {
		if (NSThread.isMainThread) {
			cachedDeviceData = buildFullDeviceData()
		} else {
			cachedDeviceData = buildBaseDeviceData()
			dispatch_async(dispatch_get_main_queue()) {
				cachedDeviceData = buildFullDeviceData()
			}
		}
	}

	override fun deviceData(): JsonObject = cachedDeviceData

	override fun isEmulator(): Boolean = emulator

	private fun buildBaseDeviceData(): JsonObject = JsonObject(
		buildMap {
			putAll(appleCommonMetadata())
			put("platform", JsonPrimitive("ios"))
			put("os", JsonPrimitive("iOS"))
			put("manufacturer", JsonPrimitive("Apple"))
			put("isEmulator", JsonPrimitive(emulator))
		},
	)

	private fun buildFullDeviceData(): JsonObject = JsonObject(
		buildMap {
			putAll(appleCommonMetadata())
			val device = UIDevice.currentDevice
			val screen = UIScreen.mainScreen
			val bounds = screen.bounds

			put("platform", JsonPrimitive("ios"))
			put("os", JsonPrimitive(device.systemName))
			put("osVersion", JsonPrimitive(device.systemVersion))
			put("manufacturer", JsonPrimitive("Apple"))
			put("model", JsonPrimitive(device.model))
			put("screenWidth", JsonPrimitive(CGRectGetWidth(bounds).toInt()))
			put("screenHeight", JsonPrimitive(CGRectGetHeight(bounds).toInt()))
			put("screenDensity", JsonPrimitive(screen.scale))
			put("isEmulator", JsonPrimitive(emulator))
		},
	)

	private fun detectSimulator(): Boolean {
		val env = NSProcessInfo.processInfo.environment
		return env["SIMULATOR_DEVICE_NAME"] != null || env["SIMULATOR_MODEL_IDENTIFIER"] != null
	}
}

@OptIn(ExperimentalAtomicApi::class)
internal class IosLifecycleMonitor : KodoLifecycleMonitor {
	private var foregroundObserver: NSObjectProtocol? = null
	private var backgroundObserver: NSObjectProtocol? = null

	override fun start(
		onForeground: () -> Unit,
		onBackground: (onComplete: () -> Unit) -> Unit,
	) {
		val center = NSNotificationCenter.defaultCenter
		foregroundObserver = center.addObserverForName(
			name = UIApplicationWillEnterForegroundNotification,
			`object` = null,
			queue = null,
		) { _ ->
			onForeground()
		}
		backgroundObserver = center.addObserverForName(
			name = UIApplicationDidEnterBackgroundNotification,
			`object` = null,
			queue = null,
		) { _ ->
			val app = UIApplication.sharedApplication
			val ended = AtomicBoolean(false)
			var taskId: UIBackgroundTaskIdentifier = UIBackgroundTaskInvalid
			fun endTask() {
				if (ended.compareAndSet(expectedValue = false, newValue = true)) {
					val idToEnd = taskId
					if (idToEnd != UIBackgroundTaskInvalid) {
						taskId = UIBackgroundTaskInvalid
						app.endBackgroundTask(idToEnd)
					}
				}
			}
			taskId = app.beginBackgroundTaskWithName("co.kodo.sdk.flush") {
				endTask()
			}
			onBackground { endTask() }
		}
	}

	override fun stop() {
		val center = NSNotificationCenter.defaultCenter
		foregroundObserver?.let { center.removeObserver(it) }
		backgroundObserver?.let { center.removeObserver(it) }
		foregroundObserver = null
		backgroundObserver = null
	}
}

@OptIn(ExperimentalForeignApi::class)
internal class IosNetworkMonitor : KodoNetworkMonitor {
	@Volatile
	private var connected: Boolean = true
	private var monitor: nw_path_monitor_t = null

	override fun isConnected(): Boolean = connected

	override fun start(onConnected: () -> Unit) {
		val pathMonitor = nw_path_monitor_create()
		monitor = pathMonitor
		nw_path_monitor_set_update_handler(pathMonitor) { path ->
			val isSatisfied = path != null && nw_path_get_status(path) == nw_path_status_satisfied
			val wasConnected = connected
			connected = isSatisfied
			if (isSatisfied && !wasConnected) {
				onConnected()
			}
		}
		val queue = dispatch_queue_create("co.kodo.sdk.network", null)
		nw_path_monitor_set_queue(pathMonitor, queue)
		nw_path_monitor_start(pathMonitor)
	}

	override fun stop() {
		val active = monitor ?: return
		monitor = null
		nw_path_monitor_cancel(active)
	}
}

internal actual fun createPlatformBindings(context: KodoPlatformContext): PlatformBindings = PlatformBindings(
	storage = AppleStorage(context.userDefaultsSuiteName),
	transport = AppleHttpTransport(),
	clock = AppleClock(),
	uuidGenerator = AppleUuidGenerator(),
	deviceInfoProvider = IosDeviceInfoProvider(),
	networkMonitor = IosNetworkMonitor(),
	lifecycleMonitor = IosLifecycleMonitor(),
)
