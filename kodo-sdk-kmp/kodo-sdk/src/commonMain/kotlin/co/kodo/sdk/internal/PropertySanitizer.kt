package co.kodo.sdk.internal

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal object PropertySanitizer {
	fun merge(
		defaults: Map<String, Any?>,
		overrides: Map<String, Any?>,
	): Map<String, Any?> {
		if (defaults.isEmpty()) return overrides
		if (overrides.isEmpty()) return defaults
		return LinkedHashMap<String, Any?>(defaults.size + overrides.size).apply {
			putAll(defaults)
			putAll(overrides)
		}
	}

	fun sanitize(properties: Map<String, Any?>): ValidationResult<JsonObject> = try {
		ValidationResult.Valid(convertMap(properties, depth = 1))
	} catch (ex: PropertyValidationException) {
		ValidationResult.Invalid(ex.message ?: "Invalid properties")
	}

	fun validatePayloadSize(
		properties: JsonObject,
		deviceData: JsonObject?,
		locationData: WireGeoLocation?,
	): ValidationResult<Unit> {
		var totalBytes = KodoJson.encodeToString(JsonObject.serializer(), properties).encodeToByteArray().size
		if (deviceData != null) {
			totalBytes += KodoJson.encodeToString(JsonObject.serializer(), deviceData).encodeToByteArray().size
		}
		if (locationData != null) {
			totalBytes += KodoJson.encodeToString(WireGeoLocation.serializer(), locationData).encodeToByteArray().size
		}
		return if (totalBytes > IngestValidator.MAX_INGEST_PAYLOAD_SIZE) {
			ValidationResult.Invalid(
				"payload size ($totalBytes bytes) exceeds ${IngestValidator.MAX_INGEST_PAYLOAD_SIZE} bytes",
			)
		} else {
			ValidationResult.Valid(Unit)
		}
	}

	fun toPlainMap(obj: JsonObject): Map<String, Any?> = LinkedHashMap<String, Any?>(obj.size).apply {
		for ((key, value) in obj) {
			put(key, toPlainValue(value))
		}
	}

	private fun toPlainValue(element: JsonElement): Any? = when (element) {
		is JsonNull -> null
		is JsonObject -> toPlainMap(element)
		is JsonArray -> element.map { toPlainValue(it) }
		is JsonPrimitive -> {
			if (element.isString) {
				element.content
			} else {
				element.booleanOrNull
					?: element.intOrNull
					?: element.longOrNull
					?: element.doubleOrNull
					?: element.content
			}
		}
	}

	private fun convertMap(
		map: Map<*, *>,
		depth: Int,
	): JsonObject {
		if (depth > IngestValidator.MAX_PROPERTY_DEPTH) {
			throw PropertyValidationException(
				"properties are nested more than ${IngestValidator.MAX_PROPERTY_DEPTH} levels deep",
			)
		}
		val content = LinkedHashMap<String, JsonElement>(map.size)
		for ((rawKey, rawValue) in map) {
			val key = rawKey?.toString()
				?: throw PropertyValidationException("properties key cannot be null")
			validateKey(key)
			val element = convertValue(rawValue, depth = depth + 1)
			if (element != null) {
				content[key] = element
			}
		}
		return JsonObject(content)
	}

	private fun convertIterable(
		items: Iterable<*>,
		depth: Int,
	): JsonArray {
		if (depth > IngestValidator.MAX_PROPERTY_DEPTH) {
			throw PropertyValidationException(
				"properties are nested more than ${IngestValidator.MAX_PROPERTY_DEPTH} levels deep",
			)
		}
		val list = ArrayList<JsonElement>()
		for (item in items) {
			val converted = convertValue(item, depth = depth + 1)
			if (converted != null) {
				list.add(converted)
			}
		}
		return JsonArray(list)
	}

	private fun convertValue(
		value: Any?,
		depth: Int,
	): JsonElement? = when (value) {
		null, is JsonNull -> JsonNull
		is JsonPrimitive -> if (!value.isString && isNonFiniteLiteral(value.content)) null else value
		is Boolean -> JsonPrimitive(value)
		is Byte -> JsonPrimitive(value)
		is Short -> JsonPrimitive(value)
		is Int -> JsonPrimitive(value)
		is Long -> JsonPrimitive(value)
		is Float -> if (value.isFinite()) JsonPrimitive(value) else null
		is Double -> if (value.isFinite()) JsonPrimitive(value) else null
		is Char -> JsonPrimitive(value.toString())
		is String -> JsonPrimitive(value)
		is Map<*, *> -> convertMap(value, depth)
		is Iterable<*> -> convertIterable(value, depth)
		is Array<*> -> convertIterable(value.asIterable(), depth)
		is BooleanArray -> convertIterable(value.asIterable(), depth)
		is ByteArray -> convertIterable(value.asIterable(), depth)
		is ShortArray -> convertIterable(value.asIterable(), depth)
		is IntArray -> convertIterable(value.asIterable(), depth)
		is LongArray -> convertIterable(value.asIterable(), depth)
		is FloatArray -> convertIterable(value.asIterable(), depth)
		is DoubleArray -> convertIterable(value.asIterable(), depth)
		is CharArray -> convertIterable(value.asIterable(), depth)
		else -> JsonPrimitive(value.toString())
	}

	private fun isNonFiniteLiteral(content: String): Boolean =
		content.equals("NaN", ignoreCase = true) ||
			content.equals("Infinity", ignoreCase = true) ||
			content.equals("-Infinity", ignoreCase = true) ||
			content.equals("+Infinity", ignoreCase = true)

	private fun validateKey(key: String) {
		if (key.length > IngestValidator.MAX_PROPERTY_KEY_LENGTH) {
			throw PropertyValidationException(
				"properties key is longer than ${IngestValidator.MAX_PROPERTY_KEY_LENGTH} characters",
			)
		}
		if (IngestValidator.containsControlCharacters(key)) {
			throw PropertyValidationException("properties key contains control characters")
		}
	}

	private class PropertyValidationException(
		message: String,
	) : IllegalArgumentException(message)
}
