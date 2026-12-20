import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
	alias(libs.plugins.kotlin.multiplatform)
	alias(libs.plugins.kotlin.serialization)
	`maven-publish`
}

val enableAndroidProp = providers.gradleProperty("kodo.enableAndroid").orNull
val hasAndroidSdk = when (enableAndroidProp?.lowercase()) {
	"true" -> true
	"false" -> false
	else -> !System.getenv("ANDROID_HOME").isNullOrBlank() ||
		!System.getenv("ANDROID_SDK_ROOT").isNullOrBlank() ||
		rootProject.file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
}

if (hasAndroidSdk) {
	apply(plugin = "com.android.kotlin.multiplatform.library")
}

group = "co.kodo"
version = "0.1.0"

kotlin {
	compilerOptions {
		freeCompilerArgs.add("-Xexpect-actual-classes")
	}

	applyDefaultHierarchyTemplate()

	jvm {
		compilerOptions {
			jvmTarget.set(JvmTarget.JVM_11)
		}
	}

	if (hasAndroidSdk) {
		(this as ExtensionAware).extensions.configure(KotlinMultiplatformAndroidLibraryTarget::class.java) {
			namespace = "co.kodo.sdk"
			compileSdk = 35
			minSdk = 24
			compilations.configureEach {
				compileTaskProvider.configure {
					compilerOptions {
						jvmTarget.set(JvmTarget.JVM_11)
					}
				}
			}
			withHostTest {}
		}
	}

	macosArm64()

	val xcf = XCFramework("KodoSDK")
	listOf(
		iosArm64(),
		iosSimulatorArm64(),
		iosX64(),
	).forEach { target ->
		target.binaries.framework {
			baseName = "KodoSDK"
			isStatic = true
			xcf.add(this)
		}
	}

	sourceSets {
		val jvmAndAndroidMain by creating {
			dependsOn(commonMain.get())
		}

		jvmMain.configure {
			dependsOn(jvmAndAndroidMain)
		}

		if (hasAndroidSdk) {
			named("androidMain") {
				dependsOn(jvmAndAndroidMain)
			}
		}

		commonMain.dependencies {
			implementation(libs.kotlinx.coroutines.core)
			implementation(libs.kotlinx.serialization.json)
		}

		commonTest.dependencies {
			implementation(kotlin("test"))
			implementation(libs.kotlinx.coroutines.test)
		}
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.release.set(11)
}
