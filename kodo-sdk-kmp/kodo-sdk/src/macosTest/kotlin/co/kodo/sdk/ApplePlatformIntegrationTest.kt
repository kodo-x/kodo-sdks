package co.kodo.sdk

import co.kodo.sdk.internal.AppleClock
import co.kodo.sdk.internal.AppleStorage
import co.kodo.sdk.internal.AppleUuidGenerator
import co.kodo.sdk.internal.KodoJson
import co.kodo.sdk.internal.MacosDeviceInfoProvider
import co.kodo.sdk.internal.PlatformBindings
import co.kodo.sdk.internal.SDK_NAME
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ApplePlatformIntegrationTest {

	private val suiteName = "co.kodo.sdk.test.${NSUUID().UUIDString}"

	@AfterTest
	fun tearDown() {
		NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suiteName)
	}

	@Test
	fun applePrimitivesAndStoragePersistQueueAcrossClientRestarts() = runTest {
		val clock = AppleClock()
		val uuidGen = AppleUuidGenerator()
		assertTrue(clock.nowEpochMs() > 1_700_000_000_000L)
		val u1 = uuidGen.randomUuid()
		val u2 = uuidGen.randomUuid()
		assertNotEquals(u1, u2)
		assertTrue(u1.length >= 32)

		val storage = AppleStorage(suiteName = suiteName)
		storage.putString("probe", "value-1")
		assertEquals("value-1", storage.getString("probe"))
		storage.remove("probe")
		assertNull(storage.getString("probe"))

		val offlineHarness = TestHarness(networkMonitor = FakeNetworkMonitor(connected = false))
		val bindings1 = PlatformBindings(
			storage = AppleStorage(suiteName = suiteName),
			transport = offlineHarness.transport,
			clock = clock,
			uuidGenerator = uuidGen,
			deviceInfoProvider = MacosDeviceInfoProvider(),
			networkMonitor = offlineHarness.networkMonitor,
			lifecycleMonitor = offlineHarness.lifecycleMonitor,
		)
		val client1 = KodoClient(
			apiKey = "wk-apple-test",
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
			bindings = bindings1,
			parentScope = backgroundScope,
		)
		val persistedAnon = client1.getAnonymousId()
		client1.setUserId("apple-user-1")
		client1.track("apple_offline_event")
		assertEquals(FlushSkipReason.OFFLINE, client1.flush().skippedReason)
		client1.shutdown()

		val onlineHarness = TestHarness(networkMonitor = FakeNetworkMonitor(connected = true))
		val bindings2 = PlatformBindings(
			storage = AppleStorage(suiteName = suiteName),
			transport = onlineHarness.transport,
			clock = clock,
			uuidGenerator = uuidGen,
			deviceInfoProvider = MacosDeviceInfoProvider(),
			networkMonitor = onlineHarness.networkMonitor,
			lifecycleMonitor = onlineHarness.lifecycleMonitor,
		)
		val client2 = KodoClient(
			apiKey = "wk-apple-test",
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
			bindings = bindings2,
			parentScope = backgroundScope,
		)
		assertEquals(persistedAnon, client2.getAnonymousId())
		assertEquals("apple-user-1", client2.getUserId())

		val flushed = client2.flush()
		assertEquals(1, flushed.deliveredCount)
		val wireEvent = KodoJson.parseToJsonElement(onlineHarness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("apple_offline_event", wireEvent["name"]!!.jsonPrimitive.content)
		assertEquals("macos", wireEvent["deviceData"]!!.jsonObject["platform"]!!.jsonPrimitive.content)
		client2.shutdown()
	}

	@Test
	fun createFactoryInitializesWithCustomUserDefaultsSuiteAndExposesPlainDeviceData() = runTest {
		val defaultContext = KodoPlatformContext()
		assertNull(defaultContext.userDefaultsSuiteName)

		val client1 = KodoClient.create(
			apiKey = "wk-apple-factory",
			platformContext = KodoPlatformContext(userDefaultsSuiteName = suiteName),
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
		)
		val anonId = client1.getAnonymousId()
		val deviceData = client1.getDeviceData()
		assertEquals("macos", deviceData["platform"])
		assertEquals(SDK_NAME, deviceData["sdkName"])
		assertEquals(KodoResult.Accepted, client1.setUserId("factory-user"))
		client1.shutdown()

		val client2 = KodoClient.create(
			apiKey = "wk-apple-factory",
			platformContext = KodoPlatformContext(userDefaultsSuiteName = suiteName),
			config = KodoConfig(autoCapture = emptySet(), flushIntervalMs = 0L),
		)
		assertEquals(anonId, client2.getAnonymousId())
		assertEquals("factory-user", client2.getUserId())
		client2.shutdown()
	}
}
