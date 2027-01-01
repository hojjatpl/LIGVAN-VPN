plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "ir.hojjat.aethervpn"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "ir.hojjat.aethervpn"
        minSdk = 26
        targetSdk = 35
        versionCode = 152
        versionName = "1.00"
        // -PligvanAbi=arm64-v8a | armeabi-v7a | universal (default)
        val ligvanAbi = (project.findProperty("ligvanAbi") as String?) ?: "universal"
        ndk {
            when (ligvanAbi) {
                "arm64-v8a" -> abiFilters += "arm64-v8a"
                "armeabi-v7a" -> abiFilters += "armeabi-v7a"
                else -> abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }
    signingConfigs {
        create("ligvan") {
            // H-01: keystore lives OUTSIDE the tree; path via env.
            storeFile = file(System.getenv("LIGVAN_KS_PATH")
                ?: "debug.keystore")
            storePassword = System.getenv("LIGVAN_KS_PASS")
            keyAlias = "androiddebugkey"
            keyPassword = System.getenv("LIGVAN_KS_PASS")
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("ligvan") }
        release { signingConfig = signingConfigs.getByName("ligvan"); isMinifyEnabled = false }
    }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }
    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.srcDirs("src")
            kotlin.srcDirs("src")
            res.srcDirs("res")
            assets.srcDirs("assets")
            jniLibs.srcDirs("jniLibs")
        }
    }
}
dependencies {
    implementation(files("libs/hev-classes.jar"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    // @Preview for the three aperture states (spec section 2;
    // version from the Compose BOM, no navigation/icons bloat).
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    // ProxyController override: lend the live exit to the Mozilla
    // sign-in WebView (Relay PageProxy). AAR prefetched into
    // toolchain/m2 for the offline build.
    implementation("androidx.webkit:webkit:1.12.1")
}
tasks.withType<JavaCompile>().configureEach {
    options.isFork = false
    options.isIncremental = false
}
gradle.projectsEvaluated {
    tasks.withType<JavaCompile>().configureEach {
        options.isFork = false
        options.isIncremental = false
        println("JAVAC fork=${options.isFork} incremental=${options.isIncremental}")
    }
}
// Environment workaround: Java localhost TCP is blocked here, so Gradle's
// worker-daemon javac cannot connect. Compile in-process instead (same sources).
gradle.projectsEvaluated {
    tasks.withType<JavaCompile>().configureEach {
        val task = this
        actions.clear()
        doLast {
            val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
            val fm = compiler.getStandardFileManager(null, null, Charsets.UTF_8)
            val sources = task.source.files.filter { it.name.endsWith(".java") }
            val dest = task.destinationDirectory.get().asFile; dest.mkdirs()
            val cp = (task.classpath.files + task.options.bootstrapClasspath?.files.orEmpty()).joinToString(":") { it.absolutePath }
            val opts = listOf("-classpath", cp, "-d", dest.absolutePath, "-encoding", "UTF-8", "-source", "17", "-target", "17")
            val units = fm.getJavaFileObjectsFromFiles(sources)
            val ok = compiler.getTask(null, fm, null, opts, null, units).call()
            if (!ok) throw GradleException("in-process javac failed")
            println("in-process javac compiled ${sources.size} Java sources")
        }
    }
}
