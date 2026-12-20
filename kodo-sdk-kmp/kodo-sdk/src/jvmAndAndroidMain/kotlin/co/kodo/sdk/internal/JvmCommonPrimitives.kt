package co.kodo.sdk.internal

import java.util.UUID

internal class SystemKodoClock : KodoClock {
	override fun nowEpochMs(): Long = System.currentTimeMillis()
}

internal class JvmUuidGenerator : KodoUuidGenerator {
	override fun randomUuid(): String = UUID.randomUUID().toString()
}
