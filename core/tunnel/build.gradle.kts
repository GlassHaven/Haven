plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "sh.haven.core.tunnel"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // JSch Proxy interface is the integration seam — tunnels expose themselves
    // to SshClient by implementing it. JSch stays an `implementation` dep so it
    // doesn't leak through `core/tunnel`'s public surface; consumers see only
    // `sh.haven.core.ssh.HavenProxy`.
    implementation(libs.jsch)
    // BouncyCastle JSSE (bctls-jdk18on + bcprov-jdk18on) fallback for stunnel
    // servers using Ed25519, Ed448, ECDSA P-521, or RSASSA-PSS certificates that
    // Android Conscrypt/BoringSSL omits from ClientHello signature_algorithms (#937).
    implementation(libs.bouncycastle)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.bouncycastle.tls)
    implementation(project(":core:session"))
    implementation(project(":core:ssh"))
    implementation(project(":core:data"))
    implementation(project(":core:zerotier"))
    // The gomobile wgbridge package (wireguard-go + gVisor netstack) lives
    // inside the rclone-transport jar — they share a single libgojni.so to
    // avoid runtime-class collisions. See rclone-android/go/wgbridge/.
    implementation("sh.haven:rclone-transport:0.1.0")
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)
    implementation(libs.hilt.android)
    // OkHttp WebSocket client for the Cloudflare Access SSH gateway (#154).
    implementation(libs.okhttp)
    // LogRedact for tunnel log lines (NoRawPiiInLogsTest).
    implementation(project(":core:redact"))
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Android's android.jar stubs out org.json.JSONObject in unit tests
    // (returns defaults), so add the real JSON lib for tests that
    // exercise TailscaleConfigBlob's JSON envelope. Same package, same
    // class — JVM resolves to the real impl when both are on the path.
    testImplementation(libs.orgjson)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// rclone-android is an included build, so it owns the native producer that
// its cgo link needs. Keep this entry point for existing native build callers.
val buildOpenvpn3Native by tasks.registering {
    dependsOn(gradle.includedBuild("rclone-android").task(":buildOpenvpn3Native"))
}

tasks.named("preBuild") {
    dependsOn(buildOpenvpn3Native)
}
