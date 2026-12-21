package co.kodo.sdk.internal

internal data class ScreenSnapshot(
	val currentScreen: String? = null,
	val previousScreen: String? = null,
	val currentScreenEnteredAtMs: Long? = null,
)

internal data class ScreenTransition(
	val snapshot: ScreenSnapshot,
	val previousScreen: String?,
	val previousScreenTimeSeconds: Long?,
)

internal object ScreenTracker {
	fun record(
		snapshot: ScreenSnapshot,
		screenName: String,
		nowMs: Long,
	): ScreenTransition {
		val normalized = screenName.trim()
		if (normalized.isEmpty()) {
			return ScreenTransition(
				snapshot = snapshot,
				previousScreen = snapshot.previousScreen,
				previousScreenTimeSeconds = null,
			)
		}
		if (snapshot.currentScreen == normalized) {
			return ScreenTransition(
				snapshot = snapshot,
				previousScreen = snapshot.previousScreen,
				previousScreenTimeSeconds = null,
			)
		}
		val previousTimeSeconds = if (snapshot.currentScreen != null && snapshot.currentScreenEnteredAtMs != null) {
			((nowMs - snapshot.currentScreenEnteredAtMs) / 1000L).coerceAtLeast(0L)
		} else {
			null
		}
		val next = ScreenSnapshot(
			currentScreen = normalized,
			previousScreen = snapshot.currentScreen,
			currentScreenEnteredAtMs = nowMs,
		)
		return ScreenTransition(
			snapshot = next,
			previousScreen = snapshot.currentScreen,
			previousScreenTimeSeconds = previousTimeSeconds,
		)
	}
}
