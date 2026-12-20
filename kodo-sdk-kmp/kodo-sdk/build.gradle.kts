import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar
import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
	alias(libs.plugins.kotlin.multiplatform)
	alias(libs.plugins.kotlin.serialization)
	alias(libs.plugins.vanniktech.maven.publish)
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

val sdkVersion = providers.gradleProperty("VERSION_NAME").get()
group = "co.kodo"
version = sdkVersion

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

mavenPublishing {
	coordinates("co.kodo", "kodo-sdk", sdkVersion)
	configureBasedOnAppliedPlugins(
		javadocJar = JavadocJar.Empty(),
		sourcesJar = SourcesJar.Sources(),
	)
	publishToMavenCentral()

	val hasSigningKey = providers.gradleProperty("signingInMemoryKey").isPresent ||
		providers.gradleProperty("signing.keyId").isPresent
	val requireSigning = providers.gradleProperty("kodo.requireSigning").orNull == "true"
	if (hasSigningKey || requireSigning) {
		signAllPublications()
	}

	pom {
		name.set("Kodo SDK")
		description.set("Kodo Kotlin Multiplatform SDK for mobile and JVM applications.")
		inceptionYear.set("2026")
		url.set("https://github.com/kodo-x/kodo-sdks")
		licenses {
			license {
				name.set("MIT License")
				url.set("https://opensource.org/licenses/MIT")
				distribution.set("https://opensource.org/licenses/MIT")
			}
		}
		developers {
			developer {
				id.set("kodo")
				name.set("Kodo")
				url.set("https://kodo.co")
			}
		}
		scm {
			url.set("https://github.com/kodo-x/kodo-sdks")
			connection.set("scm:git:git://github.com/kodo-x/kodo-sdks.git")
			developerConnection.set("scm:git:ssh://git@github.com/kodo-x/kodo-sdks.git")
		}
	}
}
