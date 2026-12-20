package co.kodo.sdk.internal

internal object DeepLinkSanitizer {
	fun sanitize(url: String?): String? {
		val trimmed = url?.trim() ?: return null
		if (trimmed.isEmpty()) return null
		val queryIndex = trimmed.indexOf('?')
		val fragmentIndex = trimmed.indexOf('#')
		val cutIndex = when {
			queryIndex >= 0 && fragmentIndex >= 0 -> minOf(queryIndex, fragmentIndex)
			queryIndex >= 0 -> queryIndex
			fragmentIndex >= 0 -> fragmentIndex
			else -> trimmed.length
		}
		val withoutQueryOrFragment = trimmed.substring(0, cutIndex).trim()
		if (withoutQueryOrFragment.isEmpty()) return null

		val strippedUserInfo = stripUserInfo(withoutQueryOrFragment)
		return strippedUserInfo.trim().takeIf { it.isNotEmpty() }
	}

	private fun stripUserInfo(url: String): String {
		val schemeSep = url.indexOf("://")
		if (schemeSep < 0) return url
		val authorityStart = schemeSep + 3
		val slashIndex = url.indexOf('/', startIndex = authorityStart)
		val authorityEnd = if (slashIndex >= 0) slashIndex else url.length
		if (authorityEnd <= authorityStart) return url
		val atIndex = url.lastIndexOf('@', startIndex = authorityEnd - 1)
		if (atIndex < authorityStart) return url
		return url.substring(0, authorityStart) + url.substring(atIndex + 1)
	}
}
