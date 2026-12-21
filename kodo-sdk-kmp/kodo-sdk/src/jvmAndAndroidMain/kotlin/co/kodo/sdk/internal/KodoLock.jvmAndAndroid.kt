package co.kodo.sdk.internal

import java.util.concurrent.locks.ReentrantLock

internal actual class KodoLock actual constructor() {
	private val delegate = ReentrantLock()

	actual fun lock() {
		delegate.lock()
	}

	actual fun unlock() {
		delegate.unlock()
	}
}
