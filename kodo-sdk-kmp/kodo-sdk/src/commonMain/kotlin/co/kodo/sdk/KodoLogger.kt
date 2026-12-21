package co.kodo.sdk

enum class KodoLogLevel {
	DEBUG,
	INFO,
	WARN,
	ERROR,
}

interface KodoLogger {
	fun log(
		level: KodoLogLevel,
		message: String,
		throwable: Throwable? = null,
	)
}

object NoOpKodoLogger : KodoLogger {
	override fun log(
		level: KodoLogLevel,
		message: String,
		throwable: Throwable?,
	) = Unit
}

class ConsoleKodoLogger(
	private val minLevel: KodoLogLevel = KodoLogLevel.DEBUG,
) : KodoLogger {
	override fun log(
		level: KodoLogLevel,
		message: String,
		throwable: Throwable?,
	) {
		if (level.ordinal < minLevel.ordinal) return
		val suffix = throwable?.let { " (${it::class.simpleName}: ${it.message})" }.orEmpty()
		println("[KodoSDK/${level.name}] $message$suffix")
	}
}
