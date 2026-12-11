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
          input.copyTo(output)
        }
      } ?: return@withContext Result.failure(IllegalStateException("Cannot open input stream for URI: $uri"))

      var libName = "libvulkan_freedreno.so"
      var metaDesc = ""
      var metaName = fileName
      var metaVersion = "custom"
      var platformAbi = "android-bionic"
      val archiveEntries = mutableListOf<String>()
      val nativeLibraries = mutableListOf<String>()
      val jsonManifests = mutableListOf<String>()\n      val abiLibraries = linkedMapOf<String, String>()\n      var packageKind = DriverPackageKind.UNKNOWN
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
          libName = destFile.name
          destFile.inputStream().use { validateArm64VulkanElf(it, destFile.name) }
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
    require(driver.packageKind != DriverPackageKind.ROOT_MODULE && driver.packageKind != DriverPackageKind.VENDOR_STACK) {\n      "This archive is a complete vendor/module package, not a single app-local Vulkan ICD. It must use a dedicated module backend and device-specific compatibility checks."\n    }\n    require(driver.packageKind != DriverPackageKind.UNKNOWN || driver.driverType != DriverType.PANVK && driver.driverType != DriverType.VENDOR_STACK) {\n      "Unclassified package cannot be activated. Re-import and inspect its archive structure."\n    }\n    require(!(driver.localPath?.endsWith(".json", ignoreCase = true) == true && driver.nativeLibraries.isEmpty())) {
      "This JSON manifest has no associated Vulkan .so library; import the matching driver archive or library."
    }
    require(!(driver.localPath?.endsWith(".so", ignoreCase = true) == true && !driver.libraryName.contains("vulkan", ignoreCase = true))) {
      "Only a Vulkan ICD .so can be activated; this library can be inspected but is not a Vulkan ICD."
    }
    require(!driver.platformAbi.contains("glibc", ignoreCase = true)) {
      "${driver.name} targets ${driver.platformAbi}, not Android/Bionic; it can be inspected but cannot be activated on Android."
    }
    var resolvedLibName = driver.libraryName

    // Inspect meta.json from local zip file if present
    val zipFile = driver.localPath?.let { File(it) }?.takeIf { it.exists() }
      ?: File(storageDir, driver.fileName).takeIf { it.exists() }

    if (zipFile != null && zipFile.extension.equals("zip", ignoreCase = true)) {
      try {
        ZipFile(zipFile).use { zip ->
          val metaEntry = zip.getEntry("meta.json")
          val metaLibrary = metaEntry?.let { entry ->
            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            val element = Json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
            element?.get("libraryName")?.toString()?.removeSurrounding("\"")?.trim()
          }.orEmpty()
          val entries = zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".so", true) && it.name.substringAfterLast('/').contains("vulkan", true) }.toList()
          val metaBaseName = metaLibrary.substringAfterLast('/')
          val selected = entries.firstOrNull { it.name == metaLibrary && isArm64LibraryPath(it.name) }
            ?: entries.firstOrNull { it.name.substringAfterLast('/') == metaBaseName && isArm64LibraryPath(it.name) }
            ?: entries.sortedByDescending { if (isArm64LibraryPath(it.name)) 1 else 0 }.firstOrNull()
            ?: throw IllegalArgumentException("Archive contains no ARM64 Vulkan ICD .so")
          resolvedLibName = selected.name
          zip.getInputStream(selected).use { validateArm64VulkanElf(it, selected.name) }
        }
      } catch (e: Exception) {
        throw IllegalArgumentException("Could not resolve a valid ARM64 Vulkan ICD from ${zipFile.name}: ${e.message}", e)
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
      carrierPackage = carrierPackage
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
