package co.kodo.sdk

import co.kodo.sdk.internal.IngestValidator
import co.kodo.sdk.internal.ValidationResult

enum class KodoRegion(
	val defaultEndpoint: String,
) {
	AU("https://integration.api.kodo.co"),
	US("https://us.integration.api.kodo.co"),
}

enum class AutoCaptureEvent {
	APP_OPENS,
	APP_BACKGROUND,
}

data class KodoConfig(
	val region: KodoRegion = KodoRegion.AU,
	val endpoint: String? = null,
	val pathOverrides: Map<String, String> = emptyMap(),
	val flushBatchSize: Int = DEFAULT_FLUSH_BATCH_SIZE,
	val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
	val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
	val enableSessionTracking: Boolean = true,
	val sessionTimeoutMs: Long = DEFAULT_SESSION_TIMEOUT_MS,
	val autoEnrich: Boolean = true,
	val locationEnrichment: Boolean? = null,
	val autoCapture: Set<AutoCaptureEvent> = setOf(
		AutoCaptureEvent.APP_OPENS,
		AutoCaptureEvent.APP_BACKGROUND,
	),
	val defaultTrackingProperties: Map<String, Any?> = emptyMap(),
	val disableUserIdStorage: Boolean = false,
	val anonymousIdOverride: String? = null,
	val storageNamespace: String? = null,
	val blockEmulatorTracking: Boolean = false,
	val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
	val circuitBreakerCooldownMs: Long = DEFAULT_CIRCUIT_BREAKER_COOLDOWN_MS,
	val debugMode: Boolean = false,
	val logger: KodoLogger? = null,
) {
	constructor() : this(region = KodoRegion.AU)

	init {
		require(flushBatchSize in 1..MAX_BATCH_SIZE) {
			"flushBatchSize must be between 1 and $MAX_BATCH_SIZE"
		}
		require(flushIntervalMs >= 0L) {
			"flushIntervalMs must be >= 0"
		}
		require(maxQueueSize >= 1) {
			"maxQueueSize must be >= 1"
		}
		require(sessionTimeoutMs >= 0L) {
			"sessionTimeoutMs must be >= 0"
		}
		require(maxConsecutiveFailures >= 1) {
			"maxConsecutiveFailures must be >= 1"
		}
		require(circuitBreakerCooldownMs >= 0L) {
			"circuitBreakerCooldownMs must be >= 0"
		}
		if (endpoint != null) {
			validateEndpoint(endpoint)
		}
		for ((key, value) in pathOverrides) {
			validatePathOverride(key, value)
		}
		if (anonymousIdOverride != null) {
			when (val result = IngestValidator.normalizeId("anonymousId", anonymousIdOverride, isAnonymousId = true)) {
				is ValidationResult.Invalid -> throw IllegalArgumentException(result.reason)
				is ValidationResult.Valid -> require(result.value != null) {
					"anonymousIdOverride must not be blank or reserved"
				}
			}
		}
		if (storageNamespace != null) {
			require(!IngestValidator.containsControlCharacters(storageNamespace)) {
				"storageNamespace must not contain control characters"
			}
			val trimmed = storageNamespace.trim()
			require(trimmed.isNotEmpty()) {
				"storageNamespace must not be blank"
			}
			require(trimmed.length <= MAX_STORAGE_NAMESPACE_LENGTH) {
				"storageNamespace must be <= $MAX_STORAGE_NAMESPACE_LENGTH characters"
			}
		}
	}

	internal fun effectiveLocationEnrichment(): Boolean = locationEnrichment ?: autoEnrich

	internal fun resolvedEndpoint(): String {
		val base = endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: region.defaultEndpoint
		return base.trimEnd('/')
	}

	internal fun resolveUrl(
		routeKey: String,
		locationEnrichment: Boolean,
	): String {
		val override = pathOverrides[routeKey]?.trim()?.takeIf { it.isNotEmpty() }
		val baseUrl = if (override != null && isHttpOrHttpsUrl(override)) {
			override
		} else {
			val path = (override ?: routeKey).trimStart('/')
			"${resolvedEndpoint()}/$path"
		}
		val separator = if ('?' in baseUrl) "&" else "?"
		return "${baseUrl}${separator}locationEnrichment=$locationEnrichment"
	}

	companion object {
		const val DEFAULT_FLUSH_BATCH_SIZE = 10
		const val MAX_BATCH_SIZE = 50
		const val DEFAULT_FLUSH_INTERVAL_MS = 30_000L
		const val DEFAULT_MAX_QUEUE_SIZE = 1_000
		const val DEFAULT_SESSION_TIMEOUT_MS = 300_000L
		const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 5
		const val DEFAULT_CIRCUIT_BREAKER_COOLDOWN_MS = 60_000L
		const val MAX_STORAGE_NAMESPACE_LENGTH = 128

		const val ROUTE_EVENT_INGEST_BATCH = "event/ingest/batch"
		const val ROUTE_PROFILE = "profile"

		private fun isHttpOrHttpsUrl(value: String): Boolean =
			value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)

		private fun extractHost(url: String): String {
			val schemeEnd = url.indexOf("://")
			if (schemeEnd < 0) return ""
			val authorityStart = schemeEnd + 3
			val pathStart = url.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
			val authority = if (pathStart < 0) url.substring(authorityStart) else url.substring(authorityStart, pathStart)
			val hostPort = authority.substringAfterLast('@')
			return if (hostPort.startsWith('[')) {
				val closingBracket = hostPort.indexOf(']')
				if (closingBracket > 1) hostPort.substring(0, closingBracket + 1) else ""
			} else {
				hostPort.substringBefore(':')
			}
		}

		private fun validateEndpoint(raw: String) {
			require(!IngestValidator.containsControlCharacters(raw)) {
				"endpoint must not contain control characters"
			}
			val trimmed = raw.trim()
			require(trimmed.isNotEmpty()) { "endpoint must not be blank" }
			require(trimmed.none { it.isWhitespace() }) { "endpoint must not contain whitespace" }
			require('?' !in trimmed && '#' !in trimmed) {
				"endpoint must not contain query or fragment components"
			}
			require(isHttpOrHttpsUrl(trimmed)) {
				"endpoint must use http:// or https:// scheme"
			}
			require(extractHost(trimmed).isNotEmpty()) {
				"endpoint must include a non-empty host"
			}
		}

		private fun validatePathOverride(
			key: String,
			raw: String,
		) {
			require(!IngestValidator.containsControlCharacters(raw)) {
				"pathOverrides[$key] must not contain control characters"
			}
			require('#' !in raw) {
				"pathOverrides[$key] must not contain fragment '#'"
			}
			val trimmed = raw.trim()
			if ("://" in trimmed) {
				require(isHttpOrHttpsUrl(trimmed)) {
					"pathOverrides[$key] must use http:// or https:// scheme"
				}
				require(extractHost(trimmed).isNotEmpty()) {
					"pathOverrides[$key] must include a non-empty host"
				}
			}
		}
	}
}
