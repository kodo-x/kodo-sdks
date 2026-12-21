package co.kodo.sdk

import co.kodo.sdk.internal.SessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionStateTest {

	@Test
	fun disabledSessionAlwaysReturnsNullAndStaysDisabled() {
		val state = SessionState.initial(enabled = false, nowMs = 1_000L) { "sess-1" }
		assertNull(state.currentSessionIdOrNull())
		val touched = state.touch(nowMs = 999_999L, timeoutMs = 1_000L) { "sess-2" }
		assertEquals(SessionState.Disabled, touched)
		assertEquals(SessionState.Disabled, touched.reset(nowMs = 1_000_000L) { "sess-3" })
	}

	@Test
	fun activeSessionKeepsIdWithinTimeoutAndRotatesAfterTimeout() {
		var counter = 0
		val generator = { "sess-${++counter}" }

		var state = SessionState.initial(enabled = true, nowMs = 10_000L, nextSessionId = generator)
		assertEquals("sess-1", state.currentSessionIdOrNull())

		state = state.touch(nowMs = 309_999L, timeoutMs = 300_000L, nextSessionId = generator)
		assertEquals("sess-1", state.currentSessionIdOrNull())

		state = state.touch(nowMs = 609_999L, timeoutMs = 300_000L, nextSessionId = generator)
		assertEquals("sess-2", state.currentSessionIdOrNull())

		state = state.reset(nowMs = 610_000L, nextSessionId = generator)
		assertEquals("sess-3", state.currentSessionIdOrNull())
	}
}
