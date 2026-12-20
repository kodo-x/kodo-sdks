package co.kodo.sdk

import android.content.Context

actual class KodoPlatformContext(
	context: Context,
) {
	internal val applicationContext: Context = context.applicationContext ?: context
}
