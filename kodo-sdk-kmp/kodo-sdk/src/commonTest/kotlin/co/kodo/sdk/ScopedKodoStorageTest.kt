package co.kodo.sdk

import co.kodo.sdk.internal.KodoJson
import co.kodo.sdk.internal.ScopedKodoStorage
import co.kodo.sdk.internal.sha256Hex
import co.kodo.sdk.internal.storageScopePrefix
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScopedKodoStorageTest {

	private val baseConfig = KodoConfig(flushIntervalMs = 0L, autoCapture = emptySet())

	@Test
	fun sha256HexMatchesStandardTestVectors() {
		assertEquals(
			"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
			sha256Hex(""),
		)
		assertEquals(
			"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
			sha256Hex("abc"),
		)
		assertEquals(
			"248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
			sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
		)
		assertEquals(
			"cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1",
			sha256Hex("abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu"),
		)
	}

	@Test
	fun scopedStoragePrefixesAllOperations() {
		val backing = FakeStorage()
		val scoped = ScopedKodoStorage(backing, "abcd1234.")
		scoped.putString("user_id", "u-1")
		assertEquals("u-1", scoped.getString("user_id"))
		assertEquals("u-1", backing.getString("abcd1234.user_id"))
		assertNull(backing.getString("user_id"))
		scoped.remove("user_id")
		assertNull(scoped.getString("user_id"))
		assertNull(backing.getString("abcd1234.user_id"))
	}

	@Test
	fun clientsWithDifferentApiKeysOnSharedStorageStayIsolated() = runTest {
		val sharedStorage = FakeStorage()
		val uuidGen = FakeUuidGenerator()
		val harnessA = TestHarness(
			storage = sharedStorage,
			uuidGenerator = uuidGen,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val clientA = KodoClient("wk-workspace-a", baseConfig, harnessA.toBindings(), backgroundScope)
		val anonA = clientA.getAnonymousId()
		clientA.setUserId("user-a")
		clientA.setExternalId("ext-a")
		clientA.track("event_workspace_a")

		val harnessB = TestHarness(
			storage = sharedStorage,
			uuidGenerator = uuidGen,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val clientB = KodoClient("wk-workspace-b", baseConfig, harnessB.toBindings(), backgroundScope)
		val anonB = clientB.getAnonymousId()
		assertNotEquals(anonA, anonB)
		assertNull(clientB.getUserId())
		assertNull(clientB.getExternalId())
		clientB.setUserId("user-b")
		clientB.track("event_workspace_b")

		harnessA.networkMonitor.connected = true
		harnessB.networkMonitor.connected = true
		val flushA = clientA.flush()
		val flushB = clientB.flush()

		assertEquals(1, flushA.deliveredCount)
		assertEquals(1, flushB.deliveredCount)
		val eventA = KodoJson.parseToJsonElement(harnessA.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		val eventB = KodoJson.parseToJsonElement(harnessB.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("event_workspace_a", eventA["name"]!!.jsonPrimitive.content)
		assertEquals("user-a", eventA["userId"]!!.jsonPrimitive.content)
		assertEquals("event_workspace_b", eventB["name"]!!.jsonPrimitive.content)
		assertEquals("user-b", eventB["userId"]!!.jsonPrimitive.content)

		clientA.shutdown()
		clientB.shutdown()
	}

	@Test
	fun clientsWithDifferentEndpointsOnSharedStorageStayIsolated() = runTest {
		val sharedStorage = FakeStorage()
		val uuidGen = FakeUuidGenerator()
		val auHarness = TestHarness(
			storage = sharedStorage,
			uuidGenerator = uuidGen,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val auClient = KodoClient(
			apiKey = "wk-shared-key",
			config = baseConfig.copy(region = KodoRegion.AU),
			bindings = auHarness.toBindings(),
			parentScope = backgroundScope,
		)
		val auAnon = auClient.getAnonymousId()
		auClient.setUserId("user-au")
		auClient.track("au_event")

		val usHarness = TestHarness(
			storage = sharedStorage,
			uuidGenerator = uuidGen,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val usClient = KodoClient(
			apiKey = "wk-shared-key",
			config = baseConfig.copy(region = KodoRegion.US),
			bindings = usHarness.toBindings(),
			parentScope = backgroundScope,
		)
		assertNotEquals(auAnon, usClient.getAnonymousId())
		assertNull(usClient.getUserId())
		usClient.setUserId("user-us")
		usClient.track("us_event")

		auHarness.networkMonitor.connected = true
		usHarness.networkMonitor.connected = true
		assertEquals(1, auClient.flush().deliveredCount)
		assertEquals(1, usClient.flush().deliveredCount)

		val auEvent = KodoJson.parseToJsonElement(auHarness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		val usEvent = KodoJson.parseToJsonElement(usHarness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("au_event", auEvent["name"]!!.jsonPrimitive.content)
		assertEquals("user-au", auEvent["userId"]!!.jsonPrimitive.content)
		assertEquals("us_event", usEvent["name"]!!.jsonPrimitive.content)
		assertEquals("user-us", usEvent["userId"]!!.jsonPrimitive.content)

		auClient.shutdown()
		usClient.shutdown()
	}

	@Test
	fun reinitializingWithSameApiKeyAndEndpointReloadsPersistedIdentityAndQueue() = runTest {
		val sharedStorage = FakeStorage()
		val config = baseConfig.copy(endpoint = "https://custom.example.com/")
		val harness1 = TestHarness(storage = sharedStorage, networkMonitor = FakeNetworkMonitor(connected = false))
		val client1 = KodoClient("wk-reload", config, harness1.toBindings(), backgroundScope)
		val originalAnon = client1.getAnonymousId()
		client1.setUserId("persisted-user")
		client1.setExternalId("persisted-ext")
		client1.track("persisted_event")
		client1.shutdown()

		val harness2 = TestHarness(storage = sharedStorage, networkMonitor = FakeNetworkMonitor(connected = true))
		val client2 = KodoClient(
			apiKey = "  wk-reload  ",
			config = baseConfig.copy(endpoint = "https://custom.example.com"),
			bindings = harness2.toBindings(),
			parentScope = backgroundScope,
		)
		assertEquals(originalAnon, client2.getAnonymousId())
		assertEquals("persisted-user", client2.getUserId())
		assertEquals("persisted-ext", client2.getExternalId())

		val flush = client2.flush()
		assertEquals(1, flush.deliveredCount)
		assertEquals(0, flush.remainingCount)
		val event = KodoJson.parseToJsonElement(harness2.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("persisted_event", event["name"]!!.jsonPrimitive.content)
		assertEquals("persisted-user", event["userId"]!!.jsonPrimitive.content)
		assertEquals("persisted-ext", event["externalId"]!!.jsonPrimitive.content)
		assertEquals(
			storageScopePrefix("wk-reload", "https://custom.example.com"),
			storageScopePrefix("wk-reload", config.resolvedEndpoint()),
		)
		client2.shutdown()
	}

	@Test
	fun stableStorageNamespacePreservesIdentityAndQueueAcrossApiKeyRotationAndEndpointChange() = runTest {
		val sharedStorage = FakeStorage()
		val harness1 = TestHarness(storage = sharedStorage, networkMonitor = FakeNetworkMonitor(connected = false))
		val client1 = KodoClient(
			apiKey = "wk-old-key",
			config = baseConfig.copy(
				region = KodoRegion.AU,
				storageNamespace = "  prod-mobile  ",
			),
			bindings = harness1.toBindings(),
			parentScope = backgroundScope,
		)
		val originalAnon = client1.getAnonymousId()
		client1.setUserId("rotated-user")
		client1.setExternalId("rotated-ext")
		client1.track("pre_rotation_event")
		client1.shutdown()

		val harness2 = TestHarness(storage = sharedStorage, networkMonitor = FakeNetworkMonitor(connected = true))
		val client2 = KodoClient(
			apiKey = "wk-new-rotated-key",
			config = baseConfig.copy(
				region = KodoRegion.US,
				endpoint = "https://rotated.example.com",
				storageNamespace = "prod-mobile",
			),
			bindings = harness2.toBindings(),
			parentScope = backgroundScope,
		)
		assertEquals(originalAnon, client2.getAnonymousId())
		assertEquals("rotated-user", client2.getUserId())
		assertEquals("rotated-ext", client2.getExternalId())

		val flush = client2.flush()
		assertEquals(1, flush.deliveredCount)
		assertEquals(0, flush.remainingCount)
		val req = harness2.transport.requests.single()
		assertTrue(req.url.startsWith("https://rotated.example.com/event/ingest/batch"))
		assertEquals("Bearer wk-new-rotated-key", req.headers["Authorization"])
		val event = KodoJson.parseToJsonElement(req.body).jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("pre_rotation_event", event["name"]!!.jsonPrimitive.content)
		assertEquals(originalAnon, event["anonymousId"]!!.jsonPrimitive.content)
		assertEquals("rotated-user", event["userId"]!!.jsonPrimitive.content)
		assertEquals("rotated-ext", event["externalId"]!!.jsonPrimitive.content)
		client2.shutdown()
	}

	@Test
	fun differentStorageNamespacesStayIsolatedEvenWithSameApiKeyAndEndpoint() = runTest {
		val sharedStorage = FakeStorage()
		val uuidGen = FakeUuidGenerator()
		val harnessA = TestHarness(
			storage = sharedStorage,
			uuidGenerator = uuidGen,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val clientA = KodoClient(
			apiKey = "wk-same-key",
			config = baseConfig.copy(storageNamespace = "namespace-a"),
			bindings = harnessA.toBindings(),
			parentScope = backgroundScope,
		)
		val anonA = clientA.getAnonymousId()
		clientA.setUserId("user-ns-a")
		clientA.setExternalId("ext-ns-a")
		clientA.track("event_ns_a")

		val harnessB = TestHarness(
			storage = sharedStorage,
			uuidGenerator = uuidGen,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val clientB = KodoClient(
			apiKey = "wk-same-key",
			config = baseConfig.copy(storageNamespace = "namespace-b"),
			bindings = harnessB.toBindings(),
			parentScope = backgroundScope,
		)
		assertNotEquals(anonA, clientB.getAnonymousId())
		assertNull(clientB.getUserId())
		assertNull(clientB.getExternalId())
		clientB.setUserId("user-ns-b")
		clientB.track("event_ns_b")

		harnessA.networkMonitor.connected = true
		harnessB.networkMonitor.connected = true
		assertEquals(1, clientA.flush().deliveredCount)
		assertEquals(1, clientB.flush().deliveredCount)

		val eventA = KodoJson.parseToJsonElement(harnessA.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		val eventB = KodoJson.parseToJsonElement(harnessB.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("event_ns_a", eventA["name"]!!.jsonPrimitive.content)
		assertEquals("user-ns-a", eventA["userId"]!!.jsonPrimitive.content)
		assertEquals("event_ns_b", eventB["name"]!!.jsonPrimitive.content)
		assertEquals("user-ns-b", eventB["userId"]!!.jsonPrimitive.content)

		clientA.shutdown()
		clientB.shutdown()
	}

	@Test
	fun explicitStorageNamespacePrefixCannotCollideWithDefaultPrefix() {
		val defaultPrefix = storageScopePrefix("wk-1", "https://integration.api.kodo.co")
		val matchingPayloadNamespace = storageScopePrefix(
			normalizedApiKey = "wk-1",
			resolvedEndpoint = "https://integration.api.kodo.co",
			storageNamespace = "wk-1\u0000https://integration.api.kodo.co",
		)
		assertTrue(matchingPayloadNamespace.startsWith("ns_"))
		assertNotEquals(defaultPrefix, matchingPayloadNamespace)
		assertEquals(
			storageScopePrefix("wk-a", "https://a.example.com", "shared-ns"),
			storageScopePrefix("wk-b", "https://b.example.com", "  shared-ns  "),
		)
	}

	@Test
	fun validatesStorageNamespaceRejectingBlankControlCharactersAndExcessiveLength() {
		for (badNamespace in listOf(
			"",
			"   ",
			"\t",
			"ns\nline",
			"ns\r\nline",
			"ns\u0000null",
			"a".repeat(KodoConfig.MAX_STORAGE_NAMESPACE_LENGTH + 1),
		)) {
			assertFailsWith<IllegalArgumentException> {
				KodoConfig(storageNamespace = badNamespace)
			}
		}

		val maxLenNamespace = "a".repeat(KodoConfig.MAX_STORAGE_NAMESPACE_LENGTH)
		assertEquals(maxLenNamespace, KodoConfig(storageNamespace = maxLenNamespace).storageNamespace)
	}
}
