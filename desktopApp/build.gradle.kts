import org.gradle.internal.os.OperatingSystem
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val desktopJavaHome = providers.gradleProperty("desktop.java.home")
    .orElse(providers.environmentVariable("JAVA_HOME"))
    .getOrElse(System.getProperty("java.home"))

kotlin {
    jvmToolchain(25)
}

val maplibreRuntime: Provider<MinimalExternalModuleDependency>? = run {
    // Optional override for offline multi-arch vendoring / Flatpak check.
    when (providers.gradleProperty("maplibre.desktop.runtime").orNull) {
        "linux-arm64" -> return@run libs.maplibre.runtime.vulkan.linux.arm64
        "linux-x64" -> return@run libs.maplibre.runtime.vulkan.linux.x64
        "macos-arm64" -> return@run libs.maplibre.runtime.metal.macos.arm64
        "windows-arm64" -> return@run libs.maplibre.runtime.vulkan.windows.arm64
        "windows-x64" -> return@run libs.maplibre.runtime.vulkan.windows.x64
        null -> Unit
        else -> {
            logger.warn("Unknown maplibre.desktop.runtime value '${providers.gradleProperty("maplibre.desktop.runtime").orNull}'; falling back to host detection")
        }
    }

    val os = OperatingSystem.current() ?: return@run null
    val arch = System.getProperty("os.arch").lowercase()
    val isArm = arch.contains("aarch64") || arch.contains("arm64")
    when {
        os.isLinux && isArm -> libs.maplibre.runtime.vulkan.linux.arm64
        os.isLinux -> libs.maplibre.runtime.vulkan.linux.x64
        os.isMacOsX && isArm -> libs.maplibre.runtime.metal.macos.arm64
        os.isMacOsX -> null // no upstream macos-x64 runtime
        os.isWindows && isArm -> libs.maplibre.runtime.vulkan.windows.arm64
        os.isWindows -> libs.maplibre.runtime.vulkan.windows.x64
        else -> null
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.systemtray)
    implementation(libs.net.jna)
    implementation(libs.androidx.datastore.preferences.core)
    implementation(libs.kmp.settings.core)
    implementation(libs.maplibre.compose)
    implementation(libs.koin.core)
    implementation(libs.koin.compose)

    // Host-only native MapLibre runtime (picked at build machine OS/arch)
    if (maplibreRuntime != null) {
        runtimeOnly(maplibreRuntime)
    } else {
        logger.warn("No MapLibre desktop runtime for this OS/arch; maps will fail at runtime.")
    }
}

compose.desktop {
    application {
        mainClass = "org.mlm.mages.DesktopMainKt"

        javaHome = desktopJavaHome

        jvmArgs("--enable-native-access=ALL-UNNAMED")

        nativeDistributions {
            targetFormats(TargetFormat.AppImage, TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Msi, TargetFormat.Dmg)
            packageName = "Mages"
            packageVersion = System.getenv("APP_VERSION") ?: "9.9.9"
            description = "Mages Matrix Client"
            vendor = "MLM Games"
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))

            modules("java.instrument", "jdk.security.auth", "jdk.unsupported", "jdk.httpserver")

            windows {
                iconFile.set(project.file("../packaging/icon.ico"))
                menuGroup = "Mages"
                shortcut = true
                dirChooser = true
                perUserInstall = true
            }

            macOS {
                iconFile.set(project.file("../packaging/icon.icns"))
                bundleID = "org.mlm.mages"
                appCategory = "public.app-category.social-networking"
                infoPlist {
                    extraKeysRawXml = """
                        <key>CFBundleURLTypes</key>
                        <array>
                            <dict>
                                <key>CFBundleTypeRole</key>
                                <string>Viewer</string>
                                <key>CFBundleURLName</key>
                                <string>org.mlm.mages</string>
                                <key>CFBundleURLSchemes</key>
                                <array>
                                    <string>mages</string>
                                    <string>matrix</string>
                                </array>
                            </dict>
                        </array>
                        <key>NSLocationWhenInUseUsageDescription</key>
                        <string>Mages uses your location while live location sharing is active.</string>
                        <key>NSLocationUsageDescription</key>
                        <string>Mages uses your location while live location sharing is active.</string>
                        <key>NSLocationAlwaysAndWhenInUseUsageDescription</key>
                        <string>Mages uses your location while live location sharing is active.</string>
                        <key>NSLocationDefaultAccuracyReduced</key>
                        <false/>
                    """.trimIndent()
                }
            }

            linux {
                iconFile.set(project.file("../fastlane/metadata/android/en-US/images/icon.png"))
                packageName = "mages"
                debMaintainer = "gfxoxinzh@mozmail.com"
                menuGroup = "Network;InstantMessaging"
                appCategory = "Network"
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// The Compose desktop plugin wires `appImage` into the installers only on macOS.
// On Linux the deb/rpm installers still read that input directory, which the
// plugin declares as an output of `packageAppImage`, so Gradle 9's implicit
// dependency validation rejects the configuration. Declare the ordering the
// installers already assume: the app image directory exists before they run.
tasks.matching { it.name == "packageDeb" || it.name == "packageRpm" }.configureEach {
    dependsOn("packageAppImage")
}

// ================ Element Call Embedded Assets
val elementCallAar by configurations.creating {
    isTransitive = false
}

dependencies {
    elementCallAar(libs.element.call.embedded)
}

val elementCallResDir = layout.buildDirectory.dir("generated/element-call/resources")

val extractElementCall by tasks.registering(Copy::class) {
    from({ elementCallAar.files.map { zipTree(it) } }) {
        include("assets/element-call/**")
        eachFile { path = path.removePrefix("assets/") } // -> element-call/...
    }
    into(elementCallResDir)
    includeEmptyDirs = false
}

sourceSets["main"].resources.srcDir(elementCallResDir)

tasks.named("processResources") {
    dependsOn(extractElementCall)
}
// =============== End Element Call
