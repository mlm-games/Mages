import java.io.File

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.apk.dist)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        optIn.set(listOf(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "androidx.compose.foundation.ExperimentalFoundationApi",
            "androidx.compose.foundation.layout.ExperimentalLayoutApi"
        ))
    }
}

android {

    namespace = "org.mlm.mages"
    ndkVersion = libs.versions.android.ndkVersion.get()
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "org.mlm.mages"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 2061
        versionName = "5.6.3"

        // have to keep versionName here for fdroid, do not change

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val enableApkSplits = (providers.gradleProperty("enableApkSplits").orNull ?: "true").toBoolean()
        val includeUniversalApk = (providers.gradleProperty("includeUniversalApk").orNull ?: "true").toBoolean()
        val targetAbi = providers.gradleProperty("targetAbi").orNull

        splits {
            abi {
                isEnable = enableApkSplits
                reset()
                if (enableApkSplits) {
                    if (targetAbi != null) include(targetAbi)
                    else include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
                }
                isUniversalApk = includeUniversalApk && enableApkSplits
            }
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "${rootProject.projectDir}/release.keystore")
            storePassword = System.getenv("STORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = false
            enableV4Signing = false
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isDebuggable = false
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        getByName("debug") {
            isDebuggable = true
            applicationIdSuffix = ".debug"
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    sourceSets["main"].jniLibs.directories += ("src/androidMain/jniLibs")

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(project(":shared"))

    implementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.components.resources)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.core.telecom)
    implementation(libs.androidx.lifecycle.runtimeCompose)

    implementation(libs.filekit.core)
    implementation(libs.filekit.dialogs.compose)

    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.compose.viewmodel)
    implementation(libs.androidx.datastore.preferences.core)
    implementation(libs.kmp.settings.core)
    implementation(libs.coil.compose)
    implementation(libs.element.call.embedded)
    implementation(libs.connector)
    implementation(libs.kermit)

}

apkDist {
    artifactNamePrefix = "mages"
}

tasks.matching {
    it.name == "processReleaseMainManifest" || it.name == "processDebugMainManifest"
}.configureEach {
    val taskName = name
    val variant = if (taskName.contains("Release")) "release" else "debug"
    val manifestPath = project.layout.buildDirectory.file(
        "intermediates/merged_manifest/$variant/$taskName/AndroidManifest.xml"
    ).get().asFile.absolutePath
    doLast {
        val file = File(manifestPath)
        val aliasBlock = Regex(
            """(?m)^([ \t]*)<activity-alias\b.*?</activity-alias>[ \t]*\r?\n?""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val nameAttr = Regex("""android:name="([^"]+)"""")
        val text = file.readText()
        val matches = aliasBlock.findAll(text).toList()
        if (matches.size > 1) {
            val sorted = matches
                .map { it.value.trimEnd('\r', '\n', ' ', '\t') + "\n" }
                .sortedBy { nameAttr.find(it)?.groupValues?.get(1).orEmpty() }
            var result = text
            for (index in matches.indices.reversed()) {
                result = result.replaceRange(matches[index].range, sorted[index])
            }
            file.writeText(result)
        }
    }
}
