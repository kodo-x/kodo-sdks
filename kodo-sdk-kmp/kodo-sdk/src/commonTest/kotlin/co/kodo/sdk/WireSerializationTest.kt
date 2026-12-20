package co.kodo.sdk

import co.kodo.sdk.internal.KodoJson
import co.kodo.sdk.internal.QueuedEventRecord
import co.kodo.sdk.internal.WireIngestEvent
import co.kodo.sdk.internal.WireIngestEventBatch
import co.kodo.sdk.internal.WireProfileUpsert
import co.kodo.sdk.internal.toWire
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WireSerializationTest {

	@Test
	fun serializesEventBatchMatchingBackendWireContract() {
		val event = WireIngestEvent(
			timestamp = 1_735_000_000_000L,
			userId = "user-123",
			anonymousId = "anon-456",
			externalId = "ext-789",
			sessionId = "sess-1",
			name = "ticket_purchased",
			properties = JsonObject(mapOf("amount" to JsonPrimitive(45.5))),
			deviceData = JsonObject(mapOf("os" to JsonPrimitive("iOS"), "isEmulator" to JsonPrimitive(false))),
			idempotencyKey = "idem-1",
			locationData = GeoLocation(cityName = "Sydney", countryCode = "AU").toWire(),
		)

		val raw = KodoJson.encodeToString(WireIngestEventBatch.serializer(), WireIngestEventBatch(listOf(event)))
		val parsed = KodoJson.parseToJsonElement(raw).jsonObject
		val wireEvent = parsed["events"]!!.jsonArray.single().jsonObject

		assertEquals(1_735_000_000_000L, wireEvent["timestamp"]!!.jsonPrimitive.content.toLong())
		assertEquals("user-123", wireEvent["userId"]!!.jsonPrimitive.content)
		assertEquals("anon-456", wireEvent["anonymousId"]!!.jsonPrimitive.content)
		assertEquals("ext-789", wireEvent["externalId"]!!.jsonPrimitive.content)
		assertEquals("sess-1", wireEvent["sessionId"]!!.jsonPrimitive.content)
		assertEquals("ticket_purchased", wireEvent["name"]!!.jsonPrimitive.content)
		assertEquals("idem-1", wireEvent["idempotencyKey"]!!.jsonPrimitive.content)
		assertEquals("Sydney", wireEvent["locationData"]!!.jsonObject["cityName"]!!.jsonPrimitive.content)
		assertEquals("AU", wireEvent["locationData"]!!.jsonObject["countryCode"]!!.jsonPrimitive.content)
	}

	@Test
	fun serializesProfileUpsertAndRoundTripsQueuedRecord() {
		val profile = WireProfileUpsert(
			userId = "user-123",
			anonymousId = "anon-456",
			externalId = null,
			properties = JsonObject(mapOf("firstName" to JsonPrimitive("Ada"))),
			locationData = null,
			deviceData = JsonObject(mapOf("platform" to JsonPrimitive("android"))),
			ignoreNullValues = false,
		)
		val rawProfile = KodoJson.encodeToString(WireProfileUpsert.serializer(), profile)
		assertTrue("\"ignoreNullValues\":false" in rawProfile)
		assertTrue("\"externalId\":null" in rawProfile)

		val queued = QueuedEventRecord(
			event = WireIngestEvent(
				timestamp = 1_735_000_000_000L,
				userId = null,
				anonymousId = "anon-456",
				externalId = null,
				sessionId = null,
				name = "app_open",
				properties = JsonObject(emptyMap()),
				deviceData = null,
				idempotencyKey = "idem-2",
			),
			locationEnrichment = false,
		)
		val encoded = KodoJson.encodeToString(QueuedEventRecord.serializer(), queued)
		val decoded = KodoJson.decodeFromString(QueuedEventRecord.serializer(), encoded)
		assertEquals(queued, decoded)
	}

	@Test
	fun resolvesRegionalEndpointsCustomEndpointsAndPathOverrides() {
		val auDefault = KodoConfig()
		assertEquals("https://integration.api.kodo.co", auDefault.resolvedEndpoint())
		assertEquals(
			"https://integration.api.kodo.co/event/ingest/batch?locationEnrichment=true",
			auDefault.resolveUrl(KodoConfig.ROUTE_EVENT_INGEST_BATCH, locationEnrichment = true),
		)

		val usConfig = KodoConfig(region = KodoRegion.US)
		assertEquals(
			"https://us.integration.api.kodo.co/profile?locationEnrichment=false",
			usConfig.resolveUrl(KodoConfig.ROUTE_PROFILE, locationEnrichment = false),
		)

		val custom = KodoConfig(
			endpoint = "https://proxy.example.com/",
			pathOverrides = mapOf(
				KodoConfig.ROUTE_EVENT_INGEST_BATCH to "/v2/events/batch",
				KodoConfig.ROUTE_PROFILE to "https://profiles.example.com/upsert?source=app",
			),
		)
		assertEquals(
			"https://proxy.example.com/v2/events/batch?locationEnrichment=false",
			custom.resolveUrl(KodoConfig.ROUTE_EVENT_INGEST_BATCH, locationEnrichment = false),
		)
		assertEquals(
			"https://profiles.example.com/upsert?source=app&locationEnrichment=true",
			custom.resolveUrl(KodoConfig.ROUTE_PROFILE, locationEnrichment = true),
		)
	}

	@Test
	fun sanitizesNonFiniteGeoLocationCoordinatesBeforeSerialization() {
		val wire = GeoLocation(
			cityName = "Sydney",
			latitude = Double.NaN,
			longitude = Double.POSITIVE_INFINITY,
		).toWire()
		assertEquals("Sydney", wire.cityName)
		assertEquals(null, wire.latitude)
		assertEquals(null, wire.longitude)

		val encoded = KodoJson.encodeToString(co.kodo.sdk.internal.WireGeoLocation.serializer(), wire)
		assertTrue("\"latitude\":null" in encoded)
		assertTrue("\"longitude\":null" in encoded)
	}

	@Test
	fun zeroArgSecondaryConstructorsProduceDefaults() {
		assertEquals(KodoRegion.AU, KodoConfig().region)
		assertEquals(null, TrackOptions().timestamp)
		assertEquals(true, IdentifyOptions().ignoreNullValues)
		assertEquals(null, GeoLocation().cityName)
		assertEquals(null, IdentifyRequest().userId)
	}
}
