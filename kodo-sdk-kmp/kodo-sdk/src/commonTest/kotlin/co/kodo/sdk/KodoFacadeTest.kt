package co.kodo.sdk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class KodoFacadeTest {

	@AfterTest
	fun tearDown() {
		Kodo.shutdown()
	}

	@Test
	fun returnsNotInitializedWhenUsedBeforeInitialize() = runTest {
		Kodo.shutdown()
		assertFalse(Kodo.isInitialized())
		assertNull(Kodo.getAnonymousId())
		assertNull(Kodo.getUserId())

		val trackResult = assertIs<KodoResult.Dropped>(Kodo.track("before_init"))
		assertEquals(DropReason.NOT_INITIALIZED, trackResult.reason)

		val identifyResult = assertIs<KodoResult.Dropped>(Kodo.identify(userId = "u1"))
		assertEquals(DropReason.NOT_INITIALIZED, identifyResult.reason)

		val flushResult = Kodo.flush()
		assertEquals(FlushSkipReason.NOT_INITIALIZED, flushResult.skippedReason)
	}

	@Test
	fun reInitializingShutsDownPreviousClientCleanly() = runTest {
		val firstHarness = TestHarness()
		val firstClient = KodoClient(
			apiKey = "wk-first",
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
			bindings = firstHarness.toBindings(),
			parentScope = backgroundScope,
		)
		Kodo.initializeWithClient(firstClient)
		assertTrue(Kodo.isInitialized())
		assertEquals(KodoResult.Accepted, Kodo.track("first_ev"))

		val secondHarness = TestHarness()
		val secondClient = KodoClient(
			apiKey = "wk-second",
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
			bindings = secondHarness.toBindings(),
			parentScope = backgroundScope,
		)
		Kodo.initializeWithClient(secondClient)

		assertTrue(firstHarness.lifecycleMonitor.stopped)
		assertTrue(firstHarness.networkMonitor.stopped)
		val droppedOnOld = assertIs<KodoResult.Dropped>(firstClient.track("after_replaced"))
		assertEquals(DropReason.SHUT_DOWN, droppedOnOld.reason)

		assertEquals(KodoResult.Accepted, Kodo.track("second_ev"))
		val flush = Kodo.flush()
		assertEquals(1, flush.deliveredCount)
		assertEquals(1, secondHarness.transport.requests.size)
	}

	@Test
	fun flushAndShutdownHandlesUninitializedInitializedAndInvalidTimeout() = runTest {
		Kodo.shutdown()
		assertFailsWith<IllegalArgumentException> { Kodo.flushAndShutdown(timeoutMs = 0L) }
		assertFailsWith<IllegalArgumentException> { Kodo.flushAndShutdown(timeoutMs = -1L) }

		val uninitialized = Kodo.flushAndShutdown()
		assertEquals(FlushSkipReason.NOT_INITIALIZED, uninitialized.skippedReason)
		assertEquals(0, uninitialized.deliveredCount)

		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-facade",
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		Kodo.initializeWithClient(client)
		assertEquals(KodoResult.Accepted, Kodo.track("facade_event"))

		val result = Kodo.flushAndShutdown()
		assertEquals(1, result.deliveredCount)
		assertEquals(0, result.remainingCount)
		assertNull(result.skippedReason)
		assertFalse(Kodo.isInitialized())
		assertNull(Kodo.clientOrNull())
		assertTrue(harness.transport.closed)
		assertEquals(DropReason.SHUT_DOWN, assertIs<KodoResult.Dropped>(client.track("after_facade_shutdown")).reason)

		val secondCall = Kodo.flushAndShutdown()
		assertEquals(FlushSkipReason.NOT_INITIALIZED, secondCall.skippedReason)
	}
}
