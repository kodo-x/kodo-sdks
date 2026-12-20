package co.kodo.sdk

import co.kodo.sdk.internal.IngestValidator
import co.kodo.sdk.internal.PropertySanitizer
import co.kodo.sdk.internal.ValidationResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class PropertySanitizerTest {

	@Test
	fun convertsSupportedTypesAndFiltersNonFiniteNumbers() {
		val result = PropertySanitizer.sanitize(
			mapOf(
				"str" to "hello",
				"int" to 42,
				"long" to 1_000_000_000_000L,
				"bool" to true,
				"double" to 3.5,
				"nanDouble" to Double.NaN,
				"infDouble" to Double.POSITIVE_INFINITY,
				"negInfFloat" to Float.NEGATIVE_INFINITY,
				"jsonNan" to JsonPrimitive(Double.NaN),
				"jsonInf" to JsonPrimitive(Double.POSITIVE_INFINITY),
				"jsonNegInf" to JsonPrimitive(Float.NEGATIVE_INFINITY),
				"jsonNanString" to JsonPrimitive("NaN"),
				"chars" to charArrayOf('k', 'o'),
				"nullable" to null,
				"nested" to mapOf("flag" to false),
				"list" to listOf("a", 1, Double.NaN, Float.POSITIVE_INFINITY, JsonPrimitive(Double.NaN), null),
			),
		)

		val valid = assertIs<ValidationResult.Valid<JsonObject>>(result)
		assertEquals(JsonPrimitive("hello"), valid.value["str"])
		assertEquals(JsonPrimitive(42), valid.value["int"])
		assertEquals(JsonPrimitive(1_000_000_000_000L), valid.value["long"])
		assertEquals(JsonPrimitive(true), valid.value["bool"])
		assertEquals(JsonPrimitive(3.5), valid.value["double"])
		assertFalse("nanDouble" in valid.value)
		assertFalse("infDouble" in valid.value)
		assertFalse("negInfFloat" in valid.value)
		assertFalse("jsonNan" in valid.value)
		assertFalse("jsonInf" in valid.value)
		assertFalse("jsonNegInf" in valid.value)
		assertEquals(JsonPrimitive("NaN"), valid.value["jsonNanString"])
		assertEquals(JsonArray(listOf(JsonPrimitive("k"), JsonPrimitive("o"))), valid.value["chars"])
		assertEquals(JsonNull, valid.value["nullable"])
		assertEquals(JsonObject(mapOf("flag" to JsonPrimitive(false))), valid.value["nested"])
		assertEquals(
			JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive(1), JsonNull)),
			valid.value["list"],
		)
	}

	@Test
	fun rejectsOverlongKeysControlCharsAndExcessiveNesting() {
		assertIs<ValidationResult.Invalid>(
			PropertySanitizer.sanitize(mapOf("a".repeat(256) to "ok")),
		)
		assertIs<ValidationResult.Valid<JsonObject>>(
			PropertySanitizer.sanitize(mapOf("a".repeat(255) to "ok")),
		)
		assertIs<ValidationResult.Invalid>(
			PropertySanitizer.sanitize(mapOf("bad\nkey" to "ok")),
		)

		var depth32: Map<String, Any?> = mapOf("leaf" to "ok")
		repeat(31) { depth32 = mapOf("n" to depth32) }
		assertIs<ValidationResult.Valid<JsonObject>>(PropertySanitizer.sanitize(depth32))

		val depth33 = mapOf("n" to depth32)
		assertIs<ValidationResult.Invalid>(PropertySanitizer.sanitize(depth33))
	}

	@Test
	fun enforcesCombined256KbPayloadSizeBound() {
		val oversized = JsonObject(mapOf("blob" to JsonPrimitive("x".repeat(IngestValidator.MAX_INGEST_PAYLOAD_SIZE))))
		assertIs<ValidationResult.Invalid>(
			PropertySanitizer.validatePayloadSize(oversized, deviceData = null, locationData = null),
		)

		val withinLimit = JsonObject(mapOf("blob" to JsonPrimitive("x".repeat(1024))))
		assertIs<ValidationResult.Valid<Unit>>(
			PropertySanitizer.validatePayloadSize(withinLimit, deviceData = null, locationData = null),
		)
	}

	@Test
	fun mergeGivesEventPropertiesPrecedenceOverDefaults() {
		val merged = PropertySanitizer.merge(
			defaults = mapOf("app" to "myapp", "tier" to "free"),
			overrides = mapOf("tier" to "vip", "ticketCount" to 2),
		)
		assertEquals(mapOf("app" to "myapp", "tier" to "vip", "ticketCount" to 2), merged)
	}
}
