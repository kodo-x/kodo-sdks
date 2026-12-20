# Kodo Kotlin Multiplatform SDK

The `co.kodo:kodo-sdk` library is Kodo's unified Kotlin Multiplatform SDK for mobile and JVM applications. V1 ships event tracking, profile identification, session tracking, offline queue persistence, and device enrichment, establishing a single `Kodo` / `KodoClient` lifecycle that V2 push notifications and future mobile capabilities build on without breaking integrations.

## Supported targets

- Android (`minSdk = 24`, `compileSdk = 35`, JVM 11 bytecode)
- JVM (JVM 11 bytecode)
- iOS (`iosArm64`, `iosSimulatorArm64`, `iosX64`, packaged as static `KodoSDK.xcframework`)
- macOS (`macosArm64`)

## Quickstart

### Shared Kotlin Multiplatform code

Add the dependency to `commonMain`:

```kotlin
kotlin {
	sourceSets {
		commonMain.dependencies {
			implementation("co.kodo:kodo-sdk:0.1.0")
		}
	}
}
```

Initialize the singleton facade once during app startup and call suspend or fire-and-forget methods from shared code:

```kotlin
import co.kodo.sdk.Kodo
import co.kodo.sdk.KodoConfig
import co.kodo.sdk.KodoPlatformContext
import co.kodo.sdk.KodoRegion

fun initKodo(platformContext: KodoPlatformContext) {
	Kodo.initialize(
		apiKey = "your_api_key",
		platformContext = platformContext,
		config = KodoConfig(
			region = KodoRegion.AU,
			debugMode = false,
		),
	)
}

suspend fun trackPurchase(orderId: String, amount: Double) {
	Kodo.identify(
		userId = "user-123",
		properties = mapOf("firstName" to "Ada"),
	)
	Kodo.track(
		event = "ticket_purchased",
		properties = mapOf("orderId" to orderId, "amount" to amount),
	)
	Kodo.flush()
}
```

### Android

Pass an Android `Context` to `KodoPlatformContext`. The SDK retains only `applicationContext` (falling back to the provided context when `applicationContext` is null).

```kotlin
class App : Application() {
	override fun onCreate() {
		super.onCreate()
		Kodo.initialize(
			apiKey = BuildConfig.KODO_API_KEY,
			platformContext = KodoPlatformContext(this),
		)
	}
}
```

### iOS (Kotlin or Swift)

Create `KodoPlatformContext()` with no arguments (or pass an optional `userDefaultsSuiteName` for app-group storage) from Kotlin `iosMain` or Swift via the `KodoSDK` XCFramework. `KodoConfig`, `TrackOptions`, `IdentifyOptions`, and `GeoLocation` each expose a zero-argument initializer for Swift callers:

```swift
import KodoSDK

Kodo.shared.initialize(
	apiKey: apiKey,
	platformContext: KodoPlatformContext(),
	config: KodoConfig()
)

Kodo.shared.enqueueTrack(
	event: "ticket_viewed",
	properties: ["eventId": "evt_123"],
	options: TrackOptions()
)
```

### JVM

Create `KodoPlatformContext()` with no arguments. The JVM binding uses thread-safe in-memory storage and does not persist queued events or identities across JVM restarts. Call `flushAndShutdown()` before process exit so queued events drain before the client closes; synchronous `shutdown()` cancels pending work without flushing and drops unpersisted in-memory events.

```kotlin
val client = KodoClient.create(
	apiKey = System.getenv("KODO_API_KEY"),
	platformContext = KodoPlatformContext(),
)
```

## Configuration options

`KodoConfig` controls endpoints, batching, offline storage, session timeouts, enrichment, and retry protection.

