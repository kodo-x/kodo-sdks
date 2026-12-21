package co.kodo.sdk

import co.kodo.sdk.internal.DeliveryOutcome
import co.kodo.sdk.internal.IngestValidator
import co.kodo.sdk.internal.ScreenSnapshot
import co.kodo.sdk.internal.ScreenTracker
import co.kodo.sdk.internal.ValidationResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class IngestValidatorTest {

	@Test
	fun validatesEventNamesAgainstWireBounds() {
		assertEquals(
			ValidationResult.Valid("ticket_purchased"),
			IngestValidator.validateEventName("ticket_purchased"),
		)
		assertEquals(
			ValidationResult.Valid("Ticket Purchased"),
			IngestValidator.validateEventName("Ticket Purchased"),
		)
		assertEquals(
			ValidationResult.Valid("a".repeat(255)),
			IngestValidator.validateEventName("a".repeat(255)),
		)
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName(""))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("   "))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("null"))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("undefined"))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("a".repeat(256)))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("bad\u0007name"))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("bad\\name"))
		assertIs<ValidationResult.Invalid>(IngestValidator.validateEventName("ticket_🎉"))
	}

	@Test
	fun normalizesIdsAllowsEmailsAndRejectsReservedAnonAndNonAscii() {
		assertNull(assertIs<ValidationResult.Valid<String?>>(IngestValidator.normalizeId("userId", null)).value)
		assertNull(assertIs<ValidationResult.Valid<String?>>(IngestValidator.normalizeId("userId", "   ")).value)
		assertNull(assertIs<ValidationResult.Valid<String?>>(IngestValidator.normalizeId("userId", "null")).value)
		assertNull(assertIs<ValidationResult.Valid<String?>>(IngestValidator.normalizeId("userId", "undefined")).value)

		assertEquals(
			"attendee@example.com",
			assertIs<ValidationResult.Valid<String?>>(
				IngestValidator.normalizeId("userId", "attendee@example.com"),
			).value,
		)

		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("anonymousId", "anon", isAnonymousId = true))
		assertEquals(
			"anon",
			assertIs<ValidationResult.Valid<String?>>(IngestValidator.normalizeId("userId", "anon", isAnonymousId = false)).value,
		)

		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("userId", "user with space"))
		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("userId", "user\u00e9"))
		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("anonymousId", "anon space", isAnonymousId = true))
		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("userId", "x".repeat(256)))
		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("externalId", "id\n1"))
		assertIs<ValidationResult.Invalid>(IngestValidator.normalizeId("sessionId", "id\\1"))
	}

	@Test
	fun classifiesHttpStatusesIntoDeliveryOutcomes() {
		assertIs<DeliveryOutcome.Delivered>(DeliveryOutcome.fromHttpStatus(200))
		assertIs<DeliveryOutcome.Delivered>(DeliveryOutcome.fromHttpStatus(204))
		assertIs<DeliveryOutcome.PermanentClientError>(DeliveryOutcome.fromHttpStatus(400, "invalid event"))
		assertIs<DeliveryOutcome.PermanentClientError>(DeliveryOutcome.fromHttpStatus(413, "payload too large"))
		assertIs<DeliveryOutcome.PermanentClientError>(DeliveryOutcome.fromHttpStatus(422, "unprocessable"))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(302))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(307))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(401))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(403))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(404))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(408))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(429))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(500))
		assertIs<DeliveryOutcome.RetryableFailure>(DeliveryOutcome.fromHttpStatus(503))
	}

	@Test
	fun tracksScreenTransitionsWithoutDuplicatingSameScreen() {
		var snap = ScreenSnapshot()
		val t1 = ScreenTracker.record(snap, "Home", nowMs = 1_000L)
		snap = t1.snapshot
		assertEquals(ScreenSnapshot(currentScreen = "Home", previousScreen = null, currentScreenEnteredAtMs = 1_000L), snap)
		assertNull(t1.previousScreenTimeSeconds)

		val t2 = ScreenTracker.record(snap, "Home", nowMs = 5_000L)
		snap = t2.snapshot
		assertEquals(ScreenSnapshot(currentScreen = "Home", previousScreen = null, currentScreenEnteredAtMs = 1_000L), snap)
		assertNull(t2.previousScreenTimeSeconds)

		val t3 = ScreenTracker.record(snap, "Checkout", nowMs = 13_000L)
		snap = t3.snapshot
		assertEquals(ScreenSnapshot(currentScreen = "Checkout", previousScreen = "Home", currentScreenEnteredAtMs = 13_000L), snap)
		assertEquals(12L, t3.previousScreenTimeSeconds)
	}
}
