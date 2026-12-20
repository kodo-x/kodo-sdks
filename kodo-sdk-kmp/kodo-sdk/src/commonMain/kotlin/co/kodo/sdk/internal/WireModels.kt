package co.kodo.sdk.internal

import co.kodo.sdk.GeoLocation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class WireGeoLocation(
	val cityName: String? = null,
	val continentName: String? = null,
	val continentCode: String? = null,
	val countryName: String? = null,
	val countryCode: String? = null,
	val latitude: Double? = null,
	val longitude: Double? = null,
	val postalCode: String? = null,
	val stateName: String? = null,
	val stateCode: String? = null,
	val timeZone: String? = null,
	val proxy: Boolean? = null,
	val mobile: Boolean? = null,
	val ipAddress: String? = null,
	val isp: String? = null,
)

internal fun GeoLocation.toWire(): WireGeoLocation = WireGeoLocation(
	cityName = cityName,
	continentName = continentName,
	continentCode = continentCode,
	countryName = countryName,
	countryCode = countryCode,
	latitude = latitude?.takeIf { it.isFinite() },
	longitude = longitude?.takeIf { it.isFinite() },
	postalCode = postalCode,
	stateName = stateName,
	stateCode = stateCode,
	timeZone = timeZone,
	proxy = proxy,
	mobile = mobile,
	ipAddress = ipAddress,
	isp = isp,
)

@Serializable
internal data class WireIngestEvent(
	val timestamp: Long,
	val userId: String?,
	val anonymousId: String?,
	val externalId: String?,
	val sessionId: String?,
	val name: String,
	val properties: JsonObject,
	val deviceData: JsonObject?,
	val idempotencyKey: String,
	val locationData: WireGeoLocation? = null,
)

@Serializable
internal data class WireIngestEventBatch(
	val events: List<WireIngestEvent>,
)

@Serializable
internal data class WireProfileUpsert(
	val userId: String?,
	val anonymousId: String?,
	val externalId: String?,
	val properties: JsonObject,
	val locationData: WireGeoLocation? = null,
	val deviceData: JsonObject? = null,
	val ignoreNullValues: Boolean = true,
)

@Serializable
internal data class QueuedEventRecord(
	val event: WireIngestEvent,
	val locationEnrichment: Boolean,
)
