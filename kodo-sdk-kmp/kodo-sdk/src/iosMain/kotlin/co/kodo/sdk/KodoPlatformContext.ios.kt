package co.kodo.sdk

actual class KodoPlatformContext(
	val userDefaultsSuiteName: String? = null,
) {
	constructor() : this(userDefaultsSuiteName = null)
}
