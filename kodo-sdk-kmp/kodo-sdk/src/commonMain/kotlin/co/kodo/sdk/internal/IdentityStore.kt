package co.kodo.sdk.internal

import co.kodo.sdk.KodoLogLevel
import co.kodo.sdk.KodoLogger
import co.kodo.sdk.NoOpKodoLogger
import kotlin.concurrent.Volatile

internal class IdentityStore(
	private val storage: KodoStorage,
	private val uuidGenerator: KodoUuidGenerator,
	private val disableUserIdStorage: Boolean,
	private val anonymousIdOverride: String?,
	private val logger: KodoLogger = NoOpKodoLogger,
) {
	@Volatile
	var userId: String? = null
		private set

	@Volatile
	var externalId: String? = null
		private set

	@Volatile
	var anonymousId: String
		private set

	init {
		anonymousId = anonymousIdOverride
			?: loadValidStoredId("anonymousId", safeGet(KEY_ANONYMOUS_ID), isAnonymousId = true)
			?: uuidGenerator.randomUuid().also { safePut(KEY_ANONYMOUS_ID, it) }

		if (disableUserIdStorage) {
			safeRemove(KEY_USER_ID)
			userId = null
		} else {
			userId = loadValidStoredId("userId", safeGet(KEY_USER_ID))
		}
		externalId = loadValidStoredId("externalId", safeGet(KEY_EXTERNAL_ID))
	}

	fun updateUserId(nextUserId: String?) {
		userId = nextUserId
		if (!disableUserIdStorage) {
			if (nextUserId == null) {
				safeRemove(KEY_USER_ID)
			} else {
				safePut(KEY_USER_ID, nextUserId)
			}
		}
	}

	fun updateExternalId(nextExternalId: String?) {
		externalId = nextExternalId
		if (nextExternalId == null) {
			safeRemove(KEY_EXTERNAL_ID)
		} else {
			safePut(KEY_EXTERNAL_ID, nextExternalId)
		}
	}

	fun reset() {
		userId = null
		externalId = null
		safeRemove(KEY_USER_ID)
		safeRemove(KEY_EXTERNAL_ID)
		anonymousId = anonymousIdOverride
			?: uuidGenerator.randomUuid().also { safePut(KEY_ANONYMOUS_ID, it) }
	}

	private fun loadValidStoredId(
		field: String,
		raw: String?,
		isAnonymousId: Boolean = false,
	): String? = when (val result = IngestValidator.normalizeId(field, raw, isAnonymousId = isAnonymousId)) {
		is ValidationResult.Valid -> result.value
		is ValidationResult.Invalid -> null
	}

	private fun safeGet(key: String): String? = runCatching { storage.getString(key) }
		.onFailure { logger.log(KodoLogLevel.WARN, "Failed to read storage key '$key'", it) }
		.getOrNull()

	private fun safePut(
		key: String,
		value: String,
	) {
		runCatching { storage.putString(key, value) }
			.onFailure { logger.log(KodoLogLevel.WARN, "Failed to persist storage key '$key'", it) }
	}

	private fun safeRemove(key: String) {
		runCatching { storage.remove(key) }
			.onFailure { logger.log(KodoLogLevel.WARN, "Failed to remove storage key '$key'", it) }
	}

	companion object {
		internal const val KEY_ANONYMOUS_ID = "anonymous_id"
		internal const val KEY_USER_ID = "user_id"
		internal const val KEY_EXTERNAL_ID = "external_id"
	}
}
