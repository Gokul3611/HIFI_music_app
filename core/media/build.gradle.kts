plugins {
    id("stash.android.library")
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    // Compose compiler plugin: added for ColorExtractor, which is gone. No source here uses
    // Compose now; drop this, buildFeatures.compose and the Compose deps below together.
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.stash.core.media"

    // Tuning's pitch engine (src/main/cpp): the repo's first in-tree native code. The NDK and
    // CMake versions are pinned here and installed by the same numbers in .github/workflows.
    ndkVersion = "27.0.12077973"

    defaultConfig {
        // Every ABI the app ships: release keeps the two ARM ones (app/build.gradle.kts),
        // debug is universal so x86/x86_64 emulators can run it.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
        externalNativeBuild {
            cmake {
                // Static C++ runtime: the app already packages youtubedl-android's
                // libc++_shared.so, and a second copy from the NDK would clash with it.
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    buildTypes {
        release {
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("rustJniLibs"))
        }
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            // Return Kotlin defaults (Unit) from stubbed Android SDK methods —
            // needed so android.util.Log / android.os.SystemClock calls inside
            // production code don't throw "not mocked" during JVM unit tests
            // (e.g. TrackActionsDelegateTest).
            isReturnDefaultValues = true
            // Required for Robolectric to resolve preferencesDataStoreFile (ApplicationProvider).
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:common"))
    // TrackActionsDelegate dependencies — shared preview+download surface.
    implementation(project(":core:data"))
    implementation(project(":core:auth"))
    implementation(project(":data:soundcloud"))
    implementation(project(":data:download"))
    // Stash Add-ons v1: the add-on stream rungs (AddonStreamRungs).
    implementation(project(":core:addons"))
    // Cloud storage (Dropbox / OneDrive): stash-cloud:// items resolve through data:cloud.
    implementation(project(":data:cloud"))
    // YT Music client for the streaming-fallback search-by-metadata path
    // (YouTubeStreamResolver.searchYouTubeForVideoId).
    implementation(project(":data:ytmusic"))

    // Media3
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.database)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)

    // DataStore
    implementation(libs.datastore.preferences)

    // Compose BOM + ui-graphics + runtime — added for ColorExtractor (removed; see the plugin note).
    // The runtime artifact satisfies the Compose compiler's classpath requirement.
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.runtime)
    implementation(libs.compose.ui.graphics)

    // DocumentFile — PlayerRepositoryImpl sizes SAF (content://) downloads. Declared
    // directly: it used to arrive transitively through palette-ktx, now removed.
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Serialization — EqState + future JSON-persisted state.
    implementation(libs.kotlinx.serialization.json)

    // Unit tests — TrackActionsDelegateTest.
    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    testImplementation("org.mockito:mockito-core:5.14.2")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    // Robolectric — Android environment for EqStoreTest (DataStore + ApplicationProvider).
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // MockK — pure JVM mocking for EqMigrationTest.
    testImplementation(libs.mockk)
    // Media3's own fakes (a real ExoPlayer on a fake clock): ResolveFirstMediaSourcePlayerTest.
    testImplementation("androidx.media3:media3-test-utils:${libs.versions.media3.get()}")
    testImplementation("androidx.media3:media3-test-utils-robolectric:${libs.versions.media3.get()}")

    // Instrumented: the real pitch engine on a phone (SignalsmithPitchStageTest).
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(libs.truth)
}

// ── Rust DSP Native Build (native/stash-dsp-jni) ────────────────────────────
val rustWorkspaceDir = rootProject.file("native")
val rustJniOutDir = layout.buildDirectory.dir("rustJniLibs")
val cargoExe: String = listOf(
    System.getenv("CARGO_HOME")?.let { "$it/bin/cargo" },
    "${System.getProperty("user.home")}/.cargo/bin/cargo",
    "${System.getProperty("user.home")}/.cargo/bin/cargo.exe",
    "cargo",
).firstNotNullOf { candidate ->
    candidate?.takeIf { it == "cargo" || file(it).exists() }
}

fun registerRustBuildTask(name: String, abis: List<String>) =
    tasks.register(name) {
        group = "rust"
        description = "Builds libstash_dsp.so for ${abis.joinToString(", ")} via cargo."
        inputs.dir(rustWorkspaceDir.resolve("stash-dsp/src"))
        inputs.dir(rustWorkspaceDir.resolve("stash-dsp-jni/src"))
        inputs.file(rustWorkspaceDir.resolve("Cargo.toml"))
        outputs.dir(rustJniOutDir)

        val abiToTriple = mapOf(
            "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android24-clang"),
            "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi24-clang"),
            "x86" to ("i686-linux-android" to "i686-linux-android24-clang"),
            "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android24-clang"),
        )
        val isWindows = org.gradle.internal.os.OperatingSystem.current().isWindows
        val hostTag = if (isWindows) "windows-x86_64" else "linux-x86_64"
        val clangExt = if (isWindows) ".cmd" else ""
        val ndkBinDir = android.ndkDirectory.resolve("toolchains/llvm/prebuilt/$hostTag/bin")
        val outDirFile = rustJniOutDir.get().asFile

        doLast {
            for (abi in abis) {
                val (triple, clangPrefix) = abiToTriple.getValue(abi)
                val linker = ndkBinDir.resolve("$clangPrefix$clangExt").absolutePath
                val targetEnvKey = "CARGO_TARGET_${triple.uppercase().replace('-', '_')}_LINKER"

                exec {
                    workingDir = rustWorkspaceDir
                    environment(targetEnvKey, linker)
                    // 16 KB ELF page alignment for Android 15+ devices (matches CMakeLists.txt).
                    environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
                    commandLine(
                        cargoExe,
                        "build",
                        "--release",
                        "--target",
                        triple,
                        "-p",
                        "stash-dsp-jni",
                    )
                }

                val builtSo = rustWorkspaceDir.resolve("target/$triple/release/libstash_dsp.so")
                val destDir = outDirFile.resolve(abi)
                destDir.mkdirs()
                builtSo.copyTo(destDir.resolve("libstash_dsp.so"), overwrite = true)
            }
        }
    }

val buildRustJniDebug = registerRustBuildTask(
    "buildRustJniDebug",
    listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64"),
)
val buildRustJniRelease = registerRustBuildTask(
    "buildRustJniRelease",
    listOf("arm64-v8a", "armeabi-v7a"),
)

afterEvaluate {
    tasks.matching { it.name == "mergeDebugJniLibFolders" }.configureEach {
        dependsOn(buildRustJniDebug)
    }
    tasks.matching { it.name == "mergeReleaseJniLibFolders" }.configureEach {
        dependsOn(buildRustJniRelease)
    }
}
