package co.kodo.sdk

import co.kodo.sdk.internal.HttpResponse
import co.kodo.sdk.internal.IdentityStore
import co.kodo.sdk.internal.IngestValidator
import co.kodo.sdk.internal.KodoJson
import co.kodo.sdk.internal.PersistentEventQueue
import co.kodo.sdk.internal.ScopedKodoStorage
import co.kodo.sdk.internal.storageScopePrefix
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class KodoClientTest {

	private val baseConfig = KodoConfig(flushIntervalMs = 0L, autoCapture = emptySet())

	@Test
	fun rejectsBlankControlCharAndWhitespaceApiKeys() = runTest {
		val harness = TestHarness()
		for (badKey in listOf("", "   ", "wk\r\nX-Injected: 1", "wk\n1", "wk 1", "wk\t1")) {
			assertFailsWith<IllegalArgumentException> {
				KodoClient(badKey, baseConfig, harness.toBindings(), backgroundScope)
			}
		}
	}

	@Test
	fun validatesConfigBoundsEndpointsPathOverridesAndAnonymousIdOverride() {
		assertFailsWith<IllegalArgumentException> { KodoConfig(flushBatchSize = 0) }
		assertFailsWith<IllegalArgumentException> { KodoConfig(flushBatchSize = KodoConfig.MAX_BATCH_SIZE + 1) }
		assertFailsWith<IllegalArgumentException> { KodoConfig(flushIntervalMs = -1L) }
		assertFailsWith<IllegalArgumentException> { KodoConfig(maxQueueSize = 0) }
		assertFailsWith<IllegalArgumentException> { KodoConfig(sessionTimeoutMs = -1L) }
		assertFailsWith<IllegalArgumentException> { KodoConfig(maxConsecutiveFailures = 0) }
		assertFailsWith<IllegalArgumentException> { KodoConfig(circuitBreakerCooldownMs = -1L) }

		for (badEndpoint in listOf(
			"",
			"   ",
			"ftp://example.com",
			"https://",
			"https:///path",
			"https://example.com?query=1",
			"https://example.com#frag",
			"https://example.com\r\nEvil: 1",
			"https://bad host.com",
		)) {
			assertFailsWith<IllegalArgumentException> { KodoConfig(endpoint = badEndpoint) }
		}

		for (badOverride in listOf(
			"ftp://evil.com/path",
			"javascript://alert(1)",
			"https://",
			"/path#fragment",
			"/path\nEvil: 1",
		)) {
			assertFailsWith<IllegalArgumentException> {
				KodoConfig(pathOverrides = mapOf(KodoConfig.ROUTE_PROFILE to badOverride))
			}
		}

		for (badAnon in listOf("", "   ", "null", "undefined", "anon", "bad id", "bad\nid", "bad\\id")) {
			assertFailsWith<IllegalArgumentException> { KodoConfig(anonymousIdOverride = badAnon) }
		}

		val validUpperScheme = KodoConfig(
			endpoint = "HTTPS://analytics.example.com/",
			pathOverrides = mapOf(KodoConfig.ROUTE_PROFILE to "HTTPS://profiles.example.com/v1"),
			anonymousIdOverride = "custom-anon@1",
		)
		assertEquals("HTTPS://analytics.example.com", validUpperScheme.resolvedEndpoint())
	}

	@Test
	fun tracksEventsWithDefaultPropertiesPrecedenceAndNeverLogsApiKeyOrUrlQuery() = runTest {
		val logger = RecordingLogger()
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "secret-api-key-999",
			config = baseConfig.copy(
				defaultTrackingProperties = mapOf("app" to "myapp", "tier" to "free"),
				debugMode = true,
				logger = logger,
			),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		val res = client.track(
			event = "ticket_purchased",
			properties = mapOf("tier" to "vip", "quantity" to 2),
		)
		assertEquals(KodoResult.Accepted, res)

		client.updateDefaultTrackingProperties(mapOf("app" to "myapp-v2"))
		assertEquals(KodoResult.Accepted, client.track("ticket_viewed"))

		val flush = client.flush()
		assertEquals(2, flush.deliveredCount)
		assertEquals(0, flush.remainingCount)

		val req = harness.transport.requests.single()
		assertEquals("https://integration.api.kodo.co/event/ingest/batch?locationEnrichment=true", req.url)
		assertEquals("Bearer secret-api-key-999", req.headers["Authorization"])
		assertEquals("application/json", req.headers["Content-Type"])

		val events = KodoJson.parseToJsonElement(req.body).jsonObject["events"]!!.jsonArray
		assertEquals(2, events.size)
		val firstProps = events[0].jsonObject["properties"]!!.jsonObject
		assertEquals("myapp", firstProps["app"]!!.jsonPrimitive.content)
		assertEquals("vip", firstProps["tier"]!!.jsonPrimitive.content)
		assertEquals("2", firstProps["quantity"]!!.jsonPrimitive.content)

		val secondProps = events[1].jsonObject["properties"]!!.jsonObject
		assertEquals("myapp-v2", secondProps["app"]!!.jsonPrimitive.content)
		assertFalse("tier" in secondProps)

		assertTrue(logger.messages.none { "secret-api-key-999" in it || "Authorization" in it })
		assertTrue(logger.messages.none { "locationEnrichment=" in it })
		assertEquals("test", client.getDeviceData()["platform"])
		client.shutdown()
		assertTrue(harness.transport.closed)
	}

	@Test
	fun persistsQueuedEventsOfflineAndDeliversAfterRestart() = runTest {
		val storage = FakeStorage()
		val harness1 = TestHarness(
			storage = storage,
			networkMonitor = FakeNetworkMonitor(connected = false),
		)
		val client1 = KodoClient("wk-1", baseConfig, harness1.toBindings(), backgroundScope)
		val anonBefore = client1.getAnonymousId()
		client1.setUserId("attendee@example.com")
		client1.track("offline_event_1")
		client1.track("offline_event_2")
		val offlineFlush = client1.flush()
		assertEquals(FlushSkipReason.OFFLINE, offlineFlush.skippedReason)
		assertEquals(2, offlineFlush.remainingCount)
		assertTrue(harness1.transport.requests.isEmpty())
		client1.shutdown()

		val harness2 = TestHarness(
			storage = storage,
			networkMonitor = FakeNetworkMonitor(connected = true),
		)
		val client2 = KodoClient("wk-1", baseConfig, harness2.toBindings(), backgroundScope)
		assertEquals(anonBefore, client2.getAnonymousId())
		assertEquals("attendee@example.com", client2.getUserId())

		val onlineFlush = client2.flush()
		assertEquals(2, onlineFlush.deliveredCount)
		assertEquals(0, onlineFlush.remainingCount)
		val events = KodoJson.parseToJsonElement(harness2.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray
		assertEquals(listOf("offline_event_1", "offline_event_2"), events.map { it.jsonObject["name"]!!.jsonPrimitive.content })
		client2.shutdown()
	}

	@Test
	fun recoversGracefullyFromCorruptPersistedQueueJson() = runTest {
		val storage = FakeStorage()
		val scoped = ScopedKodoStorage(storage, storageScopePrefix("wk-1", baseConfig.resolvedEndpoint()))
		scoped.putString(PersistentEventQueue.KEY_EVENT_QUEUE, "{not valid json!!!")
		val harness = TestHarness(storage = storage)
		val client = KodoClient("wk-1", baseConfig, harness.toBindings(), backgroundScope)
		assertNull(scoped.getString(PersistentEventQueue.KEY_EVENT_QUEUE))
		assertEquals(KodoResult.Accepted, client.track("after_corrupt"))
		val flush = client.flush()
		assertEquals(1, flush.deliveredCount)
		client.shutdown()
	}

	@Test
	fun splitsContiguousBatchesByLocationEnrichmentAndEnforcesMaxQueueSize() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(flushBatchSize = 10, maxQueueSize = 4),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		client.track("ev0", options = TrackOptions(locationEnrichment = true))
		client.track("ev1", options = TrackOptions(locationEnrichment = true))
		client.track("ev2", options = TrackOptions(locationEnrichment = false))
		client.track("ev3", options = TrackOptions(locationEnrichment = false))
		client.track("ev4", options = TrackOptions(locationEnrichment = true))

		val flush = client.flush()
		assertEquals(4, flush.deliveredCount)
		assertEquals(3, harness.transport.requests.size)

		assertTrue(harness.transport.requests[0].url.endsWith("locationEnrichment=true"))
		assertEquals(
			listOf("ev1"),
			KodoJson.parseToJsonElement(harness.transport.requests[0].body).jsonObject["events"]!!.jsonArray
				.map { it.jsonObject["name"]!!.jsonPrimitive.content },
		)
		assertTrue(harness.transport.requests[1].url.endsWith("locationEnrichment=false"))
		assertEquals(
			listOf("ev2", "ev3"),
			KodoJson.parseToJsonElement(harness.transport.requests[1].body).jsonObject["events"]!!.jsonArray
				.map { it.jsonObject["name"]!!.jsonPrimitive.content },
		)
		assertTrue(harness.transport.requests[2].url.endsWith("locationEnrichment=true"))
		assertEquals(
			listOf("ev4"),
			KodoJson.parseToJsonElement(harness.transport.requests[2].body).jsonObject["events"]!!.jsonArray
				.map { it.jsonObject["name"]!!.jsonPrimitive.content },
		)
		client.shutdown()
	}

	@Test
	fun drops400PoisonBatchAndDeliversSubsequentValidBatch() = runTest {
		val harness = TestHarness(networkMonitor = FakeNetworkMonitor(connected = false))
		harness.transport.setHandler { req ->
			if ("\"bad_" in req.body) HttpResponse(400, "bad payload") else HttpResponse(204)
		}

		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(flushBatchSize = 2),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		val results = client.trackBatch(
			listOf(
				TrackEvent("bad_1"),
				TrackEvent("bad_2"),
				TrackEvent("good_1"),
			),
		)
		assertEquals(listOf(KodoResult.Accepted, KodoResult.Accepted, KodoResult.Accepted), results)
		runCurrent()

		harness.networkMonitor.connected = true
		val flush = client.flush()
		assertEquals(1, flush.deliveredCount)
		assertEquals(2, flush.droppedCount)
		assertEquals(0, flush.remainingCount)
		assertNull(flush.skippedReason)

		val lastBatchNames = KodoJson.parseToJsonElement(harness.transport.requests.last().body)
			.jsonObject["events"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
		assertEquals(listOf("good_1"), lastBatchNames)
		client.shutdown()
	}

	@Test
	fun bisectsMultiEvent400BatchDroppingOnlyPoisonEventAndDeliveringSiblings() = runTest {
		val harness = TestHarness()
		harness.transport.setHandler { req ->
			if ("\"poison_event\"" in req.body) HttpResponse(400, "poison event rejected") else HttpResponse(204)
		}

		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(flushBatchSize = 10),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		client.trackBatch(
			listOf(
				TrackEvent("good_before"),
				TrackEvent("poison_event"),
				TrackEvent("good_after"),
			),
		)

		val flush = client.flush()
		assertEquals(2, flush.deliveredCount)
		assertEquals(1, flush.droppedCount)
		assertEquals(0, flush.remainingCount)

		val deliveredNames = harness.transport.requests
			.filter { "\"poison_event\"" !in it.body }
			.flatMap { req ->
				KodoJson.parseToJsonElement(req.body).jsonObject["events"]!!.jsonArray
					.map { it.jsonObject["name"]!!.jsonPrimitive.content }
			}
		assertEquals(listOf("good_before", "good_after"), deliveredNames)
		client.shutdown()
	}

	@Test
	fun trackBatchPersistsQueueOnceAndHandlesDuplicateIdempotencyKeysSafely() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(flushBatchSize = 10),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		val putsBefore = harness.storage.putCount
		client.trackBatch(
			listOf(
				TrackEvent("ev_a", options = TrackOptions(idempotencyKey = "dup-key", locationEnrichment = true)),
				TrackEvent("ev_b", options = TrackOptions(idempotencyKey = "dup-key", locationEnrichment = false)),
				TrackEvent("ev_c", options = TrackOptions(idempotencyKey = "dup-key", locationEnrichment = true)),
			),
		)
		assertEquals(1, harness.storage.putCount - putsBefore)

		val flush = client.flush()
		assertEquals(3, flush.deliveredCount)
		assertEquals(0, flush.remainingCount)
		assertEquals(3, harness.transport.requests.size)

		val deliveredNames = harness.transport.requests.map { req ->
			KodoJson.parseToJsonElement(req.body).jsonObject["events"]!!.jsonArray.single()
				.jsonObject["name"]!!.jsonPrimitive.content
		}
		assertEquals(listOf("ev_a", "ev_b", "ev_c"), deliveredNames)
		client.shutdown()
	}

	@Test
	fun retries500And429PreservingFifoOrderAndTripsAndRecoversCircuitBreaker() = runTest {
		val harness = TestHarness()
		val statuses = ArrayDeque(listOf(500, 429, 204))
		harness.transport.setHandler { HttpResponse(statuses.removeFirst()) }

		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(
				flushBatchSize = 10,
				maxConsecutiveFailures = 2,
				circuitBreakerCooldownMs = 60_000L,
			),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		client.track("first")
		client.track("second")

		val f1 = client.flush()
		assertEquals(0, f1.deliveredCount)
		assertEquals(2, f1.remainingCount)
		assertEquals(FlushSkipReason.DELIVERY_FAILED, f1.skippedReason)
		assertEquals("HTTP 500", f1.detail)

		val f2 = client.flush()
		assertEquals(0, f2.deliveredCount)
		assertEquals(2, f2.remainingCount)
		assertEquals(FlushSkipReason.DELIVERY_FAILED, f2.skippedReason)
		assertEquals("HTTP 429", f2.detail)

		val blocked = client.flush()
		assertEquals(FlushSkipReason.CIRCUIT_OPEN, blocked.skippedReason)
		assertEquals(2, harness.transport.requests.size)

		harness.clock.advanceBy(60_000L)
		val recovered = client.flush()
		assertEquals(2, recovered.deliveredCount)
		assertEquals(0, recovered.remainingCount)

		val deliveredNames = KodoJson.parseToJsonElement(harness.transport.requests.last().body)
			.jsonObject["events"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
		assertEquals(listOf("first", "second"), deliveredNames)
		client.shutdown()
	}

	@Test
	fun catchesTransportExceptionsAsRetryableFailuresAndUpdatesCircuitBreaker() = runTest {
		val harness = TestHarness()
		harness.transport.setHandler { throw IllegalStateException("connection reset") }
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(maxConsecutiveFailures = 1, circuitBreakerCooldownMs = 30_000L),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		client.track("net_err_event")

		val flush = client.flush()
		assertEquals(0, flush.deliveredCount)
		assertEquals(1, flush.remainingCount)
		assertEquals(FlushSkipReason.DELIVERY_FAILED, flush.skippedReason)
		assertEquals("connection reset", flush.detail)

		val circuitOpen = client.flush()
		assertEquals(FlushSkipReason.CIRCUIT_OPEN, circuitOpen.skippedReason)
		client.shutdown()
	}

	@Test
	fun rotatesSessionOnTrackAndOnGetSessionIdAfterInactivityTimeout() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(sessionTimeoutMs = 300_000L),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		val initialSession = client.getSessionId()
		client.track("ev1")
		harness.clock.advanceBy(299_999L)
		assertEquals(initialSession, client.getSessionId())
		client.track("ev2")
		assertEquals(initialSession, client.getSessionId())

		harness.clock.advanceBy(300_000L)
		val rotatedOnRead = client.getSessionId()
		assertNotEquals(initialSession, rotatedOnRead)
		client.track("ev3")
		assertEquals(rotatedOnRead, client.getSessionId())

		client.flush()
		val events = KodoJson.parseToJsonElement(harness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray
		assertEquals(initialSession, events[0].jsonObject["sessionId"]!!.jsonPrimitive.content)
		assertEquals(initialSession, events[1].jsonObject["sessionId"]!!.jsonPrimitive.content)
		assertEquals(rotatedOnRead, events[2].jsonObject["sessionId"]!!.jsonPrimitive.content)
		client.shutdown()
	}

	@Test
	fun identifyUpdatesIdentityHandlesOfflinePermanentRetryableAndCircuitOpenFailureModes() = runTest {
		val harness = TestHarness(networkMonitor = FakeNetworkMonitor(connected = false))
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(
				region = KodoRegion.US,
				maxConsecutiveFailures = 1,
				circuitBreakerCooldownMs = 30_000L,
			),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		repeat(3) {
			val offline = assertIs<KodoResult.Dropped>(
				client.identify(userId = "offline-user", externalId = "offline-ext"),
			)
			assertEquals(DropReason.OFFLINE, offline.reason)
		}
		assertEquals("offline-user", client.getUserId())
		assertEquals("offline-ext", client.getExternalId())
		assertTrue(harness.transport.requests.isEmpty())

		harness.networkMonitor.connected = true
		harness.transport.setHandler { HttpResponse(400, "bad profile") }
		val permanent = assertIs<KodoResult.Dropped>(
			client.identify(userId = "user-400", properties = mapOf("firstName" to "Ada")),
		)
		assertEquals(DropReason.PERMANENT_SERVER_ERROR, permanent.reason)

		harness.transport.setHandler { HttpResponse(500, "server error") }
		val retryable = assertIs<KodoResult.Dropped>(
			client.identify(userId = "user-500"),
		)
		assertEquals(DropReason.DELIVERY_FAILED, retryable.reason)

		val circuitOpen = assertIs<KodoResult.Dropped>(
			client.identify(userId = "blocked-user", externalId = "blocked-ext"),
		)
		assertEquals(DropReason.CIRCUIT_OPEN, circuitOpen.reason)
		assertEquals("blocked-user", client.getUserId())
		assertEquals("blocked-ext", client.getExternalId())

		harness.clock.advanceBy(30_000L)
		harness.transport.setHandler { HttpResponse(204) }
		val ok = client.identify(
			userId = "user-42",
			properties = mapOf("firstName" to "Ada", "email" to "ada@example.com"),
			externalId = "ext-99",
			options = IdentifyOptions(locationEnrichment = false, ignoreNullValues = false),
		)
		assertEquals(KodoResult.Accepted, ok)
		assertEquals("user-42", client.getUserId())
		assertEquals("ext-99", client.getExternalId())

		val req = harness.transport.requests.last()
		assertEquals("https://us.integration.api.kodo.co/profile?locationEnrichment=false", req.url)
		val body = KodoJson.parseToJsonElement(req.body).jsonObject
		assertEquals("user-42", body["userId"]!!.jsonPrimitive.content)
		assertEquals("ext-99", body["externalId"]!!.jsonPrimitive.content)
		assertEquals("false", body["ignoreNullValues"]!!.jsonPrimitive.content)
		client.shutdown()
	}

	@Test
	fun identifyPersistsUserIdAndExternalIdWhenOfflineCircuitOpenOrPropsInvalidForSubsequentTracks() = runTest {
		val harness = TestHarness(networkMonitor = FakeNetworkMonitor(connected = false))
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(maxConsecutiveFailures = 1, circuitBreakerCooldownMs = 30_000L),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		val offlineRes = assertIs<KodoResult.Dropped>(
			client.identify(userId = "offline-uid", externalId = "offline-eid"),
		)
		assertEquals(DropReason.OFFLINE, offlineRes.reason)
		assertEquals("offline-uid", client.getUserId())
		assertEquals("offline-eid", client.getExternalId())
		assertEquals(KodoResult.Accepted, client.track("after_offline_identify"))

		harness.networkMonitor.connected = true
		harness.transport.setHandler { HttpResponse(500, "err") }
		assertEquals(DropReason.DELIVERY_FAILED, assertIs<KodoResult.Dropped>(client.identify(userId = "trip-uid")).reason)

		val circuitRes = assertIs<KodoResult.Dropped>(
			client.identify(userId = "circuit-uid", externalId = "circuit-eid"),
		)
		assertEquals(DropReason.CIRCUIT_OPEN, circuitRes.reason)
		assertEquals("circuit-uid", client.getUserId())
		assertEquals("circuit-eid", client.getExternalId())
		assertEquals(KodoResult.Accepted, client.track("after_circuit_open_identify"))

		val oversized = "x".repeat(IngestValidator.MAX_INGEST_PAYLOAD_SIZE)
		val oversizedRes = assertIs<KodoResult.Dropped>(
			client.identify(
				userId = "oversized-uid",
				externalId = "oversized-eid",
				properties = mapOf("blob" to oversized),
			),
		)
		assertEquals(DropReason.INVALID_PROPERTIES, oversizedRes.reason)
		assertEquals("oversized-uid", client.getUserId())
		assertEquals("oversized-eid", client.getExternalId())
		assertEquals(KodoResult.Accepted, client.track("after_oversized_identify"))

		harness.clock.advanceBy(30_000L)
		harness.transport.setHandler { HttpResponse(204) }
		val flush = client.flush()
		assertEquals(3, flush.deliveredCount)

		val events = KodoJson.parseToJsonElement(harness.transport.requests.last().body)
			.jsonObject["events"]!!.jsonArray
		assertEquals("offline-uid", events[0].jsonObject["userId"]!!.jsonPrimitive.content)
		assertEquals("offline-eid", events[0].jsonObject["externalId"]!!.jsonPrimitive.content)
		assertEquals("circuit-uid", events[1].jsonObject["userId"]!!.jsonPrimitive.content)
		assertEquals("circuit-eid", events[1].jsonObject["externalId"]!!.jsonPrimitive.content)
		assertEquals("oversized-uid", events[2].jsonObject["userId"]!!.jsonPrimitive.content)
		assertEquals("oversized-eid", events[2].jsonObject["externalId"]!!.jsonPrimitive.content)
		client.shutdown()
	}

	@Test
	fun respectsAutoEnrichAndPerCallEnrichDeviceDataOverrides() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(autoEnrich = false),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		client.track("no_enrich")
		client.track("device_only", options = TrackOptions(enrichDeviceData = true))
		client.flush()

		val req = harness.transport.requests.single()
		assertTrue(req.url.endsWith("locationEnrichment=false"))
		val events = KodoJson.parseToJsonElement(req.body).jsonObject["events"]!!.jsonArray
		assertEquals(JsonNull, events[0].jsonObject["deviceData"])
		assertEquals("test", events[1].jsonObject["deviceData"]!!.jsonObject["platform"]!!.jsonPrimitive.content)

		client.identify(userId = "u1", options = IdentifyOptions(enrichDeviceData = false))
		val profileReq = harness.transport.requests.last()
		assertTrue(profileReq.url.endsWith("locationEnrichment=false"))
		assertEquals(JsonNull, KodoJson.parseToJsonElement(profileReq.body).jsonObject["deviceData"])
		client.shutdown()
	}

	@Test
	fun honorsDisableUserIdStorageAnonymousIdOverrideResetFlushesFirstAndNoOpsAfterShutdown() = runTest {
		val storage = FakeStorage()
		val scoped = ScopedKodoStorage(storage, storageScopePrefix("wk-1", baseConfig.resolvedEndpoint()))
		scoped.putString(IdentityStore.KEY_USER_ID, "stale-persisted-user")
		val harness = TestHarness(storage = storage)
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(
				disableUserIdStorage = true,
				anonymousIdOverride = "custom-anon-override",
			),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		assertNull(client.getUserId())
		assertNull(scoped.getString(IdentityStore.KEY_USER_ID))
		assertEquals("custom-anon-override", client.getAnonymousId())

		client.setUserId("in-memory-user")
		assertEquals("in-memory-user", client.getUserId())
		assertNull(scoped.getString(IdentityStore.KEY_USER_ID))

		val sessionBefore = client.getSessionId()
		client.track("before_reset")
		client.reset()

		assertEquals(1, harness.transport.requests.size)
		val flushedBeforeReset = KodoJson.parseToJsonElement(harness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("before_reset", flushedBeforeReset["name"]!!.jsonPrimitive.content)
		assertEquals("in-memory-user", flushedBeforeReset["userId"]!!.jsonPrimitive.content)

		assertNull(client.getUserId())
		assertEquals("custom-anon-override", client.getAnonymousId())
		assertNotEquals(sessionBefore, client.getSessionId())
		assertEquals(0, client.flush().deliveredCount)

		client.shutdown()
		val sessionAfterShutdown = client.getSessionId()
		client.reset()
		client.updateDefaultTrackingProperties(mapOf("ignored" to true))
		assertEquals(sessionAfterShutdown, client.getSessionId())
	}

	@Test
	fun allowsEmulatorByDefaultAndBlocksWhenOptedIn() = runTest {
		val allowedHarness = TestHarness(deviceInfoProvider = FakeDeviceInfoProvider(emulator = true))
		val allowedClient = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(blockEmulatorTracking = false),
			bindings = allowedHarness.toBindings(),
			parentScope = backgroundScope,
		)
		assertTrue(allowedClient.isEmulator())
		assertEquals(KodoResult.Accepted, allowedClient.track("emu_event"))
		assertEquals(1, allowedClient.flush().deliveredCount)
		val deviceData = KodoJson.parseToJsonElement(allowedHarness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject["deviceData"]!!.jsonObject
		assertEquals("true", deviceData["isEmulator"]!!.jsonPrimitive.content)
		allowedClient.shutdown()

		val blockedHarness = TestHarness(deviceInfoProvider = FakeDeviceInfoProvider(emulator = true))
		val blockedClient = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(blockEmulatorTracking = true),
			bindings = blockedHarness.toBindings(),
			parentScope = backgroundScope,
		)
		val trackDropped = assertIs<KodoResult.Dropped>(blockedClient.track("emu_event"))
		assertEquals(DropReason.EMULATOR_BLOCKED, trackDropped.reason)
		val identifyDropped = assertIs<KodoResult.Dropped>(blockedClient.identify(userId = "u1"))
		assertEquals(DropReason.EMULATOR_BLOCKED, identifyDropped.reason)
		assertTrue(blockedHarness.transport.requests.isEmpty())
		blockedClient.shutdown()
	}

	@Test
	fun tracksScreenViewsAppOpensDeepLinkSanitizationSessionDurationAndDoesNotCorruptStateOnError() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(
				autoCapture = setOf(AutoCaptureEvent.APP_OPENS, AutoCaptureEvent.APP_BACKGROUND),
				flushIntervalMs = 10_000L,
			),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		runCurrent()

		client.trackAppOpen(
			deepLink = "https://user:secret@events.example.com/tickets/99?token=secret#qr",
			properties = mapOf("deepLink" to "spoofed"),
		)
		client.trackScreenView("Home")
		val badScreen = assertIs<KodoResult.Dropped>(
			client.trackScreenView("CorruptedScreen", mapOf("bad\nkey" to 1)),
		)
		assertEquals(DropReason.INVALID_PROPERTIES, badScreen.reason)

		harness.clock.advanceBy(15_000L)
		client.trackScreenView(
			screenName = "TicketDetail",
			properties = mapOf("event_id" to "99", "screenName" to "spoofed", "previousScreen" to "spoofed"),
		)

		harness.clock.advanceBy(30_000L)
		harness.lifecycleMonitor.emitBackground()
		runCurrent()
		assertEquals(1, harness.lifecycleMonitor.backgroundCompletedCount)

		assertEquals(1, harness.transport.requests.size)
		val events = KodoJson.parseToJsonElement(harness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray
		val names = events.map { it.jsonObject["name"]!!.jsonPrimitive.content }
		assertEquals(listOf("app_open", "app_open", "screen_view", "screen_view", "app_background"), names)

		val deepLink = events[1].jsonObject["properties"]!!.jsonObject["deepLink"]!!.jsonPrimitive.content
		assertEquals("https://events.example.com/tickets/99", deepLink)

		val secondScreenProps = events[3].jsonObject["properties"]!!.jsonObject
		assertEquals("TicketDetail", secondScreenProps["screenName"]!!.jsonPrimitive.content)
		assertEquals("Home", secondScreenProps["previousScreen"]!!.jsonPrimitive.content)
		assertEquals("15", secondScreenProps["previousScreenTime"]!!.jsonPrimitive.content)
		assertEquals("99", secondScreenProps["event_id"]!!.jsonPrimitive.content)

		val bgProps = events[4].jsonObject["properties"]!!.jsonObject
		assertEquals("45", bgProps["sessionDuration"]!!.jsonPrimitive.content)

		harness.networkMonitor.connected = false
		client.track("queued_offline")
		harness.networkMonitor.emitReconnect()
		runCurrent()
		assertEquals(2, harness.transport.requests.size)

		client.track("periodic_event")
		advanceTimeBy(10_000L)
		runCurrent()
		assertEquals(3, harness.transport.requests.size)

		client.shutdown()
		assertTrue(harness.lifecycleMonitor.stopped)
		assertTrue(harness.networkMonitor.stopped)
	}

	@Test
	fun enqueueHelpersExecuteAsynchronouslyAndCatchUncaughtExceptionsWithoutCrashing() = runTest {
		val logger = RecordingLogger()
		var shouldThrow = false
		val harness = TestHarness(
			deviceInfoProvider = FakeDeviceInfoProvider(
				onDeviceData = {
					if (shouldThrow) throw IllegalStateException("device_boom")
					KodoJson.parseToJsonElement("""{"platform":"test"}""").jsonObject
				},
			),
		)
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(logger = logger),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		client.enqueueTrack("enq_1")
		client.enqueueTrack(TrackEvent("enq_2"))
		client.enqueueScreenView("Feed")
		client.enqueueTrackAppOpen("https://example.com/open?x=1")
		client.enqueueTrackAppBackground()
		client.enqueueIdentify(userId = "enq-user", properties = mapOf("plan" to "pro"))
		client.enqueueIdentify(IdentifyRequest(userId = "enq-user-2"))
		client.enqueueFlush()
		runCurrent()

		assertTrue(harness.transport.requests.any { "/event/ingest/batch" in it.url })
		assertTrue(harness.transport.requests.any { "/profile" in it.url })

		shouldThrow = true
		client.enqueueTrack("will_throw")
		runCurrent()
		assertTrue(logger.messages.any { "Uncaught exception" in it })
		client.shutdown()
	}

	@Test
	fun supportsConcurrentTrackDuringInFlightFlushWithoutLosingEvents() = runTest {
		val harness = TestHarness()
		val gate = CompletableDeferred<Unit>()
		val started = CompletableDeferred<Unit>()
		var firstCall = true
		harness.transport.setHandler {
			if (firstCall) {
				firstCall = false
				started.complete(Unit)
				gate.await()
			}
			HttpResponse(204)
		}

		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(flushBatchSize = 10),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)
		client.track("before_flush")

		val flushDeferred = async { client.flush() }
		started.await()

		assertEquals(KodoResult.Accepted, client.track("during_flush"))
		gate.complete(Unit)

		val firstFlush = flushDeferred.await()
		assertEquals(2, firstFlush.deliveredCount)
		assertEquals(0, firstFlush.remainingCount)

		val deliveredNames = harness.transport.requests.flatMap { req ->
			KodoJson.parseToJsonElement(req.body).jsonObject["events"]!!.jsonArray
				.map { it.jsonObject["name"]!!.jsonPrimitive.content }
		}
		assertEquals(listOf("before_flush", "during_flush"), deliveredNames)
		client.shutdown()
	}

	@Test
	fun respectsCustomEndpointAndPathOverrides() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(
				endpoint = "https://api.example.com",
				pathOverrides = mapOf(
					KodoConfig.ROUTE_EVENT_INGEST_BATCH to "/custom/batch",
					KodoConfig.ROUTE_PROFILE to "/custom/profile",
				),
			),
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		client.track("custom_ev")
		client.flush()
		client.identify(userId = "u1")

		assertEquals("https://api.example.com/custom/batch?locationEnrichment=true", harness.transport.requests[0].url)
		assertEquals("https://api.example.com/custom/profile?locationEnrichment=true", harness.transport.requests[1].url)
		client.shutdown()
	}

	@Test
	fun rejectsInvalidEventNamesInvalidPropertiesAndOversizedPayloadsCleanly() = runTest {
		val harness = TestHarness()
		val client = KodoClient("wk-1", baseConfig, harness.toBindings(), backgroundScope)

		val badName = assertIs<KodoResult.Dropped>(client.track("undefined"))
		assertEquals(DropReason.INVALID_EVENT_NAME, badName.reason)

		val badProp = assertIs<KodoResult.Dropped>(client.track("valid", mapOf("bad\nkey" to 1)))
		assertEquals(DropReason.INVALID_PROPERTIES, badProp.reason)

		val oversized = "x".repeat(IngestValidator.MAX_INGEST_PAYLOAD_SIZE)
		val hugeEvent = assertIs<KodoResult.Dropped>(client.track("huge", mapOf("blob" to oversized)))
		assertEquals(DropReason.INVALID_PROPERTIES, hugeEvent.reason)

		val hugeProfile = assertIs<KodoResult.Dropped>(client.identify(userId = "u1", properties = mapOf("blob" to oversized)))
		assertEquals(DropReason.INVALID_PROPERTIES, hugeProfile.reason)

		assertFalse(harness.transport.requests.isNotEmpty())
		client.shutdown()
	}

	@Test
	fun resetPreservesUndeliveredPreLogoutEventsWhenOfflineOrOnRetryableFlushFailure() = runTest {
		val offlineHarness = TestHarness(networkMonitor = FakeNetworkMonitor(connected = false))
		val offlineClient = KodoClient("wk-1", baseConfig, offlineHarness.toBindings(), backgroundScope)
		val preAnonOffline = offlineClient.getAnonymousId()
		offlineClient.setUserId("user-pre-logout")
		offlineClient.setExternalId("ext-pre-logout")
		offlineClient.track("before_offline_reset")

		offlineClient.reset()
		val postAnonOffline = offlineClient.getAnonymousId()
		assertNotEquals(preAnonOffline, postAnonOffline)
		assertNull(offlineClient.getUserId())
		assertNull(offlineClient.getExternalId())
		offlineClient.track("after_offline_reset")

		offlineHarness.networkMonitor.connected = true
		val offlineRecovered = offlineClient.flush()
		assertEquals(2, offlineRecovered.deliveredCount)
		assertEquals(0, offlineRecovered.remainingCount)

		val offlineEvents = KodoJson.parseToJsonElement(offlineHarness.transport.requests.single().body)
			.jsonObject["events"]!!.jsonArray
		assertEquals("before_offline_reset", offlineEvents[0].jsonObject["name"]!!.jsonPrimitive.content)
		assertEquals("user-pre-logout", offlineEvents[0].jsonObject["userId"]!!.jsonPrimitive.content)
		assertEquals(preAnonOffline, offlineEvents[0].jsonObject["anonymousId"]!!.jsonPrimitive.content)
		assertEquals("ext-pre-logout", offlineEvents[0].jsonObject["externalId"]!!.jsonPrimitive.content)

		assertEquals("after_offline_reset", offlineEvents[1].jsonObject["name"]!!.jsonPrimitive.content)
		assertEquals(JsonNull, offlineEvents[1].jsonObject["userId"])
		assertEquals(postAnonOffline, offlineEvents[1].jsonObject["anonymousId"]!!.jsonPrimitive.content)
		assertEquals(JsonNull, offlineEvents[1].jsonObject["externalId"])
		offlineClient.shutdown()

		val retryHarness = TestHarness()
		var failFlush = true
		retryHarness.transport.setHandler {
			if (failFlush) HttpResponse(500, "temporary error") else HttpResponse(204)
		}
		val retryClient = KodoClient(
			apiKey = "wk-1",
			config = baseConfig.copy(maxConsecutiveFailures = 1, circuitBreakerCooldownMs = 60_000L),
			bindings = retryHarness.toBindings(),
			parentScope = backgroundScope,
		)
		val preAnonRetry = retryClient.getAnonymousId()
		retryClient.setUserId("user-retry-logout")
		retryClient.setExternalId("ext-retry-logout")
		retryClient.track("before_retry_reset")

		retryClient.reset()
		val postAnonRetry = retryClient.getAnonymousId()
		assertNotEquals(preAnonRetry, postAnonRetry)
		assertNull(retryClient.getUserId())
		assertNull(retryClient.getExternalId())
		retryClient.track("after_retry_reset")

		failFlush = false
		val retryRecovered = retryClient.flush()
		assertEquals(2, retryRecovered.deliveredCount)
		assertEquals(0, retryRecovered.remainingCount)

		val retryEvents = KodoJson.parseToJsonElement(retryHarness.transport.requests.last().body)
			.jsonObject["events"]!!.jsonArray
		assertEquals("before_retry_reset", retryEvents[0].jsonObject["name"]!!.jsonPrimitive.content)
		assertEquals("user-retry-logout", retryEvents[0].jsonObject["userId"]!!.jsonPrimitive.content)
		assertEquals(preAnonRetry, retryEvents[0].jsonObject["anonymousId"]!!.jsonPrimitive.content)
		assertEquals("ext-retry-logout", retryEvents[0].jsonObject["externalId"]!!.jsonPrimitive.content)

		assertEquals("after_retry_reset", retryEvents[1].jsonObject["name"]!!.jsonPrimitive.content)
		assertEquals(JsonNull, retryEvents[1].jsonObject["userId"])
		assertEquals(postAnonRetry, retryEvents[1].jsonObject["anonymousId"]!!.jsonPrimitive.content)
		assertEquals(JsonNull, retryEvents[1].jsonObject["externalId"])
		retryClient.shutdown()
	}

	@Test
	fun flushAndShutdownDrainsQueueHandlesTimeoutValidationAndAlreadyShutDown() = runTest {
		val harness = TestHarness()
		val client = KodoClient("wk-1", baseConfig, harness.toBindings(), backgroundScope)
		assertFailsWith<IllegalArgumentException> { client.flushAndShutdown(timeoutMs = 0L) }
		assertFailsWith<IllegalArgumentException> { client.flushAndShutdown(timeoutMs = -50L) }

		client.track("final_event")
		val result = client.flushAndShutdown()
		assertEquals(1, result.deliveredCount)
		assertEquals(0, result.remainingCount)
		assertNull(result.skippedReason)
		assertTrue(harness.transport.closed)
		assertTrue(harness.lifecycleMonitor.stopped)
		assertTrue(harness.networkMonitor.stopped)
		assertEquals(DropReason.SHUT_DOWN, assertIs<KodoResult.Dropped>(client.track("post_shutdown")).reason)

		val requestsBeforeSecondCall = harness.transport.requests.size
		val alreadyShutDown = client.flushAndShutdown()
		assertEquals(FlushSkipReason.SHUT_DOWN, alreadyShutDown.skippedReason)
		assertEquals(0, alreadyShutDown.deliveredCount)
		assertEquals(requestsBeforeSecondCall, harness.transport.requests.size)

		val slowHarness = TestHarness()
		slowHarness.transport.setHandler {
			delay(10_000L)
			HttpResponse(204)
		}
		val slowClient = KodoClient("wk-slow", baseConfig, slowHarness.toBindings(), backgroundScope)
		slowClient.track("slow_event")
		val timedOut = slowClient.flushAndShutdown(timeoutMs = 200L)
		assertEquals(FlushSkipReason.TIMEOUT, timedOut.skippedReason)
		assertEquals(0, timedOut.deliveredCount)
		assertEquals(1, timedOut.remainingCount)
		assertTrue(timedOut.detail?.contains("200") == true)
		assertTrue(slowHarness.transport.closed)
		assertTrue(slowHarness.lifecycleMonitor.stopped)
		assertTrue(slowHarness.networkMonitor.stopped)
		assertEquals(DropReason.SHUT_DOWN, assertIs<KodoResult.Dropped>(slowClient.track("after_timeout")).reason)
	}

	@Test
	fun flushAndShutdownDrainsPendingEnqueuesWithoutManualAdvanceEvenWithPeriodicFlushEnabled() = runTest {
		val harness = TestHarness()
		val client = KodoClient(
			apiKey = "wk-enq-drain",
			config = baseConfig,
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		client.enqueueIdentify(userId = "u1")
		client.enqueueTrack("evt1")
		val result = client.flushAndShutdown()

		assertEquals(1, result.deliveredCount)
		assertEquals(0, result.remainingCount)
		assertNull(result.skippedReason)
		assertTrue(harness.transport.closed)

		val profileRequest = harness.transport.requests.single { "/profile" in it.url }
		assertEquals("u1", KodoJson.parseToJsonElement(profileRequest.body).jsonObject["userId"]!!.jsonPrimitive.content)

		val batchRequest = harness.transport.requests.single { "/event/ingest/batch" in it.url }
		val deliveredEvent = KodoJson.parseToJsonElement(batchRequest.body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("evt1", deliveredEvent["name"]!!.jsonPrimitive.content)
		assertEquals("u1", deliveredEvent["userId"]!!.jsonPrimitive.content)

		val requestsBeforePostShutdownEnqueue = harness.transport.requests.size
		client.enqueueTrack("ignored_after_shutdown")
		runCurrent()
		assertEquals(requestsBeforePostShutdownEnqueue, harness.transport.requests.size)

		val periodicHarness = TestHarness()
		val periodicClient = KodoClient(
			apiKey = "wk-enq-periodic",
			config = baseConfig.copy(flushIntervalMs = 30_000L),
			bindings = periodicHarness.toBindings(),
			parentScope = backgroundScope,
		)
		periodicClient.enqueueIdentify(userId = "u-periodic")
		periodicClient.enqueueTrack("evt_periodic")
		val periodicResult = periodicClient.flushAndShutdown(timeoutMs = 1_000L)

		assertEquals(1, periodicResult.deliveredCount)
		assertEquals(0, periodicResult.remainingCount)
		assertNull(periodicResult.skippedReason)
		assertTrue(periodicHarness.transport.closed)

		val periodicBatch = periodicHarness.transport.requests.single { "/event/ingest/batch" in it.url }
		val periodicEvent = KodoJson.parseToJsonElement(periodicBatch.body)
			.jsonObject["events"]!!.jsonArray.single().jsonObject
		assertEquals("evt_periodic", periodicEvent["name"]!!.jsonPrimitive.content)
		assertEquals("u-periodic", periodicEvent["userId"]!!.jsonPrimitive.content)

		val slowIdentifyHarness = TestHarness()
		slowIdentifyHarness.transport.setHandler {
			delay(10_000L)
			HttpResponse(204)
		}
		val slowIdentifyClient = KodoClient(
			apiKey = "wk-enq-timeout",
			config = baseConfig.copy(flushIntervalMs = 30_000L),
			bindings = slowIdentifyHarness.toBindings(),
			parentScope = backgroundScope,
		)
		slowIdentifyClient.enqueueIdentify(userId = "slow-user")
		val timedOut = slowIdentifyClient.flushAndShutdown(timeoutMs = 200L)

		assertEquals(FlushSkipReason.TIMEOUT, timedOut.skippedReason)
		assertEquals(0, timedOut.deliveredCount)
		assertTrue(timedOut.detail?.contains("200") == true)
		assertTrue(slowIdentifyHarness.transport.closed)
		assertTrue(slowIdentifyHarness.lifecycleMonitor.stopped)
		assertTrue(slowIdentifyHarness.networkMonitor.stopped)
		assertEquals(DropReason.SHUT_DOWN, assertIs<KodoResult.Dropped>(slowIdentifyClient.track("after_slow_enq")).reason)
	}

	@Test
	fun flushAndShutdownDeliversQueuedEventsEvenWhenEnqueueIdentifyStallsPastTimeout() = runTest {
		val harness = TestHarness()
		harness.transport.setHandler { req ->
			if ("/profile" in req.url) {
				delay(10_000L)
			}
			HttpResponse(204)
		}
		val client = KodoClient(
			apiKey = "wk-slow-identify",
			config = baseConfig,
			bindings = harness.toBindings(),
			parentScope = backgroundScope,
		)

		assertEquals(KodoResult.Accepted, client.track("queued_before_slow_identify"))
		client.enqueueIdentify(userId = "u-slow")
		client.enqueueTrack("after_slow_identify")
		val result = client.flushAndShutdown(timeoutMs = 200L)

		assertEquals(2, result.deliveredCount)
		assertEquals(0, result.remainingCount)
		assertEquals(FlushSkipReason.TIMEOUT, result.skippedReason)
		assertTrue(result.detail?.contains("200") == true)
		assertTrue(harness.transport.closed)
		assertTrue(harness.lifecycleMonitor.stopped)
		assertTrue(harness.networkMonitor.stopped)

		val batchRequests = harness.transport.requests.filter { "/event/ingest/batch" in it.url }
		assertEquals(1, batchRequests.size)
		val events = KodoJson.parseToJsonElement(batchRequests.single().body)
			.jsonObject["events"]!!.jsonArray
		assertEquals(
			listOf("queued_before_slow_identify", "after_slow_identify"),
			events.map { it.jsonObject["name"]!!.jsonPrimitive.content },
		)
		assertEquals(JsonNull, events[0].jsonObject["userId"])
		assertEquals("u-slow", events[1].jsonObject["userId"]!!.jsonPrimitive.content)
	}
}
