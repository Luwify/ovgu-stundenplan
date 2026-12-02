import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Parser, model, occurrence expansion, layout math, share codec. No Android imports.
// Kotlin Multiplatform: the JVM target (used by :app) compiles src/main/kotlin exactly as before; the JS target
// (the web app in web/) compiles the same sources against small JS stand-ins for the few java.* classes they use
// (src/jsMain/kotlin/java/...), so web and Android share one implementation of the formats. update/ and sync/jvm/
// (javax.crypto) stay JVM-only.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.lint)
}

// Golden values of the JVM build for the JS tests (CompatGolden.kt, see CompatProbe).
val compatGoldenDir = layout.buildDirectory.dir("generated/compatGolden/kotlin")

kotlin {
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    js {
        outputModuleName.set("stundenplan-core")
        nodejs {
            testTask { useMocha { timeout = "60s" } }
        }
        binaries.executable()
        useEsModules()
        generateTypeScriptDefinitions()
        compilerOptions { target.set("es2015") }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
        }
        jvmMain {
            kotlin.srcDir("src/main/kotlin")
            // ZXing-Java for the QR mask choice (share/jvm/QrMask, the app's ShareQr calls it); the app ships it anyway.
            dependencies { implementation(libs.zxing.core) }
        }
        jvmTest {
            kotlin.srcDir("src/test/kotlin")
            kotlin.srcDir("src/compatTest/kotlin")
            resources.srcDir("src/test/resources")
            // ZXing (as in the app) for the QR tools of the web tests (QrTools.kt); test classpath only.
            dependencies { implementation(libs.junit); implementation(libs.zxing.core); implementation(libs.zxing.javase) }
        }
        jsMain {
            kotlin.srcDir("src/main/kotlin")
            kotlin.exclude("de/luwify/stundenplanmd/core/update/**")
            // The JVM's mailbox crypto (javax.crypto); the JS build has its own on WebCrypto (jsMain sync/).
            kotlin.exclude("de/luwify/stundenplanmd/core/sync/jvm/**")
            // ZXing-Java's QR mask choice; the web has the same rule on the ZXing port (web/src/qr.ts).
            kotlin.exclude("de/luwify/stundenplanmd/core/share/jvm/**")
            dependencies { implementation(npm("pako", "2.1.0")) }
        }
        jsTest {
            kotlin.srcDir("src/compatTest/kotlin")
            kotlin.srcDir(compatGoldenDir)
            dependencies { implementation(kotlin("test")) }
        }
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The unit tests under the name the rest of the build (and habit) uses: the JVM tests and the JS tests, which check
// that the JS build reproduces the JVM build's output (CompatTest).
tasks.register("test") { dependsOn("jvmTest", "jsNodeTest") }

val jvmTestClasspath = kotlin.jvm().compilations["test"].let { files(it.output.allOutputs, it.runtimeDependencyFiles) }

fun devTool(name: String, main: String) = tasks.register<JavaExec>(name) {
    dependsOn("jvmTestClasses")
    classpath = jvmTestClasspath
    mainClass.set(main)
    workingDir = rootDir
}

devTool("planReport", "de.luwify.stundenplanmd.core.PlanReportKt") // see PlanReport.kt
devTool("planCompare", "de.luwify.stundenplanmd.core.PlanCompareKt") // see PlanCompare.kt
devTool("shareFile", "de.luwify.stundenplanmd.core.ShareFileKt") // see ShareFile.kt
devTool("manifest", "de.luwify.stundenplanmd.core.ManifestToolKt") // release tool (tools/release.sh, tools/withdraw.sh)
devTool("shareRead", "de.luwify.stundenplanmd.core.ShareReadKt") // see ShareRead.kt

val compatGolden = tasks.register<JavaExec>("compatGolden") {
    dependsOn("jvmTestClasses")
    classpath = jvmTestClasspath
    mainClass.set("de.luwify.stundenplanmd.core.CompatGoldenKt")
    val ics = file("src/test/resources/lsf_scrubbed.ics")
    val out = compatGoldenDir.map { it.file("de/luwify/stundenplanmd/core/compat/CompatGolden.kt") }
    inputs.file(ics)
    inputs.files(jvmTestClasspath)
    outputs.file(out)
    args(ics.absolutePath, out.get().asFile.absolutePath)
}
tasks.named("compileTestKotlinJs") { dependsOn(compatGolden) }

plugins.withType<org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin> {
    extensions.getByType<org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec>().downloadBaseUrl.set(null as String?)
}

// The web app (web/) imports the optimized JS build of :core from web/src/generated/core.
tasks.register<Sync>("webCore") {
    from(tasks.named("compileProductionExecutableKotlinJs").map { (it as org.jetbrains.kotlin.gradle.tasks.Kotlin2JsCompile).destinationDirectory })
    include("stundenplan-core.mjs", "stundenplan-core.d.mts")
    into(rootDir.resolve("web/src/generated/core"))
}

// Web tests: the Android side of QR codes (ZXing), see QrTools.kt.
devTool("qrTool", "de.luwify.stundenplanmd.core.QrToolsKt")
devTool("deviceSeed", "de.luwify.stundenplanmd.core.DeviceSeedKt") // see DeviceSeed.kt (update checks on the debug copy)
