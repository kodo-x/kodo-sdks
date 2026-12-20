package co.kodo.sdk

import co.kodo.sdk.internal.CircuitBreakerState
import co.kodo.sdk.internal.DeepLinkSanitizer
import co.kodo.sdk.internal.DeliveryOutcome
import co.kodo.sdk.internal.HttpRequest
import co.kodo.sdk.internal.IdentityStore
import co.kodo.sdk.internal.IngestValidator
import co.kodo.sdk.internal.KodoJson
import co.kodo.sdk.internal.KodoLock
import co.kodo.sdk.internal.PersistentEventQueue
import co.kodo.sdk.internal.PlatformBindings
import co.kodo.sdk.internal.PropertySanitizer
import co.kodo.sdk.internal.QueuedEntry
import co.kodo.sdk.internal.QueuedEventRecord
import co.kodo.sdk.internal.ScopedKodoStorage
import co.kodo.sdk.internal.ScreenSnapshot
import co.kodo.sdk.internal.ScreenTracker
import co.kodo.sdk.internal.SessionState
import co.kodo.sdk.internal.ValidationResult
import co.kodo.sdk.internal.WireGeoLocation
import co.kodo.sdk.internal.WireIngestEvent
import co.kodo.sdk.internal.WireIngestEventBatch
import co.kodo.sdk.internal.WireProfileUpsert
import co.kodo.sdk.internal.createPlatformBindings
import co.kodo.sdk.internal.storageScopePrefix
import co.kodo.sdk.internal.toWire
import co.kodo.sdk.internal.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

