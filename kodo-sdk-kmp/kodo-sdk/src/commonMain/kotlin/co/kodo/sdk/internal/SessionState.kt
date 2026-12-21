package co.kodo.sdk.internal

internal sealed interface SessionState {
	data object Disabled : SessionState

	data class Active(
		val sessionId: String,
		val startedAtEpochMs: Long,
		val lastActivityAtMs: Long,
	) : SessionState

	fun currentSessionIdOrNull(): String? = when (this) {
		is Disabled -> null
		is Active -> sessionId
	}

	fun isExpiredAt(
		nowMs: Long,
		timeoutMs: Long,
	): Boolean = when (this) {
		is Disabled -> false
		is Active -> timeoutMs > 0L && (nowMs - lastActivityAtMs) >= timeoutMs
	}

	fun sessionDurationSecondsAt(nowMs: Long): Long? = when (this) {
		is Disabled -> null
		is Active -> ((nowMs - startedAtEpochMs) / 1000L).coerceAtLeast(0L)
	}

	fun touch(
		nowMs: Long,
		timeoutMs: Long,
		nextSessionId: () -> String,
	): SessionState = when (this) {
		is Disabled -> Disabled
		is Active -> {
			if (isExpiredAt(nowMs, timeoutMs)) {
				Active(sessionId = nextSessionId(), startedAtEpochMs = nowMs, lastActivityAtMs = nowMs)
			} else {
				copy(lastActivityAtMs = nowMs)
			}
		}
	}

	fun rotateIfExpired(
		nowMs: Long,
		timeoutMs: Long,
		nextSessionId: () -> String,
	): SessionState = when (this) {
		is Disabled -> Disabled
		is Active -> {
			if (isExpiredAt(nowMs, timeoutMs)) {
				Active(sessionId = nextSessionId(), startedAtEpochMs = nowMs, lastActivityAtMs = nowMs)
			} else {
				this
			}
		}
	}

	fun reset(
		nowMs: Long,
		nextSessionId: () -> String,
	): SessionState = when (this) {
		is Disabled -> Disabled
		is Active -> Active(sessionId = nextSessionId(), startedAtEpochMs = nowMs, lastActivityAtMs = nowMs)
	}

	companion object {
		fun initial(
			enabled: Boolean,
			nowMs: Long,
			nextSessionId: () -> String,
		): SessionState = if (enabled) {
			Active(sessionId = nextSessionId(), startedAtEpochMs = nowMs, lastActivityAtMs = nowMs)
		} else {
			Disabled
		}
	}
}
