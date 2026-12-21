package co.kodo.sdk

data class GeoLocation(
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
) {
	constructor() : this(cityName = null)
}

data class TrackOptions(
	val timestamp: Long? = null,
	val userId: String? = null,
	val externalId: String? = null,
	val idempotencyKey: String? = null,
	val enrichDeviceData: Boolean? = null,
	val locationEnrichment: Boolean? = null,
	val locationData: GeoLocation? = null,
) {
	constructor() : this(timestamp = null)
}

data class TrackEvent(
	val name: String,
	val properties: Map<String, Any?> = emptyMap(),
	val options: TrackOptions = TrackOptions(),
)

data class IdentifyOptions(
	val enrichDeviceData: Boolean? = null,
	val locationEnrichment: Boolean? = null,
	val locationData: GeoLocation? = null,
	val ignoreNullValues: Boolean = true,
) {
	constructor() : this(enrichDeviceData = null)
}

data class IdentifyRequest(
	val userId: String? = null,
	val properties: Map<String, Any?> = emptyMap(),
	val externalId: String? = null,
	val options: IdentifyOptions = IdentifyOptions(),
) {
	constructor() : this(userId = null)
}

enum class DropReason {
	NOT_INITIALIZED,
	SHUT_DOWN,
	EMULATOR_BLOCKED,
	INVALID_EVENT_NAME,
	INVALID_IDENTITY,
	INVALID_PROPERTIES,
	OFFLINE,
	CIRCUIT_OPEN,
	PERMANENT_SERVER_ERROR,
	DELIVERY_FAILED,
}

sealed interface KodoResult {
	data object Accepted : KodoResult

	data class Dropped(
		val reason: DropReason,
		val detail: String? = null,
	) : KodoResult
}

enum class FlushSkipReason {
	NOT_INITIALIZED,
	SHUT_DOWN,
	OFFLINE,
	CIRCUIT_OPEN,
	DELIVERY_FAILED,
	TIMEOUT,
}

data class FlushResult(
	val deliveredCount: Int,
	val droppedCount: Int,
	val remainingCount: Int,
	val skippedReason: FlushSkipReason? = null,
	val detail: String? = null,
)
