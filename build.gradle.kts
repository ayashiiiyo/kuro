import org.gradle.api.artifacts.dsl.LockMode

plugins {
    id("com.android.application") version "8.4.2" apply false
    id("com.android.test") version "8.4.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    /* Compose compiler ships with Kotlin 2.x; replaces kotlinCompilerExtensionVersion*/
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
    id("androidx.baselineprofile") version "1.2.4" apply false
}

/* Supply-chain hardening for dependency resolution.

   Locking is enabled for every configuration, but in LENIENT mode for
   now: no gradle.lockfile is committed yet, and strict mode would
   fail every build until one exists. Lenient mode pins whatever a
   committed lockfile lists and tolerates configurations that have no
   lock state yet, so committing the generated lockfile(s) starts
   enforcing them without another code change.

   Owner step (needs a machine with the Android SDK; cannot be done
   from a checkout without one, and the lockfile must never be
   hand-written):
     ./gradlew :app:dependencies --write-locks
     ./gradlew assembleRelease   # confirm the locked build is green
   then commit the generated gradle.lockfile file(s) and delete the
   lockMode line below so locking becomes strict (the default).

   A lockfile pins versions, not bytes. For checksum verification of
   the artifacts themselves, additionally run once on the SDK
   machine (with the KURO_* signing env set, dummy values are fine):
     ./gradlew --write-verification-metadata sha256 assembleRelease
   review and commit the generated gradle/verification-metadata.xml.
   That first generation is trust-on-first-use: eyeball it, especially
   the JitPack-served NewPipeExtractor entry, before committing. */
allprojects {
    dependencyLocking {
        lockAllConfigurations()
        lockMode.set(LockMode.LENIENT)
    }
    // failOnDynamicVersions()/failOnChangingVersions() are intentionally
    // NOT set: Gradle forbids combining fail-on-dynamic with dependency
    // locking ("Resolution strategy has both dependency locking and fail
    // on dynamic versions enabled"), and locking is the stronger mode
    // once a lockfile exists. No dynamic ("1.+") selectors are declared
    // in this build; the JitPack-served NewPipeExtractor tag is a
    // changing module, so pinning it to a commit SHA remains the
    // tracked follow-up (needs an SDK machine to verify).
}
