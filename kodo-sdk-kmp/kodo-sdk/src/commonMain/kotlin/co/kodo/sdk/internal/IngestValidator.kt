package co.kodo.sdk.internal

internal sealed interface ValidationResult<out T> {
	data class Valid<out T>(
		val value: T,
	) : ValidationResult<T>

	data class Invalid(
		val reason: String,
	) : ValidationResult<Nothing>
}

internal object IngestValidator {
	const val MAX_EVENT_NAME_LENGTH = 255
	const val MAX_ID_LENGTH = 255
	const val MAX_PROPERTY_KEY_LENGTH = 255
	const val MAX_PROPERTY_DEPTH = 32
	const val MAX_INGEST_PAYLOAD_SIZE = 256 * 1024

	fun containsControlCharacters(value: String): Boolean = value.any { it.isISOControl() }

	fun validateEventName(name: String): ValidationResult<String> {
		if (containsControlCharacters(name)) {
			return ValidationResult.Invalid("name contains control characters")
		}
		if ('\\' in name) {
			return ValidationResult.Invalid("name contains a backslash")
		}
		val trimmed = name.trim()
		if (trimmed.isEmpty()) {
			return ValidationResult.Invalid("name is blank")
		}
		if (trimmed == "null" || trimmed == "undefined") {
			return ValidationResult.Invalid("name is invalid")
		}
		if (trimmed.length > MAX_EVENT_NAME_LENGTH) {
			return ValidationResult.Invalid("name is longer than $MAX_EVENT_NAME_LENGTH characters")
		}
		if (trimmed.any { it !in ' '..'~' }) {
			return ValidationResult.Invalid("name contains unsupported characters")
		}
		return ValidationResult.Valid(trimmed)
	}

	fun normalizeId(
		field: String,
		raw: String?,
		isAnonymousId: Boolean = false,
	): ValidationResult<String?> {
		if (raw == null) return ValidationResult.Valid(null)
		if (containsControlCharacters(raw)) {
			return ValidationResult.Invalid("$field contains control characters")
		}
		if ('\\' in raw) {
			return ValidationResult.Invalid("$field contains a backslash")
		}
		val trimmed = raw.trim()
		if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") {
			return ValidationResult.Valid(null)
		}
		if (isAnonymousId && trimmed == "anon") {
			return ValidationResult.Invalid("anonymousId is reserved")
		}
		if (trimmed.length > MAX_ID_LENGTH) {
			return ValidationResult.Invalid("$field is longer than $MAX_ID_LENGTH characters")
		}
		val requiresStrictAscii = isAnonymousId || field == "userId" || field == "anonymousId"
		if (requiresStrictAscii && trimmed.any { it !in '!'..'~' }) {
			return ValidationResult.Invalid("$field contains unsupported characters")
		}
		return ValidationResult.Valid(trimmed)
	}
}
