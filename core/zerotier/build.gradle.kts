plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "sh.haven.core.zerotier"
    compileSdk = 37
    compileSdkMinor = 1
    ndkVersion = "29.0.14206865"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            val abis = mapOf("arm64" to "arm64-v8a", "x64" to "x86_64", "armv7" to "armeabi-v7a")
            val target = providers.gradleProperty("targetAbi").orNull
            if (target == null) abiFilters.addAll(abis.values) else abiFilters.add(abis.getValue(target))
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val prepareZeroTier = tasks.register<Exec>("prepareZeroTier") {
    inputs.files("deps.lock", "fetch-deps.sh", "libzt.patch")
    outputs.dir(".deps/sources")
    commandLine("bash", "fetch-deps.sh", if (gradle.startParameter.isOffline) "--offline" else "--prepare")
}
tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(prepareZeroTier)
}

// Let AGP choose the output directory and attach the dependency to each
// variant's asset merge, rather than generating anything in src/main.
abstract class ZeroTierNotices : Sync() {
    @get:OutputDirectory abstract val assetsDir: DirectoryProperty
}
androidComponents.onVariants { variant ->
    val notices = tasks.register<ZeroTierNotices>("${variant.name}ZeroTierNotices") {
        dependsOn(prepareZeroTier)
        into(assetsDir)
        from(".deps/sources") {
            into("zerotier")
            include(
                "LICENSE.txt", "ext/THIRDPARTY.txt", "ext/ZeroTierOne/LICENSE.txt", "ext/lwip/COPYING",
                "ext/concurrentqueue/LICENSE.md", "ext/ZeroTierOne/ext/prometheus-cpp-lite-1.0/**/LICENSE*",
            )
        }
    }
    variant.sources.assets?.addGeneratedSourceDirectory(notices, ZeroTierNotices::assetsDir)
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
}
