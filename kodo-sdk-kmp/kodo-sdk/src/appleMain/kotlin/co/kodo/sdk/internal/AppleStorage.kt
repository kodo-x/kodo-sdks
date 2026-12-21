package co.kodo.sdk.internal

import platform.Foundation.NSUserDefaults

internal class AppleStorage(
	suiteName: String? = null,
) : KodoStorage {
	private val defaults: NSUserDefaults = if (suiteName != null) {
		NSUserDefaults(suiteName = suiteName)
	} else {
		NSUserDefaults.standardUserDefaults
	}

	override fun getString(key: String): String? = defaults.stringForKey("$KEY_PREFIX$key")

	override fun putString(
		key: String,
		value: String,
	) {
		defaults.setObject(value, forKey = "$KEY_PREFIX$key")
	}

	override fun remove(key: String) {
		defaults.removeObjectForKey("$KEY_PREFIX$key")
	}

	companion object {
		internal const val KEY_PREFIX = "co.kodo.sdk."
	}
}
