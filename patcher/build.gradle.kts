plugins {
  id("com.android.library")
}

android {
  namespace = "dev.synatools.app.patcher"
  compileSdk = 36

  defaultConfig {
    minSdk = 28
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

dependencies {
  implementation("io.github.reandroid:ARSCLib:1.3.5")
  implementation("com.android.tools.build:apksig:9.0.1")

  testImplementation("junit:junit:4.13.2")
}

val verifyPatcherPayload by tasks.registering {
  dependsOn(":bootstrap:generateBootstrapDex", ":bridge:packageNativeLibsToPatcherResources")
  doLast {
    val resourcesDir = file("src/main/resources")
    val dex = File(resourcesDir, "bootstrap.dex")
    if (!dex.exists() || dex.length() < 128) {
      throw GradleException("Generated SynaTools bootstrap DEX is missing or invalid: ${dex.absolutePath}")
    }
    dex.inputStream().use { input ->
      val magic = ByteArray(4)
      if (input.read(magic) != 4 || !magic.contentEquals("dex\n".toByteArray())) {
        throw GradleException("Generated bootstrap payload is not a valid DEX file.")
      }
    }
    val arm64Dir = File(resourcesDir, "arm64-v8a")
    listOf("libsynatools_bridge.so.bin", "libbytehook.so.bin", "libshadowhook.so.bin").forEach { name ->
      val library = File(arm64Dir, name)
      if (!library.exists() || library.length() < 20) {
        throw GradleException("Required generated native payload is missing: ${library.absolutePath}")
      }
      library.inputStream().use { input ->
        val header = ByteArray(20)
        if (input.read(header) != 20 || header[0] != 0x7f.toByte() ||
          header[1] != 'E'.code.toByte() || header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte() ||
          header[4].toInt() != 2 || (header[18].toInt() and 0xff) != 183 || (header[19].toInt() and 0xff) != 0) {
          throw GradleException("Native payload $name is not an ARM64 ELF shared library.")
        }
      }
    }
  }
}

tasks.named("preBuild") {
  dependsOn(verifyPatcherPayload)
}

// ApkPatcherTest consumes the vkprobe APK as an integration-test fixture.
// Android's concrete test task is testDebugUnitTest (not the lifecycle "test" task).
tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
  dependsOn(":spike:vkprobe:assembleDebug")
}
