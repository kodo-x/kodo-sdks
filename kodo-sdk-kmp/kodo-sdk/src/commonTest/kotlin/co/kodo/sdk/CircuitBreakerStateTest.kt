package co.kodo.sdk

import co.kodo.sdk.internal.CircuitBreakerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CircuitBreakerStateTest {

	@Test
	fun staysClosedUntilFailureThresholdIsReached() {
		var state: CircuitBreakerState = CircuitBreakerState.Closed()
		state = state.onRetryableFailure(nowMs = 1_000L, maxConsecutiveFailures = 3, cooldownMs = 10_000L)
		assertEquals(CircuitBreakerState.Closed(consecutiveFailures = 1), state)
		assertFalse(state.isOpenAt(1_000L))

		state = state.onRetryableFailure(nowMs = 2_000L, maxConsecutiveFailures = 3, cooldownMs = 10_000L)
		assertEquals(CircuitBreakerState.Closed(consecutiveFailures = 2), state)
		assertFalse(state.isOpenAt(2_000L))

		state = state.onRetryableFailure(nowMs = 3_000L, maxConsecutiveFailures = 3, cooldownMs = 10_000L)
		val open = assertIs<CircuitBreakerState.Open>(state)
		assertEquals(13_000L, open.openUntilEpochMs)
		assertTrue(open.isOpenAt(3_000L))
		assertTrue(open.isOpenAt(12_999L))
		assertFalse(open.isOpenAt(13_000L))
	}

	@Test
	fun successResetsConsecutiveFailuresAndClosesCircuit() {
		val open = CircuitBreakerState.Open(openUntilEpochMs = 50_000L)
		val closed = open.onSuccess()
		assertEquals(CircuitBreakerState.Closed(consecutiveFailures = 0), closed)
		assertFalse(closed.isOpenAt(10_000L))
	}

	@Test
	fun failureAfterCooldownExtendsOpenWindow() {
		val open = CircuitBreakerState.Open(openUntilEpochMs = 10_000L)
		val stillOpenBeforeExpiry = open.onRetryableFailure(nowMs = 9_000L, maxConsecutiveFailures = 3, cooldownMs = 5_000L)
		assertEquals(CircuitBreakerState.Open(openUntilEpochMs = 10_000L), stillOpenBeforeExpiry)

		val reopened = open.onRetryableFailure(nowMs = 10_000L, maxConsecutiveFailures = 3, cooldownMs = 5_000L)
		assertEquals(CircuitBreakerState.Open(openUntilEpochMs = 15_000L), reopened)
	}
}
