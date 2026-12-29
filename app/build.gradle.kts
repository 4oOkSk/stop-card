import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

class ReleaseSigning(
    val storeFile: File,
    val storeType: String,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
    val signerSha256: String,
)

// Reading both files through Gradle lets configuration-cache reuse track key rotation.
val releaseSigning = try {
    val rootDirectory = rootProject.layout.projectDirectory
    providers.fileContents(rootDirectory.file("keystore.properties")).asBytes.orNull?.let { contents ->
        val credentials = Properties().apply { contents.inputStream().use(::load) }
        val storeFile = rootDirectory.file(requireNotNull(credentials.getProperty("storeFile")))
        val storePassword = requireNotNull(credentials.getProperty("storePassword"))
        val keyAlias = requireNotNull(credentials.getProperty("keyAlias"))
        val keyPassword = requireNotNull(credentials.getProperty("keyPassword"))
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        providers.fileContents(storeFile).asBytes.get().inputStream().use {
            store.load(it, storePassword.toCharArray())
        }
        check(store.getKey(keyAlias, keyPassword.toCharArray()) is PrivateKey)
        val certificate = requireNotNull(store.getCertificate(keyAlias))
        val signerSha256 = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        ReleaseSigning(storeFile.asFile, store.type, storePassword, keyAlias, keyPassword, signerSha256)
    }
} catch (_: Exception) {
    // Incomplete or unusable local release credentials must not block the debug variant.
    null
}

val allowUnsignedRelease = providers.gradleProperty("stopcard.allowUnsignedRelease").orNull == "true"
val appVersionName = "0.5.1"

base {
    archivesName = "stop-card-$appVersionName"
}

android {
    namespace = "io.github.user4ooksk.stopcard"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.user4ooksk.stopcard"
        minSdk = 37
        // Built against the Android 17 platform (API 37.0) from the SDK canary channel.
        // The first device target is Android 17; targetSdk stays 36 until behavior changes are checked.
        targetSdk = 36
        versionCode = 20
        versionName = appVersionName
    }

    signingConfigs {
        releaseSigning?.let { signing ->
            create("release") {
                storeFile = signing.storeFile
                storeType = signing.storeType
                storePassword = signing.storePassword
                keyAlias = signing.keyAlias
                keyPassword = signing.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            // Keep debug APKs observation-only and independent of local signing identities.
            buildConfigField("String", "MODULE_SIGNER_SHA256", "\"\"")
        }
        release {
            val signerSha256 = releaseSigning?.signerSha256.orEmpty()
            buildConfigField("String", "MODULE_SIGNER_SHA256", "\"$signerSha256\"")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    // Keeps the APK free of Google-signed dependency metadata (required for F-Droid style builds).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

val requireReleaseSigning = tasks.register("requireReleaseSigning") {
    group = "verification"
    description = "Requires a usable release signing key unless unsigned verification is explicitly allowed."
    val canPackage = releaseSigning != null || allowUnsignedRelease
    doLast {
        check(canPackage) {
            "Release packaging requires a usable keystore.properties with a private signing key. " +
                "For unsigned verification builds, pass -Pstopcard.allowUnsignedRelease=true."
        }
    }
}

val releasePackagingTasks = setOf("assembleRelease", "bundleRelease", "packageRelease", "packageReleaseBundle")
tasks.configureEach {
    if (name in releasePackagingTasks) {
        dependsOn(requireReleaseSigning)
    }
}

androidComponents.onVariants { variant ->
    val verifyTaskName = "verify${variant.name.replaceFirstChar { it.uppercaseChar() }}Apk"
    tasks.register<VerifyStopCardApk>(verifyTaskName) {
        group = "verification"
        description = "Verifies the ${variant.name} APK contents and any embedded signing identity."
        recoveryDirectory.set(layout.projectDirectory.dir("src/main/assets/recovery"))
        apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
        builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
        val expectedSigner = if (variant.buildType == "release") releaseSigning?.signerSha256.orEmpty() else ""
        signerSha256.set(expectedSigner)
        if (expectedSigner.isNotEmpty()) {
            val buildToolsVersion = android.buildToolsVersion
            apkSignerJar.set(androidComponents.sdkComponents.sdkDirectory.map {
                it.file("build-tools/$buildToolsVersion/lib/apksigner.jar")
            })
        }
    }
}

abstract class VerifyStopCardApk @Inject constructor(private val execOperations: ExecOperations) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val recoveryDirectory: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @get:Input
    abstract val signerSha256: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val apkSignerJar: RegularFileProperty

    @TaskAction
    fun verify() {
        val artifacts = checkNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
            "Missing APK output metadata in ${apkDirectory.get()}"
        }
        check(artifacts.elements.isNotEmpty()) { "No APK outputs in ${apkDirectory.get()}" }
        val expectedSigner = signerSha256.get()
        for (artifact in artifacts.elements) {
            val apk = File(artifact.outputFile)
            verifyContents(apk, expectedSigner)
            if (expectedSigner.isNotEmpty()) verifySigningCertificate(apk, expectedSigner)
            logger.lifecycle("Verified ${apk.name}")
        }
    }

    private fun verifyContents(apk: File, expectedSigner: String) {
        ZipFile(apk).use { zip ->
            val entryAssetPath = "assets/xposed_init"
            val requiredAssets = listOf(
                entryAssetPath,
                "assets/recovery/module.prop",
                "assets/recovery/service.sh",
                "assets/recovery/disable.sh",
                "assets/recovery/post-fs-data.sh",
            )
            for (name in requiredAssets) {
                val entry = zip.getEntry(name)
                check(entry != null && !entry.isDirectory && entry.size > 0) { "${apk.name} is missing $name" }
                if (name.startsWith("assets/recovery/")) {
                    val expected = recoveryDirectory.file(name.substringAfterLast('/')).get().asFile.readBytes()
                    check(zip.getInputStream(entry).use { it.readBytes() }.contentEquals(expected)) {
                        "${apk.name} contains a different $name"
                    }
                }
            }
            val entryClass = zip.getInputStream(zip.getEntry(entryAssetPath)).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }.singleOrNull()
            }
            check(entryClass != null && entryClass == "io.github.user4ooksk.stopcard.module.StopCardModule") {
                "${apk.name} has an unexpected Xposed entry point in assets/xposed_init"
            }
            val entryDescriptor = "L${entryClass.replace('.', '/')};"
            val roomDescriptor = "Lio/github/user4ooksk/stopcard/data/db/StopDatabase_Impl;"
            val classes = mutableSetOf<String>()
            var foundSigner = expectedSigner.isEmpty()
            val dexName = Regex("classes[0-9]*\\.dex")
            for (entry in zip.entries().asSequence().filter { dexName.matches(it.name) }) {
                val dex = DexContents(zip.getInputStream(entry).use { it.readBytes() })
                for (descriptor in dex.classDescriptors()) {
                    check(!descriptor.startsWith("Lde/robv/android/xposed/")) {
                        "${apk.name} bundles a compile-only Xposed API class: $descriptor"
                    }
                    classes += descriptor
                }
                if (!foundSigner) foundSigner = dex.containsString(expectedSigner)
            }
            check(entryDescriptor in classes) { "${apk.name} is missing $entryClass in DEX" }
            check(roomDescriptor in classes) { "${apk.name} is missing StopDatabase_Impl in DEX" }
            // R8 can inline MODULE_SIGNER_SHA256, so check the resulting DEX string table.
            check(foundSigner) { "${apk.name} is missing the expected MODULE_SIGNER_SHA256 value in DEX" }
        }
    }

    private fun verifySigningCertificate(apk: File, expectedSigner: String) {
        val output = ByteArrayOutputStream()
        execOperations.javaexec {
            classpath(apkSignerJar.get().asFile)
            mainClass.set("com.android.apksigner.ApkSignerTool")
            args("verify", "--print-certs", apk.absolutePath)
            standardOutput = output
        }
        val certificateLine = Regex("^Signer #\\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$")
        val signers = output.toString(Charsets.UTF_8).lineSequence()
            .mapNotNull { certificateLine.matchEntire(it)?.groupValues?.get(1)?.lowercase() }
            .toList()
        check(signers == listOf(expectedSigner)) {
            "${apk.name} signing certificate does not match MODULE_SIGNER_SHA256"
        }
    }
}

