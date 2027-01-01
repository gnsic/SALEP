import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val coreVersion: String =
    providers.fileContents(rootProject.layout.projectDirectory.file("Cargo.toml")).asText.map { text ->
        Regex("""(?m)^version = "(\d+\.\d+\.\d+)"$""").find(text)?.groupValues?.get(1)
            ?: error("No version found in Cargo.toml")
    }.get()

/** The ABIs in each build type. */
val abis = mapOf(
    "debug" to listOf("arm64-v8a", "x86_64"),
    "release" to listOf("arm64-v8a"),
    "smoke" to listOf("x86_64"),
)

val keystoreFile = providers.environmentVariable("SALEP_KEYSTORE_FILE")

android {
    namespace = "io.github.gnsic.salep"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "io.github.gnsic.salep"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionName = coreVersion
        versionCode = coreVersion.split(".").map(String::toInt).let { (major, minor, patch) ->
            major * 10_000 + minor * 100 + patch
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystoreFile.isPresent) {
            create("release") {
                storeFile = file(keystoreFile.get())
                storePassword = providers.environmentVariable("SALEP_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("SALEP_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("SALEP_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        debug {
            ndk { abiFilters += abis.getValue("debug") }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            ndk { abiFilters += abis.getValue("release") }
            // Without a release key, the debug key signs. `collect-release.sh` checks which one was used.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        // The release build for x86_64 emulators. CI runs it to prove that shrinking
        // does not break the bridge. It is never published.
        create("smoke") {
            initWith(getByName("release"))
            ndk {
                abiFilters.clear()
                abiFilters += abis.getValue("smoke")
            }
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The bridge tests are the same on this computer and on Android.
    sourceSets {
        listOf("test", "androidTest").forEach { getByName(it).kotlin.directories += "src/sharedTest/kotlin" }
    }

    lint {
        warningsAsErrors = true
        // Versions are changed on purpose, never because a newer one appeared.
        disable += listOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
        // Releases are arm64 only by design.
        disable += "ChromeOsAbiSupport"
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.activity.compose)

    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.test.runner)
}

/** Builds libsalep_jni.so for each ABI, in the folder layout Android expects. */
abstract class CargoNdkBuild @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Input abstract val targetAbis: ListProperty<String>
    @get:Input abstract val release: Property<Boolean>
    @get:Input abstract val minSdk: Property<String>
    @get:Input abstract val ndkVersion: Property<String>
    @get:Internal abstract val ndk: DirectoryProperty
    @get:Internal abstract val workspace: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        exec.exec {
            workingDir = workspace.get().asFile
            environment("ANDROID_NDK_HOME", ndk.get().asFile.path)
            commandLine(
                buildList {
                    addAll(listOf("cargo", "ndk", "--platform", minSdk.get(), "--output-dir", out.path))
                    targetAbis.get().forEach { addAll(listOf("--target", it)) }
                    addAll(listOf("build", "--locked", "--package", "salep-jni"))
                    if (release.get()) add("--release")
                },
            )
        }
    }
}

/** Puts the license texts from the top folder into the APK, so that they exist only once. */
abstract class CopyLicenses @Inject constructor(private val files: FileSystemOperations) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val texts: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        files.sync {
            from(texts)
            into(outputDir)
        }
    }
}

val copyLicenses = tasks.register<CopyLicenses>("copyLicenses") {
    description = "Copies the license texts for the APK."
    texts.from(rootProject.files("LICENSE", "THIRD_PARTY_LICENSES.txt"))
}

val rustSources = rootProject.files("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "rust")

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar(Char::uppercase)
        val task = tasks.register<CargoNdkBuild>("cargoNdk$name") {
            description = "Builds the Rust library for ${variant.name}."
            targetAbis = abis.getValue(variant.buildType!!)
            release = variant.buildType != "debug"
            minSdk = libs.versions.minSdk
            ndkVersion = libs.versions.ndk
            ndk = sdkComponents.ndkDirectory
            workspace = rootProject.layout.projectDirectory
            sources.from(rustSources)
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(task, CargoNdkBuild::outputDir)
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicenses, CopyLicenses::outputDir)
    }
}

val cargoHostBuild = tasks.register<Exec>("cargoHostBuild") {
    description = "Builds the Rust library for this computer, for JVM tests."
    workingDir = rootProject.projectDir
    commandLine("cargo", "build", "--locked", "--package", "salep-jni")
    inputs.files(rustSources).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(layout.buildDirectory.dir("rust-host/debug"))
    environment("CARGO_TARGET_DIR", layout.buildDirectory.dir("rust-host").get().asFile.path)
}

tasks.withType<Test>().configureEach {
    dependsOn(cargoHostBuild)
    systemProperty("java.library.path", layout.buildDirectory.dir("rust-host/debug").get().asFile.path)
}

// AGP 9.5.3 treats lint reports as up to date after the code changes, so an old "no
// problems" report can hide a new error. Always write the report again.
tasks.matching { it.name.startsWith("lintReport") || it.name.startsWith("lintVitalReport") }.configureEach {
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("reports can be out of date") { true }
}
