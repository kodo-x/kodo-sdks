package co.kodo.sdk.internal

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import co.kodo.sdk.KodoPlatformContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class AndroidSharedPreferencesStorage(
	context: Context,
) : KodoStorage {
	private val prefs: SharedPreferences =
		context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

	override fun getString(key: String): String? = prefs.getString(key, null)

	override fun putString(
		key: String,
		value: String,
	) {
		prefs.edit().putString(key, value).apply()
	}

	override fun remove(key: String) {
		prefs.edit().remove(key).apply()
	}

	companion object {
		private const val PREFS_NAME = "co.kodo.sdk"
	}
}

internal class AndroidDeviceInfoProvider(
	private val context: Context,
) : KodoDeviceInfoProvider {
	private val emulator: Boolean = detectEmulator()

	override fun deviceData(): JsonObject = JsonObject(
		buildMap {
			put("platform", JsonPrimitive("android"))
			put("os", JsonPrimitive("Android"))
			put("osVersion", JsonPrimitive(Build.VERSION.RELEASE ?: "unknown"))
			put("osApiLevel", JsonPrimitive(Build.VERSION.SDK_INT))
			put("manufacturer", JsonPrimitive(Build.MANUFACTURER ?: "unknown"))
			put("model", JsonPrimitive(Build.MODEL ?: "unknown"))
			put("brand", JsonPrimitive(Build.BRAND ?: "unknown"))
			put("locale", JsonPrimitive(Locale.getDefault().toLanguageTag()))
			put("timezone", JsonPrimitive(TimeZone.getDefault().id))
			put("sdkName", JsonPrimitive(SDK_NAME))
			put("sdkVersion", JsonPrimitive(SDK_VERSION))
			put("isEmulator", JsonPrimitive(emulator))

			val metrics = context.resources?.displayMetrics
			if (metrics != null) {
				put("screenWidth", JsonPrimitive(metrics.widthPixels))
				put("screenHeight", JsonPrimitive(metrics.heightPixels))
				put("screenDensity", JsonPrimitive(metrics.density.toDouble()))
			}

			val pkgInfo = runCatching {
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
					context.packageManager.getPackageInfo(
						context.packageName,
						PackageManager.PackageInfoFlags.of(0L),
					)
				} else {
					@Suppress("DEPRECATION")
					context.packageManager.getPackageInfo(context.packageName, 0)
				}
			}.getOrNull()

			if (pkgInfo != null) {
				put("appId", JsonPrimitive(context.packageName))
				pkgInfo.versionName?.let { put("appVersion", JsonPrimitive(it)) }
				val buildNumber = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
					pkgInfo.longVersionCode
				} else {
					@Suppress("DEPRECATION")
					pkgInfo.versionCode.toLong()
				}
				put("appBuild", JsonPrimitive(buildNumber.toString()))
			}
		},
	)

	override fun isEmulator(): Boolean = emulator

	private fun detectEmulator(): Boolean {
		val fingerprint = Build.FINGERPRINT.orEmpty()
		val model = Build.MODEL.orEmpty()
		val manufacturer = Build.MANUFACTURER.orEmpty()
		val brand = Build.BRAND.orEmpty()
		val device = Build.DEVICE.orEmpty()
		val hardware = Build.HARDWARE.orEmpty()
		val product = Build.PRODUCT.orEmpty()
		return fingerprint.startsWith("generic") ||
			fingerprint.startsWith("unknown") ||
			model.contains("google_sdk") ||
			model.contains("Emulator") ||
			model.contains("Android SDK built for x86") ||
			manufacturer.contains("Genymotion") ||
			(brand.startsWith("generic") && device.startsWith("generic")) ||
			hardware.contains("goldfish") ||
			hardware.contains("ranchu") ||
			product.contains("sdk_gphone") ||
			product.contains("emulator") ||
			product.contains("simulator")
	}
}

internal class AndroidNetworkMonitor(
	private val context: Context,
) : KodoNetworkMonitor {
	private val connectivityManager: ConnectivityManager? =
		runCatching { context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
	private val connected = AtomicBoolean(true)
	private var networkCallback: ConnectivityManager.NetworkCallback? = null

	override fun isConnected(): Boolean {
		val manager = connectivityManager ?: return true
		return runCatching {
			val network = manager.activeNetwork ?: return@runCatching false
			val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching false
			capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
		}.getOrElse { true }
	}

	override fun start(onConnected: () -> Unit) {
		val manager = connectivityManager ?: return
		connected.set(isConnected())
		val callback = object : ConnectivityManager.NetworkCallback() {
			override fun onAvailable(network: Network) {
				val wasConnected = connected.getAndSet(true)
				if (!wasConnected) {
					onConnected()
				}
			}

			override fun onLost(network: Network) {
				connected.set(false)
			}
		}
		val registered = runCatching {
			manager.registerDefaultNetworkCallback(callback)
			true
		}.getOrElse { false }
		if (registered) {
			networkCallback = callback
		}
	}

	override fun stop() {
		val manager = connectivityManager ?: return
		val callback = networkCallback ?: return
		networkCallback = null
		runCatching { manager.unregisterNetworkCallback(callback) }
	}
}

internal class AndroidLifecycleMonitor(
	context: Context,
) : KodoLifecycleMonitor {
	private val application: Application? = context.applicationContext as? Application
	private val startedActivities = AtomicInteger(0)
	private val hasBeenBackgrounded = AtomicBoolean(false)
	private var isChangingConfigurations = false
	private var callbacks: Application.ActivityLifecycleCallbacks? = null

	override fun start(
		onForeground: () -> Unit,
		onBackground: (onComplete: () -> Unit) -> Unit,
	) {
		val app = application ?: return
		val listener = object : Application.ActivityLifecycleCallbacks {
			override fun onActivityCreated(
				activity: Activity,
				savedInstanceState: Bundle?,
			) = Unit

			override fun onActivityStarted(activity: Activity) {
				val count = startedActivities.incrementAndGet()
				if (count == 1 && !isChangingConfigurations && hasBeenBackgrounded.get()) {
					onForeground()
				}
				isChangingConfigurations = false
			}

			override fun onActivityResumed(activity: Activity) = Unit

			override fun onActivityPaused(activity: Activity) = Unit

			override fun onActivityStopped(activity: Activity) {
				isChangingConfigurations = activity.isChangingConfigurations
				val count = startedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
				if (count == 0 && !isChangingConfigurations) {
					hasBeenBackgrounded.set(true)
					onBackground {}
				}
			}

			override fun onActivitySaveInstanceState(
				activity: Activity,
				outState: Bundle,
			) = Unit

			override fun onActivityDestroyed(activity: Activity) = Unit
		}
		callbacks = listener
		app.registerActivityLifecycleCallbacks(listener)
	}

	override fun stop() {
		val app = application ?: return
		val listener = callbacks ?: return
		callbacks = null
		app.unregisterActivityLifecycleCallbacks(listener)
	}
}

internal actual fun createPlatformBindings(context: KodoPlatformContext): PlatformBindings {
	val appContext = context.applicationContext
	return PlatformBindings(
		storage = AndroidSharedPreferencesStorage(appContext),
		transport = HttpUrlConnectionTransport(),
		clock = SystemKodoClock(),
		uuidGenerator = JvmUuidGenerator(),
		deviceInfoProvider = AndroidDeviceInfoProvider(appContext),
		networkMonitor = AndroidNetworkMonitor(appContext),
		lifecycleMonitor = AndroidLifecycleMonitor(appContext),
	)
}
