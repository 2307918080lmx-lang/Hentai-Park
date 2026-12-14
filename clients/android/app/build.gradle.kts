import com.android.build.api.variant.FilterConfiguration
import java.util.Properties
import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application") version "9.1.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
}

val repo = rootDir.resolve("../..").canonicalFile
val packageVersion = Regex("""(?m)^version: ([^+\s]+)\+(\d+)""")
    .find(repo.resolve("pubspec.yaml").readText())!!.groupValues
val generated = layout.buildDirectory.dir("generated/park")
val runtimeAssets = layout.buildDirectory.dir("generated/sourceAssets")
val secureStorage = layout.buildDirectory.dir("generated/secureStorage")
val targets = providers.gradleProperty("parkAbis").orElse("armeabi-v7a,arm64-v8a,x86_64")
val abis = targets.get().split(',')
val releaseCodes = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86_64" to 4)
require(abis.isNotEmpty() && abis.distinct() == abis && abis.all(releaseCodes::containsKey))
val signingFile = repo.resolve("android/key.properties")

android {
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    namespace = "com.hentaipark.hentai_park"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "com.hentaipark.hentai_park"
        minSdk = 24
        targetSdk = 36
        versionCode = packageVersion[2].toInt()
        versionName = packageVersion[1]
        if (abis.size == 1) ndk { abiFilters += abis }
    }
    splits.abi {
        isEnable = abis.size > 1
        reset()
        include(*abis.toTypedArray())
        isUniversalApk = false
    }
    if (signingFile.isFile) {
        val keys = Properties().apply { signingFile.inputStream().use(::load) }
        val official = signingConfigs.create("official") {
            storeFile = signingFile.parentFile.resolve("app").resolve(keys.getProperty("storeFile"))
            storePassword = keys.getProperty("storePassword")
            keyAlias = keys.getProperty("keyAlias")
            keyPassword = keys.getProperty("keyPassword")
        }
        buildTypes.getByName("release").signingConfig = official
    }
    buildFeatures { compose = true }
    if (providers.gradleProperty("parkSiteTests").orNull == "true") {
        buildTypes.getByName("debug").applicationIdSuffix = ".sitetests"
        sourceSets["debug"].apply {
            kotlin.directories.add(repo.resolve("tests/android/src").path)
            manifest.srcFile(repo.resolve("tests/android/AndroidManifest.xml"))
        }
    }
    sourceSets["main"].apply {
        kotlin.directories.add(generated.get().dir("kotlin").asFile.path)
        java.srcDir(secureStorage.get().dir("java"))
        assets.srcDir(secureStorage.get().dir("assets"))
        jniLibs.directories.add(generated.get().dir("jniLibs").asFile.path)
        assets.srcDir(runtimeAssets.get().asFile)
        assets.srcDir(layout.buildDirectory.dir("generated/contentAssets").get().asFile)
    }
}
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    variant.outputs.forEach { output ->
        val abi = output.filters.singleOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
            ?.identifier ?: abis.single()
        output.versionCode.set(releaseCodes.getValue(abi) * 1000 + packageVersion[2].toInt())
    }
}
val ndkDir = androidComponents.sdkComponents.ndkDirectory
val buildCore by tasks.registering(Exec::class) {
    inputs.files(repo.resolve("Cargo.toml"), repo.resolve("Cargo.lock"), repo.resolve("tools/build_android_core.py"))
    inputs.dir(repo.resolve("native/park-ffi"))
    inputs.dir(repo.resolve("native/park-storage"))
    inputs.dir(repo.resolve("native/park-media"))
    inputs.dir(repo.resolve("native/park-net"))
    inputs.dir(repo.resolve("native/park-runtime"))
    inputs.file(repo.resolve("assets/runtime/park_runtime.js"))
    inputs.dir(repo.resolve("native/park-domain"))
    inputs.dir(repo.resolve("assets/i18n"))
    inputs.files(repo.resolve("assets/public-contract.json"), repo.resolve("assets/search/TSCharacters.txt"),
        repo.resolve("clients/web/packages/domain-model/src/block-vocabulary.json"))
    inputs.dir(repo.resolve("tools/park-bindgen"))
    inputs.property("abis", targets)
    outputs.dir(generated)
    workingDir(repo)
    commandLine("python", "tools/build_android_core.py", ndkDir.get().asFile, generated.get().asFile, targets.get())
}
val buildSourceAssets = tasks.register<Exec>("buildSourceAssets") {
    inputs.files(repo.resolve("clients/web/scripts/build-polyfills.mjs"), repo.resolve("clients/web/pnpm-lock.yaml"),
        repo.resolve("clients/web/apps/source-runner/package.json"))
    val output=runtimeAssets.get().file("park_polyfills.js").asFile
    outputs.file(output)
    workingDir(repo)
    commandLine("node","clients/web/scripts/build-polyfills.mjs",output.path)
}
// 沿用旧安装的 Android Keystore 实现与选项；只编译其原生 Java 部分。
val secureLock = repo.resolve("pubspec.lock").readText().substringAfter("  flutter_secure_storage:\n").substringBefore("\n  flutter_secure_storage_darwin:")
val secureVersion = Regex("version: \"([^\"]+)\"").find(secureLock)!!.groupValues[1]
val secureHash = Regex("sha256: ([a-f0-9]{64})").find(secureLock)!!.groupValues[1]
val secureArchive = layout.buildDirectory.file("downloads/flutter_secure_storage-$secureVersion.tar.gz")
val fetchSecureStorage = tasks.register("fetchSecureStorage") {
    inputs.property("sha256", secureHash)
    outputs.file(secureArchive)
    doLast {
        val file = secureArchive.get().asFile
        fun verified(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == secureHash
        if (!file.isFile || !verified(file.readBytes())) {
            val connection = URI("https://pub.dev/api/archives/flutter_secure_storage-$secureVersion.tar.gz").toURL().openConnection()
            connection.connectTimeout = 20000
            connection.readTimeout = 60000
            val bytes = connection.getInputStream().use { it.readBytes() }
            check(verified(bytes))
            file.parentFile.mkdirs()
            file.writeBytes(bytes)
        }
    }
}
val prepareSecureStorage = tasks.register<Sync>("prepareSecureStorage") {
    dependsOn(fetchSecureStorage)
    val archive = tarTree(resources.gzip(secureArchive))
    from(archive) {
        include("android/src/main/java/**/*.java")
        exclude("**/FlutterSecureStoragePlugin.java")
        eachFile { path = "java/" + path.removePrefix("android/src/main/java/") }
    }
    from(archive) {
        include("LICENSE")
        eachFile { path = "assets/licenses/flutter_secure_storage.txt" }
    }
    includeEmptyDirs = false
    into(secureStorage)
}
val packageContentAssets = tasks.register<Sync>("packageContentAssets") {
    from(repo.resolve("LICENSE")) { into("licenses"); rename { "HentaiPark-AGPL-3.0-only.txt" } }
    from(repo.resolve("docs/licenses")) { include("*.txt"); into("licenses") }
    from(repo.resolve("assets/tag_translations")) { include("*/*.json"); into("tag_translations") }
    from(repo.resolve("assets/worldbook_terms")) { include("*.json"); into("worldbook_terms") }
    from(repo.resolve("assets/sources")) { include("*.js","index.json"); into("sources") }
    into(layout.buildDirectory.dir("generated/contentAssets"))
}
tasks.named("preBuild") { dependsOn(buildCore,buildSourceAssets,prepareSecureStorage,packageContentAssets) }

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("com.google.crypto.tink:tink-android:1.21.0")
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.window:window:1.2.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("androidx.media3:media3-exoplayer:1.9.2")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.2")
    implementation("androidx.media3:media3-ui:1.9.2")
    implementation("androidx.webkit:webkit:1.14.0")
}
