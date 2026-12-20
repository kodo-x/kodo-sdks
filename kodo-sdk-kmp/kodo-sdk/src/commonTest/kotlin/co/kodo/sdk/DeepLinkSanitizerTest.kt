package co.kodo.sdk

import co.kodo.sdk.internal.DeepLinkSanitizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeepLinkSanitizerTest {

	@Test
	fun stripsQueryAndFragmentFromStandardHttpsUrl() {
		assertEquals(
			"https://events.example.com/tickets/123",
			DeepLinkSanitizer.sanitize("https://events.example.com/tickets/123?token=secret&utm_source=email#seat-map"),
		)
	}

	@Test
	fun stripsUserInfoFromAuthorityWhilePreservingAtSignInPath() {
		assertEquals(
			"https://events.example.com/tickets/123",
			DeepLinkSanitizer.sanitize("https://user:secret@events.example.com/tickets/123?token=abc#top"),
		)
		assertEquals(
			"https://events.example.com/tickets/123",
			DeepLinkSanitizer.sanitize("https://user:p@ss@events.example.com/tickets/123"),
		)
		assertEquals(
			"https://events.example.com/@organizer/show",
			DeepLinkSanitizer.sanitize("https://events.example.com/@organizer/show?ref=email"),
		)
	}

	@Test
	fun stripsQueryAndFragmentFromCustomOpaqueSchemes() {
		assertEquals(
			"myapp://checkout/456",
			DeepLinkSanitizer.sanitize("myapp://checkout/456?jwt=abc#top"),
		)
		assertEquals(
			"myapp:event/789",
			DeepLinkSanitizer.sanitize("myapp:event/789?code=secret"),
		)
	}

	@Test
	fun handlesFragmentBeforeQueryAndBlankInputs() {
		assertEquals(
			"https://events.example.com/orders",
			DeepLinkSanitizer.sanitize("  https://events.example.com/orders#details?ignored=1  "),
		)
		assertNull(DeepLinkSanitizer.sanitize(null))
		assertNull(DeepLinkSanitizer.sanitize("   "))
		assertNull(DeepLinkSanitizer.sanitize("?onlyQuery=1"))
		assertNull(DeepLinkSanitizer.sanitize("#onlyFragment"))
	}
}
