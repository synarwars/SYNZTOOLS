package dev.synatools.app.drivers

import java.io.File
import java.util.zip.ZipFile

/**
 * Read-only inventory of a complete driver archive.
 *
 * This deliberately separates archive inspection from activation: every entry is inventoried,
 * while only a validated Android/Bionic Vulkan ICD may be selected by an activation backend.
 */
object DriverArchiveInspector {
  private const val MAX_METADATA_BYTES = 1024 * 1024

  data class Entry(
    val path: String,
    val size: Long,
    val compressedSize: Long,
    val category: String,
    val abiHint: String,
    val elfClass: Int? = null,
    val elfMachine: Int? = null
  )

  data class Report(
    val archiveName: String,
    val archiveBytes: Long,
    val entries: List<Entry>,
    val nativeLibraries: List<String>,
    val jsonManifests: List<String>,
    val xmlMetadata: List<String>,
    val scripts: List<String>,
    val firmwareAndBlobs: List<String>,
    val vulkanCandidates: List<Entry>,
    val metadataFiles: List<String>,
    val warnings: List<String>
  ) {
    val totalUncompressedBytes: Long get() = entries.sumOf { it.size }
    val hasAndroidArm64VulkanCandidate: Boolean
      get() = vulkanCandidates.any { it.elfClass == 2 && it.elfMachine == 183 && it.abiHint == "arm64-v8a" }
  }

  fun inspect(file: File): Report {
    require(file.isFile && file.canRead()) { "Driver archive is not readable: ${file.name}" }
    val entries = mutableListOf<Entry>()
    val warnings = mutableListOf<String>()
    val json = mutableListOf<String>()
    val xml = mutableListOf<String>()
    val scripts = mutableListOf<String>()
    val firmware = mutableListOf<String>()
    val metadata = mutableListOf<String>()

    ZipFile(file).use { zip ->
      val enumeration = zip.entries()
      while (enumeration.hasMoreElements()) {
        val item = enumeration.nextElement()
        if (item.isDirectory) continue
        val normalized = item.name.replace('\\\\', '/')
        if (normalized.startsWith('/') || normalized.split('/').any { it == ".." || it == "." }) {
          warnings += "Unsafe archive path ignored: ${item.name}"
          continue
        }
        val lower = normalized.lowercase()
        val base = lower.substringAfterLast('/')
        val abi = when {
          "arm64-v8a" in lower || "/lib64/" in "/$lower" || lower.startsWith("lib64/") -> "arm64-v8a"
          "armeabi-v7a" in lower || "/lib/" in "/$lower" || lower.startsWith("lib/") -> "armeabi-v7a"
          "x86_64" in lower -> "x86_64"
          "x86" in lower -> "x86"
          else -> "unknown"
        }
        val category = when {
          base.endsWith(".so") -> "native-library"
          base.endsWith(".json") -> "json-manifest"
          base.endsWith(".xml") -> "xml-metadata"
          base.endsWith(".sh") || base.endsWith(".rc") || base.endsWith(".script") -> "script"
          "firmware" in lower || base.endsWith(".fw") || base.endsWith(".bin") -> "firmware-or-binary"
          else -> "other"
        }
        val elf = if (base.endsWith(".so")) readElfIdentity(zip, item) else null
        val entry = Entry(
          path = normalized,
          size = item.size.coerceAtLeast(0L),
          compressedSize = item.compressedSize.coerceAtLeast(0L),
          category = category,
          abiHint = abi,
          elfClass = elf?.first,
          elfMachine = elf?.second
        )
        entries += entry
        when (category) {
          "json-manifest" -> json += normalized
          "xml-metadata" -> xml += normalized
          "script" -> scripts += normalized
          "firmware-or-binary" -> firmware += normalized
        }
        if (base == "meta.json" || base == "manifest.json" || base == "module.prop" ||
          base == "updater-script" || base == "update-binary") metadata += normalized
        if (entry.size > 0 && entry.compressedSize == 0L) {
          warnings += "Entry has a suspicious zero compressed size: $normalized"
        } else if (entry.compressedSize > 0 && entry.size / entry.compressedSize.coerceAtLeast(1L) > 200) {
          warnings += "Entry has a high compression ratio: $normalized"
        }
      }
      val vulkan = entries.filter {
        it.path.substringAfterLast('/').contains("vulkan", ignoreCase = true) &&
          it.path.endsWith(".so", ignoreCase = true)
      }
      return Report(
        archiveName = file.name,
        archiveBytes = file.length(),
        entries = entries.sortedBy { it.path },
        nativeLibraries = entries.filter { it.category == "native-library" }.map { it.path }.sorted(),
        jsonManifests = json.sorted(),
        xmlMetadata = xml.sorted(),
        scripts = scripts.sorted(),
        firmwareAndBlobs = firmware.sorted(),
        vulkanCandidates = vulkan,
        metadataFiles = metadata.sorted(),
        warnings = warnings.distinct().sorted()
      )
    }
  }

  private fun readElfIdentity(zip: ZipFile, entry: java.util.zip.ZipEntry): Pair<Int, Int>? {
    return runCatching {
      zip.getInputStream(entry).use { input ->
        val header = ByteArray(20)
        var offset = 0
        while (offset < header.size) {
          val read = input.read(header, offset, header.size - offset)
          if (read <= 0) return@use null
          offset += read
        }
        if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
          header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) return@use null
        val elfClass = header[4].toInt() and 0xff
        val littleEndian = (header[5].toInt() and 0xff) == 1
        if (!littleEndian) return@use null
        val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
        elfClass to machine
      }
    }.getOrNull()
  }
}
