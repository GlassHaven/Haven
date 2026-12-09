plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
}

// The subprojects block has no `libs` accessor of its own, so look the entry up
// in the root catalog.
val metadataJvm = extensions.getByType<org.gradle.api.artifacts.VersionCatalogsExtension>()
    .named("libs")
    .findLibrary("kotlin-metadata-jvm")
    .get()

subprojects {
    // Hilt's compiler carries a `kotlin-metadata-jvm` that lags behind the newest
    // Kotlin release, so Hilt's javac step fails on classes compiled by a newer
    // Kotlin with "Provided Metadata instance has version X, while maximum
    // supported version is Y". Pinning the processor classpaths to the project's
    // Kotlin version lets a Kotlin bump land without waiting for a Dagger
    // release (https://github.com/google/dagger/issues/5415).
    plugins.withId("com.google.devtools.ksp") {
        dependencies.constraints.addProvider("ksp", metadataJvm)
    }
    plugins.withId("com.google.dagger.hilt.android") {
        dependencies.constraints.addProvider("annotationProcessor", metadataJvm)
    }

    // Downgrades `MissingTranslation` from error (default) to warning so
    // it doesn't block CI when a new string lands ahead of its locales,
    // while scripts/check-i18n-coverage.py enforces translation parity on main.
    afterEvaluate {
        // AGP 9 removed `lintOptions` and the old-extension `lint.warning +=` path
        // no longer downgrades severity, so MissingTranslation started blocking CI
        // again (4 errors slipped onto main because lint only runs on PRs, not push).
        // Configure via the current DSL lint {} block on both module types instead.
        extensions.findByType<com.android.build.api.dsl.LibraryExtension>()?.lint {
            warning += "MissingTranslation"
        }
        extensions.findByType<com.android.build.api.dsl.ApplicationExtension>()?.lint {
            warning += "MissingTranslation"
        }
    }
}