| Option | Default | Description |
| --- | --- | --- |
| `region` | `KodoRegion.AU` | Selects `https://integration.api.kodo.co` (`AU`) or `https://us.integration.api.kodo.co` (`US`). |
| `endpoint` | `null` | Overrides the regional base URL. Must use `http://` or `https://` with a host and no query or fragment. |
| `pathOverrides` | `emptyMap()` | Overrides `"event/ingest/batch"` or `"profile"` with relative paths or `http://`/`https://` URLs. |
| `flushBatchSize` | `10` | Maximum events per batch request. Valid range is 1 through 50. |
| `flushIntervalMs` | `30_000L` | Interval in milliseconds between background flushes. Set to `0L` to disable periodic flushes. |
| `maxQueueSize` | `1_000` | Maximum queued offline events. Oldest events drop first when the queue or 512 KB storage budget is exceeded. |
| `enableSessionTracking` | `true` | Attaches a `sessionId` to tracked events and records `sessionDuration` on app background. |
| `sessionTimeoutMs` | `300_000L` | Inactivity timeout in milliseconds before rotating `sessionId`. Set to `0L` to disable inactivity rotation. |
| `autoEnrich` | `true` | Controls default device metadata attachment and default `locationEnrichment` when not explicitly overridden. |
| `locationEnrichment` | `null` | Default value for the `locationEnrichment` query parameter. Falls back to `autoEnrich` when `null`. |
| `autoCapture` | `APP_OPENS`, `APP_BACKGROUND` | Enables automatic `app_open` and `app_background` lifecycle events. |
| `defaultTrackingProperties` | `emptyMap()` | Properties merged under every event. Per-event properties win on key collisions. |
| `disableUserIdStorage` | `false` | Keeps `userId` in memory only and clears any previously stored `userId`. |
| `anonymousIdOverride` | `null` | Overrides the generated anonymous identifier. Must be a valid non-reserved ASCII identifier. |
| `storageNamespace` | `null` | Optional stable storage namespace (up to 128 characters, no control characters). By default storage is isolated per `(apiKey, endpoint)`; set a stable `storageNamespace` to retain `anonymousId`, `userId`, `externalId`, and queued events across API-key rotations or endpoint changes. |
| `blockEmulatorTracking` | `false` | Drops `track` and `identify` calls on emulators or simulators when set to `true`. |
| `maxConsecutiveFailures` | `5` | Retryable failures required before opening the circuit breaker. |
| `circuitBreakerCooldownMs` | `60_000L` | Cooldown window in milliseconds while the circuit breaker stays open. |
| `debugMode` | `false` | Enables console logging when `logger` is not set. API keys, `Authorization` headers, and URL queries are never logged. |
| `logger` | `null` | Custom `KodoLogger` implementation. |

Per-call `TrackOptions` and `IdentifyOptions` also accept `enrichDeviceData: Boolean?` (falling back to `config.autoEnrich`) and `locationEnrichment: Boolean?` (falling back to `config.locationEnrichment ?: config.autoEnrich`).

## Core methods

`Kodo` and `KodoClient` expose the same root API:

- `track(event, properties, options)` and `track(request)` enqueue a validated event and return `KodoResult`.
- `trackBatch(events)` validates and enqueues a list of `TrackEvent` items in one atomic queue update.
- `identify(userId, properties, externalId, options)` and `identify(request)` validate and persist non-null `userId` and `externalId` immediately so subsequent `track()` calls include them even when offline, when the circuit breaker is open, or when profile properties fail validation, then send a profile upsert to `POST /profile`.
- `trackScreenView(screenName, properties)` records `screen_view` with `screenName`, `previousScreen`, and `previousScreenTime` (in seconds).
- `trackAppOpen(deepLink, properties)` records `app_open` with `deepLink` stripped of userinfo, query strings, and fragments.
- `trackAppBackground(properties)` records `app_background` with `sessionDuration` (in seconds) when session tracking is enabled.
- `enqueueTrack(...)`, `enqueueIdentify(...)`, `enqueueScreenView(...)`, `enqueueTrackAppOpen(...)`, `enqueueTrackAppBackground(...)`, and `enqueueFlush()` launch non-suspending calls and return `Unit`.
- `flush()` drains queued events in FIFO order and returns `FlushResult(deliveredCount, droppedCount, remainingCount, skippedReason, detail)` where `skippedReason` is a `FlushSkipReason?`.
- `flushAndShutdown(timeoutMs)` waits for pending `enqueue*` operations and flushes queued events up to `timeoutMs` (default `5_000L` ms) before shutting down the client, returning `FlushResult` (`FlushSkipReason.TIMEOUT` if draining or flushing times out). Prefer `flushAndShutdown()` in JVM and coroutine callers; synchronous `shutdown()` cancels work without flushing and drops unpersisted in-memory events on JVM.
- `reset()` attempts to flush pending events, clears `userId` and `externalId`, and rotates `anonymousId` and `sessionId`. Any undelivered pre-logout events stay queued with their original identity for delivery on the next successful flush.
- `updateDefaultTrackingProperties(properties)` replaces the entire map of default tracking properties for subsequent events.
- `setUserId`, `getUserId`, `setExternalId`, `getExternalId`, `getAnonymousId`, `getSessionId`, `getDeviceData()` (`Map<String, Any?>`), `isEmulator`, and `shutdown()` manage client state and lifecycle.

## Parity and deliberate fixes compared to `@kodo-x/analytics-react-native`

