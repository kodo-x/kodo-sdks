package co.kodo.sdk.internal

internal sealed interface DeliveryOutcome {
	data class Delivered(
		val statusCode: Int,
	) : DeliveryOutcome

	data class RetryableFailure(
		val statusCode: Int?,
		val reason: String,
	) : DeliveryOutcome

	data class PermanentClientError(
		val statusCode: Int,
		val reason: String,
	) : DeliveryOutcome

	companion object {
		fun fromHttpStatus(
			statusCode: Int,
			responseBody: String? = null,
		): DeliveryOutcome = when (statusCode) {
			in 200..299 -> Delivered(statusCode)
			400, 413, 422 -> PermanentClientError(
				statusCode = statusCode,
				reason = formatErrorReason(statusCode, responseBody),
			)
			else -> RetryableFailure(
				statusCode = statusCode,
				reason = "HTTP $statusCode",
			)
		}

		private fun formatErrorReason(
			statusCode: Int,
			responseBody: String?,
		): String = responseBody?.trim()?.take(200)?.takeIf { it.isNotEmpty() } ?: "HTTP $statusCode"
	}
}
