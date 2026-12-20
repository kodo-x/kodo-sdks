package co.kodo.sdk.internal

import co.kodo.sdk.KodoLogLevel
import co.kodo.sdk.KodoLogger
import co.kodo.sdk.NoOpKodoLogger
import kotlinx.serialization.builtins.ListSerializer

internal data class QueuedEntry(
	val seqId: Long,
	val record: QueuedEventRecord,
)

internal class PersistentEventQueue(
	private val storage: KodoStorage,
	private val maxQueueSize: Int,
	private val logger: KodoLogger = NoOpKodoLogger,
	private val maxPersistedBytes: Int = MAX_PERSISTED_QUEUE_BYTES,
) {
	private val entries = ArrayDeque<QueuedEntry>()
	private var nextSeqId: Long = 1L

	init {
		loadPersistedEntries()
	}

	val size: Int
		get() = entries.size

	fun isEmpty(): Boolean = entries.isEmpty()

	fun enqueue(record: QueuedEventRecord): Boolean = enqueueAll(listOf(record))

	fun enqueueAll(records: List<QueuedEventRecord>): Boolean {
		if (records.isEmpty()) return true
		val candidateEntries = ArrayDeque<QueuedEntry>(minOf(entries.size + records.size, maxQueueSize))
		candidateEntries.addAll(entries)
		var candidateSeqId = nextSeqId
		for (record in records) {
			candidateEntries.addLast(QueuedEntry(seqId = candidateSeqId++, record = record))
		}
		while (candidateEntries.size > maxQueueSize) {
			candidateEntries.removeFirst()
		}

		val encoded = encodeWithinByteBudget(candidateEntries) ?: return false

		entries.clear()
		entries.addAll(candidateEntries)
		nextSeqId = candidateSeqId
		persistEncoded(encoded)
		return true
	}

	fun peekContiguousBatch(maxSize: Int): List<QueuedEntry> {
		if (entries.isEmpty()) return emptyList()
		val targetEnrichment = entries.first().record.locationEnrichment
		val batch = ArrayList<QueuedEntry>(minOf(entries.size, maxSize))
		for (entry in entries) {
			if (batch.size >= maxSize) break
			if (entry.record.locationEnrichment != targetEnrichment) break
			batch.add(entry)
		}
		return batch
	}

	fun removeBySeqIds(seqIds: Set<Long>) {
		if (seqIds.isEmpty() || entries.isEmpty()) return
		entries.removeAll { it.seqId in seqIds }
		val encoded = encodeWithinByteBudget(entries) ?: return
		persistEncoded(encoded)
	}

	fun clear() {
		entries.clear()
		runCatching { storage.remove(KEY_EVENT_QUEUE) }
			.onFailure { logger.log(KodoLogLevel.WARN, "Failed to clear persisted event queue", it) }
	}

	private fun loadPersistedEntries() {
		val raw = runCatching { storage.getString(KEY_EVENT_QUEUE) }
			.onFailure { logger.log(KodoLogLevel.WARN, "Failed to read persisted event queue", it) }
			.getOrNull()
			?: return
		if (raw.isBlank()) return
		try {
			val decoded = KodoJson.decodeFromString(QUEUE_LIST_SERIALIZER, raw)
			val bounded = if (decoded.size > maxQueueSize) decoded.takeLast(maxQueueSize) else decoded
			for (record in bounded) {
				entries.addLast(QueuedEntry(seqId = nextSeqId++, record = record))
			}
			val trimmed = encodeWithinByteBudget(entries)
			if (trimmed != null && entries.size != decoded.size) {
				persistEncoded(trimmed)
			}
		} catch (ex: Exception) {
			logger.log(KodoLogLevel.WARN, "Corrupt persisted event queue detected; clearing queue", ex)
			runCatching { storage.remove(KEY_EVENT_QUEUE) }
		}
	}

	private fun encodeWithinByteBudget(candidate: ArrayDeque<QueuedEntry>): String? {
		while (true) {
			if (candidate.isEmpty()) return ""
			val encoded = try {
				KodoJson.encodeToString(QUEUE_LIST_SERIALIZER, candidate.map { it.record })
			} catch (ex: Exception) {
				logger.log(KodoLogLevel.WARN, "Failed to serialize event queue", ex)
				return null
			}
			if (encoded.encodeToByteArray().size <= maxPersistedBytes) {
				return encoded
			}
			candidate.removeFirst()
		}
	}

	private fun persistEncoded(encoded: String) {
		runCatching {
			if (encoded.isEmpty()) {
				storage.remove(KEY_EVENT_QUEUE)
			} else {
				storage.putString(KEY_EVENT_QUEUE, encoded)
			}
		}.onFailure { ex ->
			logger.log(KodoLogLevel.WARN, "Failed to persist event queue", ex)
		}
	}

	companion object {
		internal const val KEY_EVENT_QUEUE = "event_queue"
		internal const val MAX_PERSISTED_QUEUE_BYTES = 512 * 1024
		private val QUEUE_LIST_SERIALIZER = ListSerializer(QueuedEventRecord.serializer())
	}
}
