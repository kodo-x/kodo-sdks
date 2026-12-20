package co.kodo.sdk.internal

internal sealed interface CircuitBreakerState {
	data class Closed(
		val consecutiveFailures: Int = 0,
	) : CircuitBreakerState

	data class Open(
		val openUntilEpochMs: Long,
	) : CircuitBreakerState

	fun isOpenAt(nowMs: Long): Boolean = when (this) {
		is Closed -> false
		is Open -> nowMs < openUntilEpochMs
	}

	fun onSuccess(): CircuitBreakerState = Closed(consecutiveFailures = 0)

	fun onRetryableFailure(
		nowMs: Long,
		maxConsecutiveFailures: Int,
		cooldownMs: Long,
	): CircuitBreakerState = when (this) {
		is Closed -> {
			val nextFailures = consecutiveFailures + 1
			if (nextFailures >= maxConsecutiveFailures) {
				Open(openUntilEpochMs = nowMs + cooldownMs)
			} else {
				Closed(consecutiveFailures = nextFailures)
			}
		}
		is Open -> {
			if (nowMs >= openUntilEpochMs) {
				Open(openUntilEpochMs = nowMs + cooldownMs)
			} else {
				this
			}
		}
	}
}
