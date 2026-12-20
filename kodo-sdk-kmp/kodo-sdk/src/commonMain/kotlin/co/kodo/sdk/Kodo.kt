package co.kodo.sdk

import co.kodo.sdk.internal.KodoLock
import co.kodo.sdk.internal.withLock
import kotlin.concurrent.Volatile

object Kodo {
	private val NOT_INITIALIZED = KodoResult.Dropped(
		reason = DropReason.NOT_INITIALIZED,
		detail = "Kodo SDK has not been initialized",
	)

	private val lifecycleLock = KodoLock()

	@Volatile
	private var activeClient: KodoClient? = null

	fun initialize(
		apiKey: String,
		platformContext: KodoPlatformContext,
		config: KodoConfig = KodoConfig(),
	): KodoClient = lifecycleLock.withLock {
		val previous = activeClient
		activeClient = null
		previous?.shutdown()
		val created = KodoClient.create(
			apiKey = apiKey,
			platformContext = platformContext,
			config = config,
		)
		activeClient = created
		created
	}

	internal fun initializeWithClient(client: KodoClient): KodoClient = lifecycleLock.withLock {
		val previous = activeClient
		activeClient = client
		if (previous !== client) {
			previous?.shutdown()
		}
		client
	}

	fun isInitialized(): Boolean = activeClient != null

	fun clientOrNull(): KodoClient? = activeClient

	suspend fun flushAndShutdown(
		timeoutMs: Long = KodoClient.DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS,
	): FlushResult {
		require(timeoutMs > 0L) { "timeoutMs must be > 0" }
		val previous = lifecycleLock.withLock {
			val current = activeClient
			activeClient = null
			current
		} ?: return FlushResult(0, 0, 0, skippedReason = FlushSkipReason.NOT_INITIALIZED)
		return previous.flushAndShutdown(timeoutMs)
	}

	fun shutdown() {
		lifecycleLock.withLock {
			val previous = activeClient
			activeClient = null
			previous?.shutdown()
		}
	}

	suspend fun track(
		event: String,
		properties: Map<String, Any?> = emptyMap(),
		options: TrackOptions = TrackOptions(),
	): KodoResult = activeClient?.track(event, properties, options) ?: NOT_INITIALIZED

	suspend fun track(request: TrackEvent): KodoResult = activeClient?.track(request) ?: NOT_INITIALIZED

	suspend fun trackBatch(events: List<TrackEvent>): List<KodoResult> =
		activeClient?.trackBatch(events) ?: events.map { NOT_INITIALIZED }

	suspend fun identify(
		userId: String? = null,
		properties: Map<String, Any?> = emptyMap(),
		externalId: String? = null,
		options: IdentifyOptions = IdentifyOptions(),
	): KodoResult = activeClient?.identify(userId, properties, externalId, options) ?: NOT_INITIALIZED

	suspend fun identify(request: IdentifyRequest): KodoResult = activeClient?.identify(request) ?: NOT_INITIALIZED

	suspend fun trackScreenView(
		screenName: String,
		properties: Map<String, Any?> = emptyMap(),
	): KodoResult = activeClient?.trackScreenView(screenName, properties) ?: NOT_INITIALIZED

	suspend fun trackAppOpen(
		deepLink: String? = null,
		properties: Map<String, Any?> = emptyMap(),
	): KodoResult = activeClient?.trackAppOpen(deepLink, properties) ?: NOT_INITIALIZED

	suspend fun trackAppBackground(properties: Map<String, Any?> = emptyMap()): KodoResult =
		activeClient?.trackAppBackground(properties) ?: NOT_INITIALIZED

	suspend fun flush(): FlushResult = activeClient?.flush()
		?: FlushResult(0, 0, 0, skippedReason = FlushSkipReason.NOT_INITIALIZED)

	suspend fun reset() {
		activeClient?.reset()
	}

	fun enqueueTrack(
		event: String,
		properties: Map<String, Any?> = emptyMap(),
		options: TrackOptions = TrackOptions(),
	) {
		activeClient?.enqueueTrack(event, properties, options)
	}

	fun enqueueTrack(request: TrackEvent) {
		activeClient?.enqueueTrack(request)
	}

	fun enqueueIdentify(
		userId: String? = null,
		properties: Map<String, Any?> = emptyMap(),
		externalId: String? = null,
		options: IdentifyOptions = IdentifyOptions(),
	) {
		activeClient?.enqueueIdentify(userId, properties, externalId, options)
	}

	fun enqueueIdentify(request: IdentifyRequest) {
		activeClient?.enqueueIdentify(request)
	}

	fun enqueueScreenView(
		screenName: String,
		properties: Map<String, Any?> = emptyMap(),
	) {
		activeClient?.enqueueScreenView(screenName, properties)
	}

	fun enqueueTrackAppOpen(
		deepLink: String? = null,
		properties: Map<String, Any?> = emptyMap(),
	) {
		activeClient?.enqueueTrackAppOpen(deepLink, properties)
	}

	fun enqueueTrackAppBackground(properties: Map<String, Any?> = emptyMap()) {
		activeClient?.enqueueTrackAppBackground(properties)
	}

	fun enqueueFlush() {
		activeClient?.enqueueFlush()
	}

	suspend fun setUserId(userId: String?): KodoResult = activeClient?.setUserId(userId) ?: NOT_INITIALIZED

	fun getUserId(): String? = activeClient?.getUserId()

	suspend fun setExternalId(externalId: String?): KodoResult = activeClient?.setExternalId(externalId) ?: NOT_INITIALIZED

	fun getExternalId(): String? = activeClient?.getExternalId()

	fun getAnonymousId(): String? = activeClient?.getAnonymousId()

	fun getSessionId(): String? = activeClient?.getSessionId()

	suspend fun updateDefaultTrackingProperties(properties: Map<String, Any?>) {
		activeClient?.updateDefaultTrackingProperties(properties)
	}

	fun getDeviceData(): Map<String, Any?>? = activeClient?.getDeviceData()

	fun isEmulator(): Boolean = activeClient?.isEmulator() ?: false
}
