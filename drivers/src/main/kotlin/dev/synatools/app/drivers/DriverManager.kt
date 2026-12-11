package dev.synatools.app.drivers

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile

class DriverManager(private val context: Context) {

  companion object {
    private const val TAG = "SynaTools-DrvMgr"
    private const val MAX_IMPORT_BYTES = 768L * 1024 * 1024
  }

  private val storageDir get() = DriverStorage.getDriversDir(context)
  private val json = Json { prettyPrint = true }

  suspend fun importDriverFromUri(uri: Uri, fileName: String): Result<DriverMetadata> = withContext(Dispatchers.IO) {
    try {
      require(fileName.isNotBlank() && File(fileName).name == fileName && fileName !in setOf(".", "..")) {
        "Invalid driver filename"
      }
      val destFile = File(storageDir, fileName)
      context.contentResolver.openInputStream(uri)?.use { input ->
        FileOutputStream(destFile).use { output ->
          val buffer = ByteArray(64 * 1024)
          var total = 0L
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= MAX_IMPORT_BYTES) { "Driver import exceeds the 768 MiB limit." }
            output.write(buffer, 0, count)
          }
        }
      } ?: return@withContext Result.failure(IllegalStateException("Cannot open input stream for URI: $uri"))

      var libName = "libvulkan_freedreno.so"
      var metaDesc = ""
      var metaName = fileName
      var metaVersion = "custom"
      var platformAbi = "android-bionic"
      val archiveEntries = mutableListOf<String>()
      val nativeLibraries = mutableListOf<String>()
      val jsonManifests = mutableListOf<String>()
      val abiLibraries = linkedMapOf<String, String>()
      var packageKind = DriverPackageKind.UNKNOWN
      when (destFile.extension.lowercase()) {
        "zip" -> ZipFile(destFile).use { zip ->
          val entries = zip.entries()
          while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val normalized = entry.name.replace('\\', '/')
            archiveEntries += normalized
            if (normalized.substringAfterLast('/').endsWith(".so", ignoreCase = true)) nativeLibraries += normalized
            if (normalized.endsWith(".json", ignoreCase = true)) jsonManifests += normalized
          }
          val metaEntry = zip.getEntry("meta.json")
          if (metaEntry != null) {
            val text = zip.getInputStream(metaEntry).bufferedReader().use { it.readText() }
            val obj = Json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
            obj?.get("libraryName")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { libName = it }
            obj?.get("description")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { metaDesc = it }
            obj?.get("name")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { metaName = it }
            obj?.get("driverVersion")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { metaVersion = it }
            obj?.get("abi")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { platformAbi = it }
          }
          val report = UniversalDriverArchiveInspector.inspect(destFile)
          packageKind = report.kind
          abiLibraries.putAll(report.abiLibraries.mapKeys { it.key.androidName })
          if (report.abiLibraries.isNotEmpty()) {
            val preferredAbi = android.os.Build.SUPPORTED_ABIS
              .mapNotNull { abi -> report.abiLibraries.keys.firstOrNull { it.androidName.equals(abi, true) } }
              .firstOrNull()
              ?: report.abiLibraries.keys.firstOrNull()
            libName = preferredAbi?.let { report.abiLibraries[it] } ?: libName
          }
        }
        "so" -> {
          require(destFile.name.contains("vulkan", ignoreCase = true)) { "Standalone library is not named as a Vulkan ICD." }
          val abi = UniversalDriverArchiveInspector.inspectStandaloneLibrary(destFile)
          libName = destFile.name
          abiLibraries[abi.androidName] = destFile.name
          packageKind = DriverPackageKind.VULKAN_ICD
          archiveEntries += destFile.name
          nativeLibraries += destFile.name
        }
        "json" -> {
          val text = destFile.readText()
          val obj = Json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
          obj?.get("libraryName")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { libName = it }
          obj?.get("name")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { metaName = it }
          obj?.get("driverVersion")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { metaVersion = it }
          obj?.get("abi")?.toString()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }?.let { platformAbi = it }
          jsonManifests += destFile.name
          archiveEntries += destFile.name
        }
        else -> return@withContext Result.failure(IllegalArgumentException("Unsupported driver input. Choose a .zip archive, Vulkan .so, or JSON manifest."))
      }

      if (destFile.extension.equals("zip", ignoreCase = true) && nativeLibraries.none { it.substringAfterLast('/').contains("vulkan", ignoreCase = true) }) {
        return@withContext Result.failure(IllegalArgumentException("Archive contains no Vulkan ICD .so library. Companion files were inspected but cannot be activated as a graphics driver."))
      }

      val gpuSupport = GpuSupportParser.parse(
        assetName = fileName,
        releaseName = metaName,
        tagName = metaVersion,
        bodyText = metaDesc
      )
      val driverType = GpuSupportParser.inferDriverType(
        assetName = fileName,
        releaseName = metaName,
        bodyText = metaDesc,
        libraryName = libName
      )

      val meta = DriverMetadata(
        id = fileName.substringBeforeLast("."),
        name = metaName,
        version = metaVersion,
        author = "User Imported",
        description = metaDesc,
        downloadUrl = "",
        fileName = fileName,
        fileSize = destFile.length(),
        libraryName = libName,
        gpuSupport = gpuSupport,
        driverType = driverType,
        isInstalled = true,
        localPath = destFile.absolutePath,
        archiveEntries = archiveEntries.sorted(),
        nativeLibraries = nativeLibraries.sorted(),
        jsonManifests = jsonManifests.sorted(),
        platformAbi = platformAbi,
        supportedAbis = abiLibraries.keys,
        abiLibraries = abiLibraries,
        packageKind = packageKind
      )
      Result.success(meta)
    } catch (e: Exception) {
      File(storageDir, fileName).takeIf { it.exists() }?.delete()
      Result.failure(e)
    }
  }

  private fun isArm64LibraryPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.startsWith("lib64/") || "/lib64/" in lower || "arm64-v8a" in lower || "/arm64/" in lower || lower.startsWith("libvulkan_")
  }

  private fun validateArm64VulkanElf(input: InputStream, source: String) {
    val header = ByteArray(20)
    var offset = 0
    while (offset < header.size) {
      val count = input.read(header, offset, header.size - offset)
      require(count > 0) { "Truncated ELF header in $source" }
      offset += count
    }
    require(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
      header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()) {
      "$source is not a valid ELF shared library."
    }
    require(header[4].toInt() == 2) { "$source is not a 64-bit ELF library." }
    val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
    require(machine == 183) { "$source is not an ARM64/AArch64 library (ELF machine=$machine)." }
  }

  fun buildConfigJson(
    targetPackage: String,
    driver: DriverMetadata,
    skiaRenderer: String = "default",
    mode: String = "patch",
    carrierPackage: String = ""
  ): String {
    require(targetPackage.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
      "Invalid target application package name."
    }
    require(driver.driverType == DriverType.TURNIP) {
      "${driver.driverType.label} does not have an enabled SynaTools runtime backend yet. The archive can be inspected, but activation is blocked to prevent loading an incompatible driver."
    }
    require(driver.packageKind != DriverPackageKind.ROOT_MODULE && driver.packageKind != DriverPackageKind.VENDOR_STACK) {
      "This is a complete vendor/module package, not an app-local Vulkan ICD. It needs a dedicated module installer and device-specific compatibility checks."
    }
    require(!(driver.localPath?.endsWith(".json", ignoreCase = true) == true && driver.nativeLibraries.isEmpty())) {
      "This JSON manifest has no associated Vulkan .so library; import the matching driver archive or library."
    }
    require(!(driver.localPath?.endsWith(".so", ignoreCase = true) == true && !driver.libraryName.contains("vulkan", ignoreCase = true))) {
      "Only a Vulkan ICD .so can be activated."
    }
    require(!driver.platformAbi.contains("glibc", ignoreCase = true)) {
      "${driver.name} targets ${driver.platformAbi}, not Android/Bionic."
    }

    val gpu = GpuDetector.detect()
    require(gpu.family == GpuFamily.ADRENO) {
      "The current native runtime uses the Adreno/Turnip loader. Detected ${gpu.displayName}; this backend cannot safely activate on this GPU yet."
    }
    require(driver.gpuSupport.isCompatibleWith(gpu) == CompatibilityStatus.COMPATIBLE) {
      "Driver compatibility is not confirmed for ${gpu.displayName}: ${driver.gpuSupport.note}"
    }

    var resolvedLibName = driver.libraryName
    var verifiedKind = driver.packageKind
    var verifiedAbi = driver.abiLibraries

    val packageFile = driver.localPath?.let { File(it) }?.takeIf { it.exists() }
      ?: File(storageDir, driver.fileName).takeIf { it.exists() }

    if (packageFile != null && packageFile.extension.equals("zip", ignoreCase = true)) {
      val report = UniversalDriverArchiveInspector.inspect(packageFile)
      verifiedKind = report.kind
      verifiedAbi = report.abiLibraries.mapKeys { it.key.androidName }
      require(report.kind == DriverPackageKind.VULKAN_ICD) {
        "Archive type ${report.kind} is not supported by the app-local Turnip backend."
      }
      resolvedLibName = report.libraryFor(AndroidDriverAbi.ARM64_V8A)
        ?: throw IllegalArgumentException("This build contains no ARM64 Vulkan ICD. The current native bridge is arm64-v8a only.")
    } else if (packageFile != null && packageFile.extension.equals("so", ignoreCase = true)) {
      val abi = UniversalDriverArchiveInspector.inspectStandaloneLibrary(packageFile)
      require(abi == AndroidDriverAbi.ARM64_V8A) {
        "The current native bridge is arm64-v8a only; this library targets ${abi.androidName}."
      }
      verifiedKind = DriverPackageKind.VULKAN_ICD
      verifiedAbi = mapOf(abi.androidName to packageFile.name)
      resolvedLibName = packageFile.name
    } else {
      require(verifiedKind == DriverPackageKind.VULKAN_ICD) {
        "Driver archive must be downloaded or imported and inspected before activation."
      }
      require("arm64-v8a" in verifiedAbi) {
        "No verified ARM64 Vulkan library is available for the current native bridge."
      }
    }

    resolvedLibName = resolvedLibName.replace('\\', '/')
    require(resolvedLibName.isNotBlank() && !resolvedLibName.startsWith('/') &&
      resolvedLibName.split('/').none { it == ".." || it == "." || it.isBlank() }) {
      "Driver metadata contains an unsafe Vulkan library path."
    }

    val config = DriverConfig(
      driverDir = if (mode == "root") "/data/adb/synatools/drivers/$targetPackage" else "/data/user/0/$targetPackage/files/turnip/${driver.id}",
      driverName = resolvedLibName,
      hookLibDir = "",
      skiaRenderer = skiaRenderer.lowercase().takeIf { it in setOf("default", "skiavk", "skiagl") } ?: "default",
      driverId = driver.id,
      driverTitle = driver.name,
      mode = mode,
      carrierPackage = carrierPackage,
      targetGpuFamily = gpu.family.name,
      driverType = driver.driverType.name,
      packageKind = verifiedKind.name,
      targetAbi = "arm64-v8a"
    )
    return json.encodeToString(config)
  }

  fun deleteDriver(driver: DriverMetadata): Boolean {
    val file = driver.localPath?.let { File(it) } ?: File(storageDir, driver.fileName)
    return if (file.exists()) {
      file.delete()
    } else false
  }
}
