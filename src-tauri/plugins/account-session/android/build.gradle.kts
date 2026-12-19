import javax.inject.Inject
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.process.ExecOperations

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

abstract class BuildSingBox @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty

    @get:Input
    abstract val ndkHome: Property<String>

    @get:Input
    abstract val androidAbis: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun build() {
        execOperations.exec {
            commandLine("bash", sourceDirectory.file("build.sh").get().asFile, "android", outputDirectory.get().asFile)
            if (ndkHome.get().isNotEmpty()) environment("NDK_HOME", ndkHome.get())
            if (androidAbis.get().isNotEmpty()) environment("SINGBOX_ANDROID_ABIS", androidAbis.get())
        }
    }
}

// GeckoView is the account browser engine in the main APK (arm64 only,
// so the engine is packaged once for one ABI). The sources live in
// src/main/java and always compile; there is no light/spike variant.
val geckoVersion = "162.0.20261214154921"

// No project-level repositories block here: the generated Tauri app
// declares repositories in settings.gradle with a mode that ignores
// project repositories, so a Mozilla repo declared here never resolves
// GeckoView. The release workflow registers https://maven.mozilla.org/maven2/
// in the generated settings.gradle dependencyResolutionManagement instead
// (and fails the build if that patch cannot be applied).

android {
    namespace = "com.hendra.musemultiapp.session"
    // GeckoView 162 / androidx.core 1.19.1 require compileSdk 37.2+.
    // Minor API level DSL (AGP 8.13+/9); plain `compileSdk = 37` is 37.0.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        buildConfigField("boolean", "GECKO_ENABLED", "true")
    }

    defaultConfig {
        // GeckoView 162 AAR declares minSdk 26; a lower app/plugin
        // minSdk fails manifest merger. Pixel 6 (API 31+) is unaffected.
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

androidComponents.onVariants { variant ->
    val task = tasks.register<BuildSingBox>("build${variant.name.replaceFirstChar { it.uppercaseChar() }}SingBox") {
        sourceDirectory.set(layout.projectDirectory.dir("../../../mobile-sing-box"))
        ndkHome.set(providers.environmentVariable("NDK_HOME").orElse(
            providers.environmentVariable("ANDROID_NDK_HOME"),
        ).orElse(providers.environmentVariable("ANDROID_NDK_ROOT")).orElse(""))
        androidAbis.set(providers.environmentVariable("SINGBOX_ANDROID_ABIS").orElse(""))
    }
    variant.sources.jniLibs?.addGeneratedSourceDirectory(task, BuildSingBox::outputDirectory)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

// GeckoView 162 depends on kotlin-stdlib 2.4.21 (metadata 2.4.0),
// but the generated Tauri project compiles with Kotlin 2.2.0, which
// only reads metadata up to 2.3.0 and fails compileReleaseKotlin.
// Pin only the compile classpath to the compiler's stdlib; the app
// runtime classpath still resolves 2.4.21, so GeckoView keeps the
// stdlib it was built against and our 2.2-compiled code runs on it.
configurations.configureEach {
    if (name.endsWith("CompileClasspath")) {
        resolutionStrategy {
            force("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation(project(":tauri-android"))
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:$geckoVersion")
}