This SDK matches `@kodo-x/analytics-react-native` and `@kodo-x/analytics-browser` on regional endpoints, authentication headers, wire payloads, property merging, deep-link sanitization, session rotation, enrichment controls, and circuit breaking. It includes four deliberate fixes:

1. Per-event `locationEnrichment` preservation. Each queued event stores its own `locationEnrichment` flag, and `flush()` splits contiguous batches by that flag instead of applying one flag to the entire queue.
2. Poison-event isolation. HTTP `400`, `413`, and `422` responses bisect multi-event batches so a single rejected event is dropped while valid siblings are delivered. HTTP `401`, `403`, `404`, `408`, `429`, `5xx`, `3xx`, and network errors retain the batch at the front of the queue in FIFO order and advance the circuit breaker.
3. Emulator tracking enabled by default. `blockEmulatorTracking` defaults to `false` so QA simulators send events with `deviceData.isEmulator = true` unless explicitly blocked.
4. Non-blocking concurrent flushing. Network I/O never blocks concurrent `track()` calls, and sent entries are removed by internal sequence number so duplicate caller idempotency keys never drop newer events.

## V2 push notification roadmap

V1 covers event tracking and profile identification on `Kodo` and `KodoClient`. V2 adds push notification device registration on the same SDK lifecycle without breaking V1 callers:

- Public API additions on `Kodo` and `KodoClient`: `registerPushToken(token: String, provider: PushProvider, options: PushRegistrationOptions)` and `unregisterPushToken(token: String)`.
- Platform integration: Android apps pass the Firebase Cloud Messaging token from `FirebaseMessagingService.onNewToken`; iOS apps pass the APNs device token hex string from `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`. Keeping FCM and APNs registration callbacks outside the core SDK avoids pulling Firebase dependencies into apps that do not use push notifications.
- Transport and persistence: Reuse the SDK's HTTP transport, persistent storage, and circuit breaker so token registration retries when the device is offline and re-registers automatically after `identify()` or `reset()`.
- Backend wire contract: Target a dedicated device-token registration endpoint scoped to `profiles:write`, associating `(anonymousId, userId, externalId, pushToken, platform, appId, environment)` on the member profile.

## Local build and publishing

Run verification from `kodo-sdk-kmp/`:

```bash
./gradlew :kodo-sdk:jvmTest \
	:kodo-sdk:compileKotlinMacosArm64 \
	:kodo-sdk:compileTestKotlinMacosArm64 \
	:kodo-sdk:compileKotlinIosArm64 \
	:kodo-sdk:compileKotlinIosSimulatorArm64 \
	:kodo-sdk:compileKotlinIosX64 \
	:kodo-sdk:compileTestKotlinIosSimulatorArm64 \
	--no-daemon
```

On macOS with Xcode installed, run the Apple native tests and build the XCFramework:

```bash
./gradlew -Pkodo.enableAndroid=false \
	:kodo-sdk:macosArm64Test \
	:kodo-sdk:iosSimulatorArm64Test \
	:kodo-sdk:assembleKodoSDKXCFramework \
	--no-daemon
```

Pass `-Pkodo.enableAndroid=true` (or set `ANDROID_HOME` / `ANDROID_SDK_ROOT`) to enable the Android KMP library target. Publish artifacts to your local Maven repository without GPG signing:

```bash
./gradlew :kodo-sdk:publishToMavenLocal --no-daemon
```

## Publishing to Maven Central

Releases are published through `.github/workflows/kodo-sdk-kmp-release.yml` using `com.vanniktech.maven.publish.base`.

1. Update `VERSION_NAME` in `gradle.properties` and `SDK_VERSION` in `kodo-sdk/src/commonMain/kotlin/co/kodo/sdk/internal/PlatformPorts.kt` to the same version.
2. Push a tag matching `kodo-sdk-v<version>`, such as `kodo-sdk-v0.1.0`. The release workflow verifies that `VERSION_NAME`, `SDK_VERSION`, and the tag match before running multiplatform tests, publishing all targets to Maven Central, and attaching `KodoSDK-<version>.xcframework.zip` and its `.sha256` checksum to the GitHub Release.
3. For a manual staging upload without automatic release, run the **Kodo SDK (KMP) Release** workflow via `workflow_dispatch` from `main` or a `kodo-sdk-v*` tag. `automatic_release` defaults to `false`, and staging runs skip publishing a GitHub Release. Set `automatic_release` to `true` (along with `publish_github_release`) for a full manual release.

Configure these GitHub Actions secrets once before releasing: `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_IN_MEMORY_KEY`, and optionally `SIGNING_IN_MEMORY_KEY_ID` and `SIGNING_IN_MEMORY_KEY_PASSWORD`.
