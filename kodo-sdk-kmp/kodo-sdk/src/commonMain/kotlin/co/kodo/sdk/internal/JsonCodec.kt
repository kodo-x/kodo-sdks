package co.kodo.sdk.internal

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

@OptIn(ExperimentalSerializationApi::class)
internal val KodoJson: Json = Json {
	ignoreUnknownKeys = true
	encodeDefaults = true
	explicitNulls = true
}
