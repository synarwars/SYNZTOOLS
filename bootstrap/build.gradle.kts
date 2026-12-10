import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.io.InputStream
import java.io.OutputStream

plugins {
  id("com.android.library")
}

android {
  namespace = "dev.synatools.app.bootstrap"
  compileSdk = 36

  defaultConfig {
    minSdk = 28
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }
}

dependencies {
  implementation("com.bytedance:bytehook:1.1.1")
  implementation("com.bytedance.android:shadowhook:1.1.1")
}

tasks.register("generateBootstrapDex") {
  dependsOn("compileReleaseJavaWithJavac")

  val sdkDir = File(System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME") ?: throw GradleException("Android SDK path is not configured"))
  val buildToolsDir = File(sdkDir, "build-tools/36.0.0")
  val d8Path = File(buildToolsDir, "d8").absolutePath
  val androidJar = File(sdkDir, "platforms/android-36/android.jar").absolutePath
  if (!File(d8Path).exists()) throw GradleException("Android D8 tool not found: $d8Path")
  if (!File(androidJar).exists()) throw GradleException("Android platform android.jar not found: $androidJar")
  val classesDir = layout.buildDirectory.dir("intermediates/javac/release/compileReleaseJavaWithJavac/classes")
  val outputDir = layout.buildDirectory.dir("outputs/dex")
  val patcherResourcesDir = file("${project.rootDir}/patcher/src/main/resources")

  doLast {
    val outDex = outputDir.get().asFile
    outDex.mkdirs()

    val classFiles = fileTree(classesDir.get().asFile).matching {
      include("**/*.class")
    }.files.map { it.absolutePath }

    if (classFiles.isEmpty()) {
      throw GradleException("No class files found in ${classesDir.get().asFile}")
    }

    val extractedJarDir = File(outDex, "extracted-jars")
    extractedJarDir.mkdirs()

    val depJars = mutableListOf<String>()
    configurations.getByName("releaseRuntimeClasspath").files.forEach { file ->
      when (file.extension) {
        "jar" -> {
          // Skip kotlin-stdlib or heavy runtimes if not needed, or include them if shadowhook needs them
          // Bytehook and shadowhook don't depend on kotlin-stdlib; shadowhook is pure java/c++
          depJars.add(file.absolutePath)
        }
        "aar" -> {
          val zip = ZipFile(file)
          val entry: ZipEntry? = zip.getEntry("classes.jar")
          if (entry != null) {
            val targetJar = File(extractedJarDir, "${file.nameWithoutExtension}-classes.jar")
            val input: InputStream = zip.getInputStream(entry)
            val output: OutputStream = targetJar.outputStream()
            input.use { inStream ->
              output.use { outStream ->
                inStream.copyTo(outStream)
              }
            }
            depJars.add(targetJar.absolutePath)
            logger.lifecycle("Extracted classes.jar from ${file.name} to ${targetJar.name}")
          }
          zip.close()
        }
      }
    }

    val args = mutableListOf(
      d8Path,
      "--release",
      "--min-api", "28",
      "--lib", androidJar,
      "--output", outDex.absolutePath
    )
    args.addAll(classFiles)
    args.addAll(depJars)

    logger.lifecycle("Running d8 with inputs: ${classFiles.size} classes, ${depJars.size} jars")
    val process = ProcessBuilder(args).inheritIO().start()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("D8 failed with exit code $exitCode")
    }

    // Copy generated classes.dex to patcher resources as bootstrap.dex
    val generatedDex = File(outDex, "classes.dex")
    if (!generatedDex.exists() || generatedDex.length() == 0L) {
      throw GradleException("D8 did not produce classes.dex in ${outDex.absolutePath}; refusing to package a stale bootstrap.")
    }
    patcherResourcesDir.mkdirs()
    val targetDex = File(patcherResourcesDir, "bootstrap.dex")
    generatedDex.copyTo(targetDex, overwrite = true)
    logger.lifecycle("Bootstrap DEX copied to ${targetDex.absolutePath} (${targetDex.length()} bytes)")
  }
}