private class DexContents(private val bytes: ByteArray) {
    private val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    // DEX 041 can hold multiple logical DEX files with container-relative table offsets.
    private fun headers() = sequence {
        var offset = 0
        do {
            check(data.getInt(offset) == 0x0a786564) { "Invalid DEX header at $offset" }
            val size = data.getInt(offset + 0x20)
            check(size in 0x70..(bytes.size - offset)) { "Invalid DEX size at $offset" }
            yield(offset)
            offset += size
        } while (offset < bytes.size)
    }

    fun classDescriptors() = headers().flatMap { header ->
        val stringIds = data.getInt(header + 0x3c)
        val typeIds = data.getInt(header + 0x44)
        val classCount = data.getInt(header + 0x60)
        val classDefs = data.getInt(header + 0x64)
        (0 until classCount).asSequence().map { index ->
            val typeIndex = data.getInt(classDefs + index * 32)
            string(stringIds, data.getInt(typeIds + typeIndex * Int.SIZE_BYTES))
        }
    }

    fun containsString(value: String) = headers().any { header ->
        val stringCount = data.getInt(header + 0x38)
        val stringIds = data.getInt(header + 0x3c)
        (0 until stringCount).any { string(stringIds, it) == value }
    }

    private fun string(stringIds: Int, index: Int): String {
        var start = data.getInt(stringIds + index * Int.SIZE_BYTES)
        // Skip the ULEB128 UTF-16 length, then read the zero-terminated MUTF-8 data.
        while (bytes[start++].toInt() < 0) { }
        var end = start
        while (bytes[end].toInt() != 0) end++
        // Class descriptors and digest comparisons use ASCII.
        return String(bytes, start, end - start, Charsets.UTF_8)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)

    implementation(libs.kotlinx.coroutines.android)
    compileOnly(libs.xposed.api)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.xposed.api)
}