class KodoClient internal constructor(
	apiKey: String,
	val config: KodoConfig,
	private val bindings: PlatformBindings,
	parentScope: CoroutineScope,
) {
	private val normalizedApiKey: String = apiKey.trim()
	private val logger: KodoLogger = config.logger
		?: if (config.debugMode) ConsoleKodoLogger() else NoOpKodoLogger

	private val identityStore: IdentityStore
	private val eventQueue: PersistentEventQueue
	private val stateMutex = Mutex()
	private val flushMutex = Mutex()
	private val sessionLock = KodoLock()
	private val enqueueLock = KodoLock()

	private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
		logger.log(KodoLogLevel.ERROR, "Uncaught exception in Kodo SDK coroutine", throwable)
	}
	private val clientJob = SupervisorJob(parentScope.coroutineContext[Job])
	private val clientScope = CoroutineScope(parentScope.coroutineContext + clientJob + exceptionHandler)
	private val enqueueJob = SupervisorJob(clientJob)
	private val enqueueScope = CoroutineScope(parentScope.coroutineContext + enqueueJob + exceptionHandler)
	private val profileJob = SupervisorJob(clientJob)
	private val profileScope = CoroutineScope(parentScope.coroutineContext + profileJob + exceptionHandler)

	private val emulatorFlag: Boolean

	private var defaultTrackingProperties: Map<String, Any?> = LinkedHashMap(config.defaultTrackingProperties)
	private var screenSnapshot: ScreenSnapshot = ScreenSnapshot()
	private var circuitBreaker: CircuitBreakerState = CircuitBreakerState.Closed()

	@Volatile
	private var sessionState: SessionState

	@Volatile
	private var isDraining: Boolean = false

	@Volatile
	private var isShutDown: Boolean = false

	init {
		require(!IngestValidator.containsControlCharacters(apiKey)) {
			"apiKey must not contain whitespace or control characters"
		}
		require(normalizedApiKey.isNotEmpty()) { "apiKey must not be blank" }
		require(normalizedApiKey.none { it.isWhitespace() }) {
			"apiKey must not contain whitespace or control characters"
		}

		val scopedStorage = ScopedKodoStorage(
			delegate = bindings.storage,
			scopePrefix = storageScopePrefix(normalizedApiKey, config.resolvedEndpoint(), config.storageNamespace),
		)
		identityStore = IdentityStore(
			storage = scopedStorage,
			uuidGenerator = bindings.uuidGenerator,
			disableUserIdStorage = config.disableUserIdStorage,
			anonymousIdOverride = config.anonymousIdOverride?.trim(),
			logger = logger,
		)
		eventQueue = PersistentEventQueue(
			storage = scopedStorage,
			maxQueueSize = config.maxQueueSize,
			logger = logger,
		)
		emulatorFlag = bindings.deviceInfoProvider.isEmulator()

		sessionState = SessionState.initial(
			enabled = config.enableSessionTracking,
			nowMs = bindings.clock.nowEpochMs(),
			nextSessionId = { bindings.uuidGenerator.randomUuid() },
		)

		wireLifecycleAndScheduling()
	}

	suspend fun track(
		event: String,
		properties: Map<String, Any?> = emptyMap(),
		options: TrackOptions = TrackOptions(),
	): KodoResult = track(TrackEvent(name = event, properties = properties, options = options))

	suspend fun track(request: TrackEvent): KodoResult {
		if (isShutDown) return KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
		if (config.blockEmulatorTracking && emulatorFlag) {
			return KodoResult.Dropped(DropReason.EMULATOR_BLOCKED, "Tracking is disabled on emulators")
		}

		val validated = when (val result = validateTrackRequest(request)) {
			is TrackValidation.Valid -> result
			is TrackValidation.Dropped -> return result.dropped
		}

		var shouldTriggerFlush = false
		val enqueueResult = stateMutex.withLock {
			if (isShutDown) return@withLock KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
			val prepared = prepareQueuedRecord(validated)
			if (prepared is PreparedRecord.Dropped) {
				return@withLock prepared.dropped
			}
			val record = (prepared as PreparedRecord.Ready).record
			if (!eventQueue.enqueue(record)) {
				return@withLock KodoResult.Dropped(DropReason.INVALID_PROPERTIES, "Failed to serialize event")
			}
			shouldTriggerFlush = eventQueue.size >= config.flushBatchSize
			KodoResult.Accepted
		}

		if (enqueueResult is KodoResult.Accepted && shouldTriggerFlush && !isShutDown && !isDraining) {
			clientScope.launch { flush() }
		}
		return enqueueResult
	}

	suspend fun trackBatch(events: List<TrackEvent>): List<KodoResult> {
		if (events.isEmpty()) return emptyList()
		if (isShutDown) {
			return events.map { KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down") }
		}
		if (config.blockEmulatorTracking && emulatorFlag) {
			return events.map { KodoResult.Dropped(DropReason.EMULATOR_BLOCKED, "Tracking is disabled on emulators") }
		}

		val upfrontResults = events.map { validateTrackRequest(it) }
		var shouldTriggerFlush = false

		val finalResults = stateMutex.withLock {
			if (isShutDown) {
				return@withLock events.map { KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down") }
			}
			val results = arrayOfNulls<KodoResult>(events.size)
			val readyIndices = ArrayList<Int>(events.size)
			val readyRecords = ArrayList<QueuedEventRecord>(events.size)

			for (index in upfrontResults.indices) {
				when (val upfront = upfrontResults[index]) {
					is TrackValidation.Dropped -> results[index] = upfront.dropped
					is TrackValidation.Valid -> {
						when (val prepared = prepareQueuedRecord(upfront)) {
							is PreparedRecord.Dropped -> results[index] = prepared.dropped
							is PreparedRecord.Ready -> {
								readyIndices.add(index)
								readyRecords.add(prepared.record)
							}
						}
					}
				}
			}

			if (readyRecords.isNotEmpty()) {
				val enqueued = eventQueue.enqueueAll(readyRecords)
				val batchResult = if (enqueued) {
					KodoResult.Accepted
				} else {
					KodoResult.Dropped(DropReason.INVALID_PROPERTIES, "Failed to serialize event batch")
				}
				for (idx in readyIndices) {
					results[idx] = batchResult
				}
				shouldTriggerFlush = enqueued && eventQueue.size >= config.flushBatchSize
			}

			results.map { it ?: KodoResult.Dropped(DropReason.INVALID_PROPERTIES, "Unknown error") }
		}

		if (shouldTriggerFlush && !isShutDown && !isDraining) {
			clientScope.launch { flush() }
		}
		return finalResults
	}

	suspend fun identify(
		userId: String? = null,
		properties: Map<String, Any?> = emptyMap(),
		externalId: String? = null,
		options: IdentifyOptions = IdentifyOptions(),
	): KodoResult = identify(
		IdentifyRequest(
			userId = userId,
			properties = properties,
			externalId = externalId,
			options = options,
		),
	)

	suspend fun identify(request: IdentifyRequest): KodoResult {
		return when (val prepared = prepareIdentify(request)) {
			is PreparedIdentify.Dropped -> prepared.dropped
			is PreparedIdentify.Ready -> deliverProfileUpsert(prepared.url, prepared.body)
		}
	}

	private suspend fun prepareIdentify(request: IdentifyRequest): PreparedIdentify {
		if (isShutDown) return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down"))
		if (config.blockEmulatorTracking && emulatorFlag) {
			return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.EMULATOR_BLOCKED, "Tracking is disabled on emulators"))
		}

		val normalizedUserId = when (val result = IngestValidator.normalizeId("userId", request.userId)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason))
			}
		}
		val normalizedExternalId = when (val result = IngestValidator.normalizeId("externalId", request.externalId)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason))
			}
		}

		if (normalizedUserId != null || normalizedExternalId != null) {
			val shutDownDuringPersist = stateMutex.withLock {
				if (isShutDown) return@withLock true
				if (normalizedUserId != null) {
					identityStore.updateUserId(normalizedUserId)
				}
				if (normalizedExternalId != null) {
					identityStore.updateExternalId(normalizedExternalId)
				}
				false
			}
			if (shutDownDuringPersist) {
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down"))
			}
		}

		val sanitizedProps = when (val result = PropertySanitizer.sanitize(request.properties)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				logger.log(KodoLogLevel.WARN, "Dropping identify due to invalid properties: ${result.reason}")
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.INVALID_PROPERTIES, result.reason))
			}
		}

		val includeDeviceData = request.options.enrichDeviceData ?: config.autoEnrich
		val deviceData = if (includeDeviceData) bindings.deviceInfoProvider.deviceData() else null
		val wireLocationData = request.options.locationData?.toWire()

		when (val sizeCheck = PropertySanitizer.validatePayloadSize(sanitizedProps, deviceData, wireLocationData)) {
			is ValidationResult.Valid -> Unit
			is ValidationResult.Invalid -> {
				logger.log(KodoLogLevel.WARN, "Dropping identify due to payload size: ${sizeCheck.reason}")
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.INVALID_PROPERTIES, sizeCheck.reason))
			}
		}

		if (!bindings.networkMonitor.isConnected()) {
			return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.OFFLINE, "No network connection"))
		}

		val preparedUpsert: WireProfileUpsert = stateMutex.withLock {
			if (isShutDown) return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down"))
			if (!bindings.networkMonitor.isConnected()) {
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.OFFLINE, "No network connection"))
			}

			val nowMs = bindings.clock.nowEpochMs()
			if (circuitBreaker.isOpenAt(nowMs)) {
				return PreparedIdentify.Dropped(KodoResult.Dropped(DropReason.CIRCUIT_OPEN, "Circuit breaker is open"))
			}

			WireProfileUpsert(
				userId = identityStore.userId,
				anonymousId = identityStore.anonymousId,
				externalId = identityStore.externalId,
				properties = sanitizedProps,
				locationData = wireLocationData,
				deviceData = deviceData,
				ignoreNullValues = request.options.ignoreNullValues,
			)
		}

		val locationEnrichment = request.options.locationEnrichment ?: config.effectiveLocationEnrichment()
		val url = config.resolveUrl(KodoConfig.ROUTE_PROFILE, locationEnrichment)
		val body = KodoJson.encodeToString(WireProfileUpsert.serializer(), preparedUpsert)
		return PreparedIdentify.Ready(url = url, body = body)
	}

	private suspend fun deliverProfileUpsert(url: String, body: String): KodoResult {
		if (isShutDown) return KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
		val outcome = postJson(url, body)

		return stateMutex.withLock {
			if (isShutDown) return@withLock KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
			when (outcome) {
				is DeliveryOutcome.Delivered -> {
					circuitBreaker = circuitBreaker.onSuccess()
					KodoResult.Accepted
				}
				is DeliveryOutcome.PermanentClientError -> {
					logger.log(KodoLogLevel.ERROR, "Profile identify rejected permanently (${outcome.statusCode}): ${outcome.reason}")
					KodoResult.Dropped(DropReason.PERMANENT_SERVER_ERROR, outcome.reason)
				}
				is DeliveryOutcome.RetryableFailure -> {
					logger.log(KodoLogLevel.WARN, "Profile identify failed (${outcome.reason})")
					circuitBreaker = circuitBreaker.onRetryableFailure(
						nowMs = bindings.clock.nowEpochMs(),
						maxConsecutiveFailures = config.maxConsecutiveFailures,
						cooldownMs = config.circuitBreakerCooldownMs,
					)
					KodoResult.Dropped(DropReason.DELIVERY_FAILED, outcome.reason)
				}
			}
		}
	}

	suspend fun trackScreenView(
		screenName: String,
		properties: Map<String, Any?> = emptyMap(),
	): KodoResult {
		if (isShutDown) return KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
		if (config.blockEmulatorTracking && emulatorFlag) {
			return KodoResult.Dropped(DropReason.EMULATOR_BLOCKED, "Tracking is disabled on emulators")
		}
		val normalizedScreen = screenName.trim()
		if (normalizedScreen.isEmpty()) {
			return KodoResult.Dropped(DropReason.INVALID_EVENT_NAME, "screenName is blank")
		}

		var shouldTriggerFlush = false
		val enqueueResult = stateMutex.withLock {
			if (isShutDown) return@withLock KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")

			val nowMs = bindings.clock.nowEpochMs()
			val transition = ScreenTracker.record(screenSnapshot, normalizedScreen, nowMs)
			val screenProps = LinkedHashMap<String, Any?>(properties.size + 3).apply {
				putAll(properties)
				put("screenName", normalizedScreen)
				if (transition.previousScreen != null) {
					put("previousScreen", transition.previousScreen)
				} else {
					remove("previousScreen")
				}
				if (transition.previousScreenTimeSeconds != null) {
					put("previousScreenTime", transition.previousScreenTimeSeconds)
				} else {
					remove("previousScreenTime")
				}
			}

			val validated = TrackValidation.Valid(
				name = EVENT_SCREEN_VIEW,
				properties = screenProps,
				options = TrackOptions(),
				optionUserId = null,
				optionExternalId = null,
				optionIdempotencyKey = null,
				wireLocationData = null,
			)
			val prepared = prepareQueuedRecord(validated, explicitNowMs = nowMs)
			if (prepared is PreparedRecord.Dropped) {
				return@withLock prepared.dropped
			}
			val record = (prepared as PreparedRecord.Ready).record
			if (!eventQueue.enqueue(record)) {
				return@withLock KodoResult.Dropped(DropReason.INVALID_PROPERTIES, "Failed to serialize event")
			}
			screenSnapshot = transition.snapshot
			shouldTriggerFlush = eventQueue.size >= config.flushBatchSize
			KodoResult.Accepted
		}

		if (enqueueResult is KodoResult.Accepted && shouldTriggerFlush && !isShutDown && !isDraining) {
			clientScope.launch { flush() }
		}
		return enqueueResult
	}

	suspend fun trackAppOpen(
		deepLink: String? = null,
		properties: Map<String, Any?> = emptyMap(),
	): KodoResult {
		val sanitizedDeepLink = DeepLinkSanitizer.sanitize(deepLink)
		val openProps = LinkedHashMap<String, Any?>(properties.size + 1).apply {
			putAll(properties)
			if (sanitizedDeepLink != null) {
				put("deepLink", sanitizedDeepLink)
			}
		}
		return track(EVENT_APP_OPEN, openProps)
	}

	suspend fun trackAppBackground(properties: Map<String, Any?> = emptyMap()): KodoResult {
		val nowMs = bindings.clock.nowEpochMs()
		val sessionDuration = sessionLock.withLock {
			sessionState.sessionDurationSecondsAt(nowMs)
		}
		val bgProps = LinkedHashMap<String, Any?>(properties.size + 1).apply {
			putAll(properties)
			if (sessionDuration != null) {
				put("sessionDuration", sessionDuration)
			}
		}
		return track(EVENT_APP_BACKGROUND, bgProps)
	}

	suspend fun flush(): FlushResult = flushMutex.withLock {
		flushLocked()
	}

	suspend fun reset() {
		if (isShutDown) return
		flushMutex.withLock {
			if (isShutDown) return@withLock
			flushLocked()
			stateMutex.withLock {
				if (isShutDown) return@withLock
				identityStore.reset()
				sessionLock.withLock {
					sessionState = sessionState.reset(
						nowMs = bindings.clock.nowEpochMs(),
						nextSessionId = { bindings.uuidGenerator.randomUuid() },
					)
				}
				screenSnapshot = ScreenSnapshot()
				circuitBreaker = CircuitBreakerState.Closed()
			}
		}
	}

	fun enqueueTrack(
		event: String,
		properties: Map<String, Any?> = emptyMap(),
		options: TrackOptions = TrackOptions(),
	) {
		launchEnqueue {
			track(event = event, properties = properties, options = options)
		}
	}

	fun enqueueTrack(request: TrackEvent) {
		launchEnqueue {
			track(request)
		}
	}

	fun enqueueIdentify(
		userId: String? = null,
		properties: Map<String, Any?> = emptyMap(),
		externalId: String? = null,
		options: IdentifyOptions = IdentifyOptions(),
	) {
		enqueueIdentify(
			IdentifyRequest(
				userId = userId,
				properties = properties,
				externalId = externalId,
				options = options,
			),
		)
	}

	fun enqueueIdentify(request: IdentifyRequest) {
		launchEnqueue {
			val prepared = prepareIdentify(request)
			if (prepared is PreparedIdentify.Ready && !isShutDown) {
				profileScope.launch {
					deliverProfileUpsert(prepared.url, prepared.body)
				}
			}
		}
	}

	fun enqueueScreenView(
		screenName: String,
		properties: Map<String, Any?> = emptyMap(),
	) {
		launchEnqueue {
			trackScreenView(screenName = screenName, properties = properties)
		}
	}

	fun enqueueTrackAppOpen(
		deepLink: String? = null,
		properties: Map<String, Any?> = emptyMap(),
	) {
		launchEnqueue {
			trackAppOpen(deepLink = deepLink, properties = properties)
		}
	}

	fun enqueueTrackAppBackground(properties: Map<String, Any?> = emptyMap()) {
		launchEnqueue {
			trackAppBackground(properties = properties)
		}
	}

	fun enqueueFlush() {
		if (isShutDown || isDraining) return
		clientScope.launch {
			flush()
		}
	}

	suspend fun setUserId(userId: String?): KodoResult {
		if (isShutDown) return KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
		val normalized = when (val result = IngestValidator.normalizeId("userId", userId)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> return KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason)
		}
		stateMutex.withLock {
			if (isShutDown) return@withLock KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
			identityStore.updateUserId(normalized)
			KodoResult.Accepted
		}.let { return it }
	}

	fun getUserId(): String? = identityStore.userId

	suspend fun setExternalId(externalId: String?): KodoResult {
		if (isShutDown) return KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
		val normalized = when (val result = IngestValidator.normalizeId("externalId", externalId)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> return KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason)
		}
		stateMutex.withLock {
			if (isShutDown) return@withLock KodoResult.Dropped(DropReason.SHUT_DOWN, "Client has been shut down")
			identityStore.updateExternalId(normalized)
			KodoResult.Accepted
		}.let { return it }
	}

	fun getExternalId(): String? = identityStore.externalId

	fun getAnonymousId(): String = identityStore.anonymousId

	fun getSessionId(): String? = sessionLock.withLock {
		val nowMs = bindings.clock.nowEpochMs()
		sessionState = sessionState.rotateIfExpired(
			nowMs = nowMs,
			timeoutMs = config.sessionTimeoutMs,
			nextSessionId = { bindings.uuidGenerator.randomUuid() },
		)
		sessionState.currentSessionIdOrNull()
	}

	suspend fun updateDefaultTrackingProperties(properties: Map<String, Any?>) {
		if (isShutDown) return
		stateMutex.withLock {
			if (isShutDown) return@withLock
			defaultTrackingProperties = LinkedHashMap(properties)
		}
	}

	fun getDeviceData(): Map<String, Any?> = PropertySanitizer.toPlainMap(bindings.deviceInfoProvider.deviceData())

	fun isEmulator(): Boolean = emulatorFlag

	suspend fun flushAndShutdown(
		timeoutMs: Long = DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS,
	): FlushResult {
		require(timeoutMs > 0L) { "timeoutMs must be > 0" }
		if (isShutDown) {
			val remaining = stateMutex.withLock { eventQueue.size }
			return FlushResult(0, 0, remaining, skippedReason = FlushSkipReason.SHUT_DOWN)
		}
		enqueueLock.withLock {
			isDraining = true
			enqueueJob.complete()
		}
		var flushResult: FlushResult? = null
		return try {
			val completed = withTimeoutOrNull(timeoutMs) {
				enqueueJob.join()
				profileJob.complete()
				flushResult = flushMutex.withLock {
					flushLocked()
				}
				profileJob.join()
				true
			}
			shutdown()
			if (completed != null) {
				flushResult ?: FlushResult(0, 0, stateMutex.withLock { eventQueue.size })
			} else {
				val completedFlush = flushResult
				if (completedFlush != null) {
					completedFlush.copy(
						skippedReason = completedFlush.skippedReason ?: FlushSkipReason.TIMEOUT,
						detail = completedFlush.detail ?: "Pending identify timed out after ${timeoutMs}ms",
					)
				} else {
					val remaining = stateMutex.withLock { eventQueue.size }
					FlushResult(
						deliveredCount = 0,
						droppedCount = 0,
						remainingCount = remaining,
						skippedReason = FlushSkipReason.TIMEOUT,
						detail = "Flush timed out after ${timeoutMs}ms",
					)
				}
			}
		} finally {
			shutdown()
		}
	}

	fun shutdown() {
		enqueueLock.withLock {
			isDraining = true
			enqueueJob.complete()
			profileJob.complete()
		}
		if (isShutDown) return
		isShutDown = true
		bindings.lifecycleMonitor.stop()
		bindings.networkMonitor.stop()
		clientJob.cancel()
		bindings.transport.close()
	}

	private fun launchEnqueue(block: suspend () -> Unit) {
		enqueueLock.withLock {
			if (isDraining || isShutDown) return
			enqueueScope.launch { block() }
		}
	}

	private suspend fun flushLocked(): FlushResult {
		if (isShutDown) {
			val remaining = stateMutex.withLock { eventQueue.size }
			return FlushResult(0, 0, remaining, skippedReason = FlushSkipReason.SHUT_DOWN)
		}
		if (!bindings.networkMonitor.isConnected()) {
			val remaining = stateMutex.withLock { eventQueue.size }
			return FlushResult(0, 0, remaining, skippedReason = FlushSkipReason.OFFLINE)
		}

		var deliveredCount = 0
		var droppedCount = 0
		var skippedReason: FlushSkipReason? = null
		var detail: String? = null

		while (true) {
			val nextBatch = stateMutex.withLock {
				if (isShutDown) {
					skippedReason = FlushSkipReason.SHUT_DOWN
					return@withLock null
				}
				val nowMs = bindings.clock.nowEpochMs()
				if (circuitBreaker.isOpenAt(nowMs)) {
					skippedReason = FlushSkipReason.CIRCUIT_OPEN
					return@withLock null
				}
				if (eventQueue.isEmpty()) {
					return@withLock null
				}
				eventQueue.peekContiguousBatch(config.flushBatchSize)
			} ?: break

			val stats = deliverBatch(nextBatch)
			deliveredCount += stats.deliveredCount
			droppedCount += stats.droppedCount
			if (stats.stopReason != null) {
				skippedReason = stats.stopReason
				detail = stats.detail
				break
			}
		}

		val remaining = stateMutex.withLock { eventQueue.size }
		return FlushResult(
			deliveredCount = deliveredCount,
			droppedCount = droppedCount,
			remainingCount = remaining,
			skippedReason = skippedReason,
			detail = detail,
		)
	}

	private suspend fun deliverBatch(batch: List<QueuedEntry>): BatchDeliveryStats {
		if (isShutDown) {
			return BatchDeliveryStats(stopReason = FlushSkipReason.SHUT_DOWN)
		}

		val batchLocationEnrichment = batch.first().record.locationEnrichment
		val batchPayload = WireIngestEventBatch(events = batch.map { it.record.event })
		val url = config.resolveUrl(KodoConfig.ROUTE_EVENT_INGEST_BATCH, batchLocationEnrichment)
		val body = KodoJson.encodeToString(WireIngestEventBatch.serializer(), batchPayload)
		val outcome = postJson(url, body)

		return when (outcome) {
			is DeliveryOutcome.Delivered -> {
				stateMutex.withLock {
					eventQueue.removeBySeqIds(batch.mapTo(HashSet(batch.size)) { it.seqId })
					circuitBreaker = circuitBreaker.onSuccess()
				}
				BatchDeliveryStats(deliveredCount = batch.size)
			}
			is DeliveryOutcome.PermanentClientError -> {
				if (batch.size == 1) {
					logger.log(
						KodoLogLevel.ERROR,
						"Dropping poison event '${batch.first().record.event.name}' after HTTP ${outcome.statusCode}: ${outcome.reason}",
					)
					stateMutex.withLock {
						eventQueue.removeBySeqIds(setOf(batch.first().seqId))
					}
					BatchDeliveryStats(droppedCount = 1)
				} else {
					logger.log(
						KodoLogLevel.WARN,
						"Bisecting batch of ${batch.size} event(s) after HTTP ${outcome.statusCode}: ${outcome.reason}",
					)
					val mid = batch.size / 2
					val leftStats = deliverBatch(batch.subList(0, mid))
					if (leftStats.stopReason != null) {
						return leftStats
					}
					val canContinue = stateMutex.withLock {
						!isShutDown && !circuitBreaker.isOpenAt(bindings.clock.nowEpochMs())
					}
					if (!canContinue) {
						val reason = if (isShutDown) FlushSkipReason.SHUT_DOWN else FlushSkipReason.CIRCUIT_OPEN
						return leftStats.copy(stopReason = reason)
					}
					val rightStats = deliverBatch(batch.subList(mid, batch.size))
					BatchDeliveryStats(
						deliveredCount = leftStats.deliveredCount + rightStats.deliveredCount,
						droppedCount = leftStats.droppedCount + rightStats.droppedCount,
						stopReason = rightStats.stopReason,
						detail = rightStats.detail,
					)
				}
			}
			is DeliveryOutcome.RetryableFailure -> {
				logger.log(
					KodoLogLevel.WARN,
					"Retrying batch of ${batch.size} event(s) later after ${outcome.reason}",
				)
				stateMutex.withLock {
					circuitBreaker = circuitBreaker.onRetryableFailure(
						nowMs = bindings.clock.nowEpochMs(),
						maxConsecutiveFailures = config.maxConsecutiveFailures,
						cooldownMs = config.circuitBreakerCooldownMs,
					)
				}
				BatchDeliveryStats(
					stopReason = FlushSkipReason.DELIVERY_FAILED,
					detail = outcome.reason,
				)
			}
		}
	}

	private fun validateTrackRequest(request: TrackEvent): TrackValidation {
		val validatedName = when (val result = IngestValidator.validateEventName(request.name)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				logger.log(KodoLogLevel.WARN, "Dropping event due to invalid name: ${result.reason}")
				return TrackValidation.Dropped(KodoResult.Dropped(DropReason.INVALID_EVENT_NAME, result.reason))
			}
		}
		val optionUserId = when (val result = IngestValidator.normalizeId("userId", request.options.userId)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				return TrackValidation.Dropped(KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason))
			}
		}
		val optionExternalId = when (val result = IngestValidator.normalizeId("externalId", request.options.externalId)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				return TrackValidation.Dropped(KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason))
			}
		}
		val optionIdempotencyKey = when (
			val result = IngestValidator.normalizeId("idempotencyKey", request.options.idempotencyKey)
		) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				return TrackValidation.Dropped(KodoResult.Dropped(DropReason.INVALID_IDENTITY, result.reason))
			}
		}
		return TrackValidation.Valid(
			name = validatedName,
			properties = request.properties,
			options = request.options,
			optionUserId = optionUserId,
			optionExternalId = optionExternalId,
			optionIdempotencyKey = optionIdempotencyKey,
			wireLocationData = request.options.locationData?.toWire(),
		)
	}

	private fun prepareQueuedRecord(
		validated: TrackValidation.Valid,
		explicitNowMs: Long? = null,
	): PreparedRecord {
		val mergedProps = PropertySanitizer.merge(defaultTrackingProperties, validated.properties)
		val sanitizedProps = when (val result = PropertySanitizer.sanitize(mergedProps)) {
			is ValidationResult.Valid -> result.value
			is ValidationResult.Invalid -> {
				logger.log(KodoLogLevel.WARN, "Dropping event '${validated.name}' due to invalid properties: ${result.reason}")
				return PreparedRecord.Dropped(KodoResult.Dropped(DropReason.INVALID_PROPERTIES, result.reason))
			}
		}

		val includeDeviceData = validated.options.enrichDeviceData ?: config.autoEnrich
		val deviceData = if (includeDeviceData) bindings.deviceInfoProvider.deviceData() else null

		when (val sizeCheck = PropertySanitizer.validatePayloadSize(sanitizedProps, deviceData, validated.wireLocationData)) {
			is ValidationResult.Valid -> Unit
			is ValidationResult.Invalid -> {
				logger.log(KodoLogLevel.WARN, "Dropping event '${validated.name}' due to payload size: ${sizeCheck.reason}")
				return PreparedRecord.Dropped(KodoResult.Dropped(DropReason.INVALID_PROPERTIES, sizeCheck.reason))
			}
		}

		val nowMs = explicitNowMs ?: bindings.clock.nowEpochMs()
		val currentSessionId = sessionLock.withLock {
			sessionState = sessionState.touch(
				nowMs = nowMs,
				timeoutMs = config.sessionTimeoutMs,
				nextSessionId = { bindings.uuidGenerator.randomUuid() },
			)
			sessionState.currentSessionIdOrNull()
		}

		val wireEvent = WireIngestEvent(
			timestamp = validated.options.timestamp ?: nowMs,
			userId = validated.optionUserId ?: identityStore.userId,
			anonymousId = identityStore.anonymousId,
			externalId = validated.optionExternalId ?: identityStore.externalId,
			sessionId = currentSessionId,
			name = validated.name,
			properties = sanitizedProps,
			deviceData = deviceData,
			idempotencyKey = validated.optionIdempotencyKey ?: bindings.uuidGenerator.randomUuid(),
			locationData = validated.wireLocationData,
		)
		val record = QueuedEventRecord(
			event = wireEvent,
			locationEnrichment = validated.options.locationEnrichment ?: config.effectiveLocationEnrichment(),
		)
		return PreparedRecord.Ready(record)
	}

	private fun wireLifecycleAndScheduling() {
		bindings.lifecycleMonitor.start(
			onForeground = {
				if (!isShutDown && !isDraining && AutoCaptureEvent.APP_OPENS in config.autoCapture) {
					launchEnqueue { trackAppOpen() }
				}
			},
			onBackground = { onComplete ->
				if (isShutDown || isDraining) {
					onComplete()
				} else {
					clientScope.launch {
						try {
							if (AutoCaptureEvent.APP_BACKGROUND in config.autoCapture) {
								trackAppBackground()
							}
							flush()
						} finally {
							onComplete()
						}
					}
				}
			},
		)

		bindings.networkMonitor.start(
			onConnected = {
				if (!isShutDown && !isDraining) {
					clientScope.launch { flush() }
				}
			},
		)

		if (config.flushIntervalMs > 0L) {
			clientScope.launch {
				while (isActive) {
					delay(config.flushIntervalMs)
					flush()
				}
			}
		}

		if (AutoCaptureEvent.APP_OPENS in config.autoCapture) {
			launchEnqueue { trackAppOpen() }
		}
	}

	private suspend fun postJson(
		url: String,
		body: String,
	): DeliveryOutcome {
		val safeUrl = DeepLinkSanitizer.sanitize(url) ?: url
		val request = HttpRequest(
			url = url,
			headers = mapOf(
				"Authorization" to "Bearer $normalizedApiKey",
				"Content-Type" to "application/json",
			),
			body = body,
		)
		return try {
			val response = bindings.transport.post(request)
			logger.log(KodoLogLevel.DEBUG, "POST $safeUrl -> HTTP ${response.statusCode}")
			DeliveryOutcome.fromHttpStatus(response.statusCode, response.body)
		} catch (ex: CancellationException) {
			throw ex
		} catch (ex: Exception) {
			logger.log(KodoLogLevel.WARN, "Network failure during POST $safeUrl", ex)
			DeliveryOutcome.RetryableFailure(
				statusCode = null,
				reason = ex.message?.takeIf { it.isNotBlank() } ?: (ex::class.simpleName ?: "network_error"),
			)
		}
	}

	private sealed interface TrackValidation {
		data class Valid(
			val name: String,
			val properties: Map<String, Any?>,
			val options: TrackOptions,
			val optionUserId: String?,
			val optionExternalId: String?,
			val optionIdempotencyKey: String?,
			val wireLocationData: WireGeoLocation?,
		) : TrackValidation

		data class Dropped(
			val dropped: KodoResult.Dropped,
		) : TrackValidation
	}

	private sealed interface PreparedRecord {
		data class Ready(
			val record: QueuedEventRecord,
		) : PreparedRecord

		data class Dropped(
			val dropped: KodoResult.Dropped,
		) : PreparedRecord
	}

	private sealed interface PreparedIdentify {
		data class Ready(
			val url: String,
			val body: String,
		) : PreparedIdentify

		data class Dropped(
			val dropped: KodoResult.Dropped,
		) : PreparedIdentify
	}

	private data class BatchDeliveryStats(
		val deliveredCount: Int = 0,
		val droppedCount: Int = 0,
		val stopReason: FlushSkipReason? = null,
		val detail: String? = null,
	)

	companion object {
		const val EVENT_SCREEN_VIEW = "screen_view"
		const val EVENT_APP_OPEN = "app_open"
		const val EVENT_APP_BACKGROUND = "app_background"
		const val DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS = 5_000L

		fun create(
			apiKey: String,
			platformContext: KodoPlatformContext,
			config: KodoConfig = KodoConfig(),
		): KodoClient {
			val bindings = createPlatformBindings(platformContext)
			val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
			return KodoClient(
				apiKey = apiKey,
				config = config,
				bindings = bindings,
				parentScope = scope,
			)
		}
	}
}
