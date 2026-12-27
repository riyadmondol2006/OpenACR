import java.util.Properties

plugins {
    alias(libs.plugins.android.app)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Release key: keystore.properties at home, OPENACR_* environment variables on the build server.
val keyProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    fun env(name: String) = providers.environmentVariable("OPENACR_$name").orNull?.takeIf { it.isNotBlank() }
    env("KEYSTORE")?.let {
        setProperty("storeFile", it)
        setProperty("storePassword", env("KEYSTORE_PASSWORD").orEmpty())
        setProperty("keyAlias", env("KEY_ALIAS").orEmpty())
        setProperty("keyPassword", env("KEY_PASSWORD").orEmpty())
    }
}

/** Optional cloud sign-in ids. Without them the app asks the user for their own. */
fun cloudId(name: String): String {
    val v = providers.environmentVariable("OPENACR_$name").orNull ?: providers.gradleProperty("openacr.$name").orNull ?: ""
    return "\"${v.replace("\\", "").replace("\"", "")}\""
}

android {
    namespace = "com.riyadm.openacr"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "com.riyadm.openacr"
        minSdk = 26
        targetSdk = 36
        // Releases get both from the number of commits (.github/workflows/release.yml).
        versionCode = providers.gradleProperty("verCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("verName").orNull ?: "1.0.0"
        buildConfigField("String", "REPO", "\"riyadmondol2006/OpenACR\"")
        buildConfigField("String", "GOOGLE_CLIENT_ID", cloudId("GOOGLE_CLIENT_ID"))
        buildConfigField("String", "GOOGLE_CLIENT_SECRET", cloudId("GOOGLE_CLIENT_SECRET"))
        buildConfigField("String", "DROPBOX_APP_KEY", cloudId("DROPBOX_APP_KEY"))
        buildConfigField("String", "ONEDRIVE_CLIENT_ID", cloudId("ONEDRIVE_CLIENT_ID"))
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    signingConfigs {
        if (keyProps.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keyProps.getProperty("storeFile"))
            storePassword = keyProps.getProperty("storePassword")
            keyAlias = keyProps.getProperty("keyAlias")
            keyPassword = keyProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    splits {
        abi {
            isEnable = providers.gradleProperty("splitApks").isPresent
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true; aidl = true }
    packaging {
        resources.excludes += setOf(
            "META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            "META-INF/{LICENSE,NOTICE}.md", "META-INF/{LICENSE,NOTICE}.txt", "DebugProbesKt.bin", "org/bouncycastle/pqc/**",
        )
        jniLibs.useLegacyPackaging = false
    }
    testOptions.unitTests.isReturnDefaultValues = true
    lint {
        checkReleaseBuilds = false
        warningsAsErrors = false
        // ProtectedPermissions: WRITE_SECURE_SETTINGS is granted over the paired connection, never by the installer.
        disable += setOf("ProtectedPermissions", "GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.foundation.ExperimentalFoundationApi",
            "androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "kotlinx.coroutines.FlowPreview",
        )
        freeCompilerArgs.add("-Xannotation-default-target=param-property")
    }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.splash)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.lifecycle.service)
    implementation(libs.navigation)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.room.paging)
    ksp(libs.room.compiler)
    implementation(libs.paging.runtime)
    implementation(libs.paging.compose)
    implementation(libs.work)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.documentfile)
    implementation(libs.biometric)
    implementation(libs.fragment)
    implementation(libs.profileinstaller)
    implementation(libs.coroutines)
    implementation(libs.okhttp)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.libadb)
    implementation(libs.conscrypt)
    implementation(libs.jsch)
    implementation(libs.commons.net)
    implementation(libs.android.mail)
    implementation(libs.android.activation)
    implementation("k2-fsa/sherpa-onnx:sherpa-onnx-static-link-onnxruntime:2.0.4@aar")

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
}
