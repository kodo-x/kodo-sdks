package co.kodo.sdk.internal

import kotlinx.serialization.json.JsonPrimitive
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.NSUUID
import platform.Foundation.currentLocale
import platform.Foundation.localTimeZone
import platform.Foundation.localeIdentifier
import platform.Foundation.timeIntervalSince1970

internal class AppleClock : KodoClock {
	override fun nowEpochMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()
}

internal class AppleUuidGenerator : KodoUuidGenerator {
	override fun randomUuid(): String = NSUUID().UUIDString
}

internal fun appleCommonMetadata(): Map<String, JsonPrimitive> = buildMap {
	put("locale", JsonPrimitive(NSLocale.currentLocale.localeIdentifier))
	put("timezone", JsonPrimitive(NSTimeZone.localTimeZone.name))
	put("sdkName", JsonPrimitive(SDK_NAME))
	put("sdkVersion", JsonPrimitive(SDK_VERSION))

	val bundle = NSBundle.mainBundle
	bundle.bundleIdentifier?.let { put("appId", JsonPrimitive(it)) }
	(bundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String)?.let {
		put("appVersion", JsonPrimitive(it))
	}
	(bundle.objectForInfoDictionaryKey("CFBundleVersion") as? String)?.let {
		put("appBuild", JsonPrimitive(it))
	}
}
