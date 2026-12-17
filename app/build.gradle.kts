import java.util.Base64
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("androidx.baselineprofile")
}

/* Baseline Profile: generation stays manual (needs a real device or
   managed emulator running the Macrobenchmark journey in
   :baselineprofile), so CI release assembly never tries to generate
   one. When generated, the profile is saved into src so it ships in
   the APK and is reviewed like code. */
baselineProfile {
    automaticGenerationDuringBuild = false
    saveInSrc = true
}


/* Widget picker previews must be raster PNGs: several OEM launchers
   ignore previewLayout and vector previewImage drawables and show a
   grey grid instead. The PNGs live in the repo as base64 text under
   src/main/widget-previews (so they can travel through text-only
   pushes) and are decoded into a generated drawable-nodpi resource
   directory at build time. */
val widgetPreviewSourceDir = layout.projectDirectory.dir("src/main/widget-previews")

@CacheableTask
abstract class GenerateWidgetPreviewsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val outDir = outputDirectory.get().asFile.resolve("drawable-nodpi")
        outDir.deleteRecursively()
        outDir.mkdirs()
        inputDirectory.get().asFile.listFiles { f -> f.name.endsWith(".png.b64") }
            ?.forEach { encoded ->
                val pngName = encoded.name.removeSuffix(".b64")
                val bytes = Base64.getMimeDecoder()
                    .decode(encoded.readText())
                outDir.resolve(pngName).writeBytes(bytes)
            }
    }
}

/* Register the generated res directory through the variant API so AGP
   wires the task dependency into every consumer (map*SourceSetPaths,
   merge*Resources, process*Resources, lint, ...). Adding the directory
   via sourceSets res.srcDir instead leaves those tasks without an
   explicit or implicit dependency and Gradle fails the build. */
androidComponents {
    onVariants { variant ->
        val generateWidgetPreviews = tasks.register(
            "generate${variant.name.replaceFirstChar { it.uppercase() }}WidgetPreviews",
            GenerateWidgetPreviewsTask::class.java
        ) {
            inputDirectory.set(widgetPreviewSourceDir)
            outputDirectory.set(
                layout.buildDirectory.dir("generated/widgetPreviews/${variant.name}/res")
            )
        }
        variant.sources.res?.addGeneratedSourceDirectory(
            generateWidgetPreviews,
            GenerateWidgetPreviewsTask::outputDirectory
        )
    }
}

android {
    namespace = "com.ayashii.kuro"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ayashii.kuro"
        minSdk = 26
        targetSdk = 34
        versionCode = 87
        versionName = "4.4.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        resourceConfigurations += listOf("en", "id", "in", "ja", "ko", "zh", "es", "fr", "de", "pt", "ru", "ar")
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KURO_KEYSTORE_FILE") ?: "missing-release.keystore")
            storePassword = System.getenv("KURO_STORE_PASSWORD")
            keyAlias = System.getenv("KURO_KEY_ALIAS")
            keyPassword = System.getenv("KURO_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        jniLibs {
            /* minSdk 26 (> 23, where extractNativeLibs=false became
               available): store libkuro_core.so uncompressed + page-aligned
               in the APK and dlopen it in place instead of extracting a
               second copy to disk at install. Must stay in sync with
               android:extractNativeLibs="false" in the manifest. Nothing
               reads nativeLibraryDir, and KuroNativeCore already falls
               back to Kotlin if loadLibrary ever fails. */
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE*"
            excludes += "META-INF/NOTICE*"
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/*.version"
            excludes += "META-INF/proguard/*"
            excludes += "META-INF/maven/**"
            excludes += "DebugProbesKt.bin"
            excludes += "kotlin-tooling-metadata.json"
            excludes += "/*.properties"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.0.4")

    implementation("androidx.profileinstaller:profileinstaller:1.3.1")
    baselineProfile(project(":baselineprofile"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    /* Drag-to-reorder for LazyColumn (QueueBottomSheet); requires Compose 1.7+ (animateItem)*/
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    /* navigation-compose removed: no NavHost/NavController anywhere in
       app/src (navigation is the own ui/navigation/Screen enum + pager). */

    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-session:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.3.1")

    implementation("io.coil-kt:coil-compose:2.6.0")

    implementation("androidx.palette:palette-ktx:1.0.0")

    /* RESIDUAL (supply chain): "v0.26.5" is a mutable git tag served
       by JitPack, which rebuilds from the tag; if the tag is moved,
       different bytes can be served under the same version. Pin this
       to the full commit SHA the tag points at (JitPack accepts a
       commit hash as the version). That SHA must be read from the
       upstream repo by the owner, e.g.:
         git ls-remote https://github.com/TeamNewPipe/NewPipeExtractor \
           'refs/tags/v0.26.5^{}'
       then replace v0.26.5 below with the printed 40-char SHA and
       confirm the build still resolves. It was not pinned here
       because the SHA could not be verified from local metadata, and
       a guessed SHA would be worse than the tag. The committed
       lockfile + verification metadata (see root build.gradle.kts)
       additionally pin the resolved version and artifact checksum. */
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
