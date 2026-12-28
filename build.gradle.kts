/**
 * AGP and its tooling put vulnerable versions of Guava (33.4.0) and Bouncy
 * Castle (1.80.2) on the build classpath. Force the patched versions from the
 * catalog (see the `guava` and `bouncycastle` entries in libs.versions.toml for
 * the advisories); `:app` does the same for its own configurations.
 */
buildscript {
    configurations.classpath {
        resolutionStrategy.force(
            libs.guava.get().toString(),
            libs.bouncycastle.bcprov.get().toString(),
            libs.bouncycastle.bcpkix.get().toString(),
            libs.bouncycastle.bcutil.get().toString(),
        )
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.room) apply false
}
