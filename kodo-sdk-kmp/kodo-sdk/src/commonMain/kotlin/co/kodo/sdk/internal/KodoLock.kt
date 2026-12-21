package co.kodo.sdk.internal

internal expect class KodoLock() {
	fun lock()

	fun unlock()
}

internal inline fun <T> KodoLock.withLock(block: () -> T): T {
	lock()
	try {
		return block()
	} finally {
		unlock()
	}
}
