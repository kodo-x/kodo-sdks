package co.kodo.sdk.internal

import platform.Foundation.NSLock

internal actual class KodoLock actual constructor() {
	private val delegate = NSLock()

	actual fun lock() {
		delegate.lock()
	}

	actual fun unlock() {
		delegate.unlock()
	}
}
