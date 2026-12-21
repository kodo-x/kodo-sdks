package co.kodo.sdk

import co.kodo.sdk.internal.HttpUrlConnectionTransport
import co.kodo.sdk.internal.KodoJson
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class JvmHttpTransportIntegrationTest {

	private data class CapturedHttpRequest(
		val method: String,
		val path: String,
		val query: String?,
		val authorization: String?,
		val contentType: String?,
		val body: String,
	)

	private data class ScriptedHttpResponse(
		val status: Int,
		val body: String = "",
		val headers: Map<String, String> = emptyMap(),
	)

	private lateinit var server: HttpServer
	private lateinit var baseUrl: String
	private val captured = CopyOnWriteArrayList<CapturedHttpRequest>()
	private val nextResponse = AtomicReference<(CapturedHttpRequest) -> ScriptedHttpResponse>({
		ScriptedHttpResponse(204)
	})

	@BeforeTest
	fun setUp() {
		captured.clear()
		server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/") { exchange ->
			val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
			val record = CapturedHttpRequest(
				method = exchange.requestMethod,
				path = exchange.requestURI.path,
				query = exchange.requestURI.rawQuery,
				authorization = exchange.requestHeaders.getFirst("Authorization"),
				contentType = exchange.requestHeaders.getFirst("Content-Type"),
				body = body,
			)
			captured.add(record)
			val scripted = nextResponse.get().invoke(record)
			for ((name, value) in scripted.headers) {
				exchange.responseHeaders.add(name, value)
			}
			val bytes = scripted.body.toByteArray(Charsets.UTF_8)
			if (scripted.status == 204) {
				exchange.sendResponseHeaders(204, -1)
			} else {
				exchange.sendResponseHeaders(scripted.status, bytes.size.toLong())
				exchange.responseBody.use { it.write(bytes) }
			}
			exchange.close()
		}
		server.start()
		baseUrl = "http://127.0.0.1:${server.address.port}"
	}

	@AfterTest
	fun tearDown() {
		server.stop(0)
	}

	@Test
	fun sendsEventsAndProfileUpsertOverRealHttpWithExpectedHeadersAndWireFormat() = runTest {
		val client = KodoClient.create(
			apiKey = "live-api-key-123",
			platformContext = KodoPlatformContext(),
			config = KodoConfig(
				endpoint = baseUrl,
				flushBatchSize = 10,
				flushIntervalMs = 0L,
				autoCapture = emptySet(),
			),
		)

		try {
			assertEquals(
				KodoResult.Accepted,
				client.identify(
					userId = "user-jvm-1",
					properties = mapOf("firstName" to "Ada"),
					options = IdentifyOptions(locationEnrichment = false),
				),
			)
			assertEquals(
				KodoResult.Accepted,
				client.track(
					event = "ticket_purchased",
					properties = mapOf("amount" to 25.0),
					options = TrackOptions(locationEnrichment = true),
				),
			)
			val flush = client.flush()
			assertEquals(1, flush.deliveredCount)
			assertEquals(0, flush.remainingCount)

			assertEquals(2, captured.size)

			val profileReq = captured[0]
			assertEquals("POST", profileReq.method)
			assertEquals("/profile", profileReq.path)
			assertEquals("locationEnrichment=false", profileReq.query)
			assertEquals("Bearer live-api-key-123", profileReq.authorization)
			assertEquals("application/json", profileReq.contentType)
			val profileJson = KodoJson.parseToJsonElement(profileReq.body).jsonObject
			assertEquals("user-jvm-1", profileJson["userId"]!!.jsonPrimitive.content)
			assertEquals("Ada", profileJson["properties"]!!.jsonObject["firstName"]!!.jsonPrimitive.content)

			val eventReq = captured[1]
			assertEquals("POST", eventReq.method)
			assertEquals("/event/ingest/batch", eventReq.path)
			assertEquals("locationEnrichment=true", eventReq.query)
			assertEquals("Bearer live-api-key-123", eventReq.authorization)
			val batchJson = KodoJson.parseToJsonElement(eventReq.body).jsonObject
			val wireEvent = batchJson["events"]!!.jsonArray.single().jsonObject
			assertEquals("ticket_purchased", wireEvent["name"]!!.jsonPrimitive.content)
			assertEquals("user-jvm-1", wireEvent["userId"]!!.jsonPrimitive.content)
			assertEquals("jvm", wireEvent["deviceData"]!!.jsonObject["platform"]!!.jsonPrimitive.content)
		} finally {
			client.shutdown()
		}
	}

	@Test
	fun drops400PoisonEventAndRetries500And429WithCircuitBreakerOverRealHttp() = runTest {
		val responses = ArrayDeque(
			listOf(
				ScriptedHttpResponse(400, "invalid"),
				ScriptedHttpResponse(500, "err"),
				ScriptedHttpResponse(429, "rate_limit"),
				ScriptedHttpResponse(204),
			),
		)
		nextResponse.set { responses.removeFirst() }

		val harness = TestHarness()
		val bindings = harness.toBindings().copy(transport = HttpUrlConnectionTransport())
		val client = KodoClient(
			apiKey = "wk-http",
			config = KodoConfig(
				endpoint = baseUrl,
				flushBatchSize = 10,
				flushIntervalMs = 0L,
				autoCapture = emptySet(),
				maxConsecutiveFailures = 2,
				circuitBreakerCooldownMs = 30_000L,
			),
			bindings = bindings,
			parentScope = backgroundScope,
		)

		try {
			client.track("poison_event", options = TrackOptions(locationEnrichment = true))
			client.track("retry_event", options = TrackOptions(locationEnrichment = false))

			val first = client.flush()
			assertEquals(0, first.deliveredCount)
			assertEquals(1, first.droppedCount)
			assertEquals(1, first.remainingCount)
			assertEquals(FlushSkipReason.DELIVERY_FAILED, first.skippedReason)

			val second = client.flush()
			assertEquals(0, second.deliveredCount)
			assertEquals(1, second.remainingCount)
			assertEquals(FlushSkipReason.DELIVERY_FAILED, second.skippedReason)

			val open = client.flush()
			assertEquals(FlushSkipReason.CIRCUIT_OPEN, open.skippedReason)
			assertEquals(3, captured.size)

			harness.clock.advanceBy(30_000L)
			val recovered = client.flush()
			assertEquals(1, recovered.deliveredCount)
			assertEquals(0, recovered.remainingCount)

			val deliveredEvent = KodoJson.parseToJsonElement(captured.last().body)
				.jsonObject["events"]!!.jsonArray.single().jsonObject
			assertEquals("retry_event", deliveredEvent["name"]!!.jsonPrimitive.content)
			assertTrue(captured.all { it.authorization == "Bearer wk-http" })
		} finally {
			client.shutdown()
		}
	}

	@Test
	fun doesNotFollowHttpRedirectsAndNeverForwardsAuthorizationHeader() = runTest {
		val redirectTarget = "$baseUrl/redirect-sink"
		val statuses = ArrayDeque(listOf(302, 307))
		nextResponse.set { req ->
			if (req.path == "/redirect-sink") {
				ScriptedHttpResponse(200, "should not be reached")
			} else {
				ScriptedHttpResponse(
					status = statuses.removeFirst(),
					headers = mapOf("Location" to redirectTarget),
				)
			}
		}

		val client = KodoClient.create(
			apiKey = "secret-bearer-token",
			platformContext = KodoPlatformContext(),
			config = KodoConfig(
				endpoint = baseUrl,
				flushBatchSize = 10,
				flushIntervalMs = 0L,
				autoCapture = emptySet(),
			),
		)

		try {
			client.track("redirect_test_event")

			val r302 = client.flush()
			assertEquals(0, r302.deliveredCount)
			assertEquals(1, r302.remainingCount)
			assertEquals(FlushSkipReason.DELIVERY_FAILED, r302.skippedReason)
			assertEquals("HTTP 302", r302.detail)

			val r307 = client.flush()
			assertEquals(0, r307.deliveredCount)
			assertEquals(1, r307.remainingCount)
			assertEquals(FlushSkipReason.DELIVERY_FAILED, r307.skippedReason)
			assertEquals("HTTP 307", r307.detail)

			assertTrue(captured.none { it.path == "/redirect-sink" })
			assertEquals(2, captured.size)
		} finally {
			client.shutdown()
		}
	}

	@Test
	fun flushAndShutdownAbortsStalledJvmHttpRequestPromptlyOnTimeout() = runBlocking {
		val releaseServer = CountDownLatch(1)
		nextResponse.set {
			releaseServer.await(15, TimeUnit.SECONDS)
			ScriptedHttpResponse(204)
		}

		val client = KodoClient.create(
			apiKey = "wk-stalled-http",
			platformContext = KodoPlatformContext(),
			config = KodoConfig(
				endpoint = baseUrl,
				flushBatchSize = 10,
				flushIntervalMs = 0L,
				autoCapture = emptySet(),
			),
		)

		try {
			assertEquals(KodoResult.Accepted, client.track("stalled_event"))
			val startedNs = System.nanoTime()
			val result = client.flushAndShutdown(timeoutMs = 250L)
			val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

			assertEquals(FlushSkipReason.TIMEOUT, result.skippedReason)
			assertEquals(1, result.remainingCount)
			assertTrue(
				elapsedMs < 2_000L,
				"Expected flushAndShutdown to abort stalled HTTP request promptly (< 2000ms), took ${elapsedMs}ms",
			)
		} finally {
			releaseServer.countDown()
			client.shutdown()
		}
	}
}
