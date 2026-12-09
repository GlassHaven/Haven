plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "sh.haven.core.ssh"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Opt-in rig for the hybrid host key tests: -Dtest.haven.sshRigPort=<port> and the other
    // test.haven.sshRig* properties (see SshHybridHostKeyRigTest). Without them those tests skip.
    tasks.withType<Test>().configureEach {
        System.getProperties().stringPropertyNames()
            .filter { it.startsWith("test.haven.sshRig") }
            .forEach { systemProperty(it, System.getProperty(it)) }
    }

    // The SSH Authentication API is a bound AIDL service (#487). The
    // interface is vendored rather than pulled from JitPack, but the binder
    // still resolves it by its original name, so it has to be compiled here.
    buildFeatures {
        aidl = true
    }
}

// The sshlib contract tests are part of the gating CI set (#58): the
// CHANNEL_CLOSE output race they used to hit (connectbot/cbssh#245, #448) is
// fixed in the pinned sshlib, and the live stress test is @Ignore'd, so CI
// only runs the embedded-server suite. -PexcludeSshlibContractTests=true
// remains a local convenience for faster iteration on this module; CI does
// not pass it.
if (providers.gradleProperty("excludeSshlibContractTests").orNull == "true") {
    tasks.withType<Test>().configureEach {
        exclude("sh/haven/core/ssh/sshlib/**")
    }
}

dependencies {
    api(project(":core:session"))
    implementation(project(":core:redact"))
    api(libs.jsch)
    // Second SSH engine (#58). implementation, NOT api — no module outside
    // core:ssh may see sshlib types, same rule as ChannelSftp before it.
    implementation(libs.sshlib) {
        // sshlib ships JVM tink; Haven already carries tink-android (same
        // classes, same package) — keeping both is a duplicate-class error.
        exclude(group = "com.google.crypto.tink", module = "tink")
    }
    // JSch optional deps — compileOnly so R8 doesn't error on missing classes
    compileOnly("org.slf4j:slf4j-api:2.0.20")
    compileOnly("net.java.dev.jna:jna:5.14.0")
    implementation(libs.core.ktx)
    implementation(project(":core:data"))
    implementation(project(":core:security"))
    implementation(project(":core:fido"))
    implementation(libs.bouncycastle)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)
    implementation(libs.lifecycle.process)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.coroutines.test)
    // Real org.json for unit tests (android.jar's is stubbed under
    // unitTests.isReturnDefaultValues) — same recipe as core:mcp.
    testImplementation(libs.orgjson)
    // Embedded SSH server used to reproduce the v4.51.0 TOFU bypass bug (#75 follow-up)
    testImplementation(libs.sshd.core)
    testImplementation(libs.sshd.sftp)
    testRuntimeOnly(libs.slf4j.simple)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
