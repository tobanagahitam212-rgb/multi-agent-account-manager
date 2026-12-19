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

// GeckoView spike (arm64): opt-in via MULTI_MUSE_GECKO=1 or
// -PmultiMuseGecko=true. The light build excludes the spike sources and
// never resolves GeckoView, so the engine (~90 MB) is not packaged and
// BuildConfig.GECKO_ENABLED stays false.
val geckoEnabled = providers.environmentVariable("MULTI_MUSE_GECKO").orNull == "1" ||
    providers.gradleProperty("multiMuseGecko").orNull == "true"
val geckoVersion = "162.0.20261214154921"

if (geckoEnabled) {
    repositories {
        maven { url = uri("https://maven.mozilla.org/maven2") }
    }
}

android {
    namespace = "com.hendra.musemultiapp.session"
    compileSdk = 36

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        buildConfigField("boolean", "GECKO_ENABLED", geckoEnabled.toString())
    }

    defaultConfig {
        minSdk = 24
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

// AGP 9's Kotlin source set only exposes `directories` (no exclude
// patterns), so the spike sources live in src/gecko/java, outside the
// default src/main/java root. Registering that directory only when the
// spike is enabled keeps Gecko*.kt out of the light build entirely.
if (geckoEnabled) {
    android.sourceSets.named("main") {
        kotlin.directories += "src/gecko/java"
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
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
    if (geckoEnabled) {
        implementation("org.mozilla.geckoview:geckoview-arm64-v8a:$geckoVersion")
    }
}
