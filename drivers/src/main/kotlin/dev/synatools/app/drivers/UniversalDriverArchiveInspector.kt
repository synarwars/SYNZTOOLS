package dev.synatools.app.drivers

import java.io.InputStream
import java.util.zip.ZipFile

enum class AndroidDriverAbi(val elfClass: Int, val elfMachine: Int, val androidName: String) {
  ARM64_V8A(2, 183, "arm64-v8a"),
  ARMEABI_V7A(1, 40, "armeabi-v7a"),
  X86_64(2, 62, "x86_64"),
  X86(1, 3, "x86")
}

@kotlinx.serialization.Serializable
enum class DriverPackageKind { VULKAN_ICD, VENDOR_STACK, ROOT_MODULE, UNKNOWN }

data class DriverArchiveReport(
  val kind: DriverPackageKind,
  val abiLibraries: Map<AndroidDriverAbi, String>,
  val nativeLibraries: List<String>,
  val manifests: List<String>,
  val hasFirmware: Boolean,
  val warnings: List<String>
) {
  fun libraryFor(abi: AndroidDriverAbi): String? = abiLibraries[abi]
}

/**
 * Inspects archive structure and ELF headers without extracting or executing archive contents.
 * This does not certify kernel, firmware, linker-namespace or GPU-family compatibility.
 */
object UniversalDriverArchiveInspector {
  private const val MAX_ENTRIES = 8192
  private const val MAX_ENTRY_BYTES = 256L * 1024 * 1024
  private const val MAX_TOTAL_BYTES = 768L * 1024 * 1024
  private const val MAX_COMPRESSION_RATIO = 250L

  fun inspectStandaloneLibrary(file: java.io.File): AndroidDriverAbi {
    require(file.isFile && file.length() >= 20L) { "Native library is missing or truncated." }
    val info = file.inputStream().use { readElf(it, file.name) }
    return AndroidDriverAbi.values().firstOrNull { it.elfClass == info.first && it.elfMachine == info.second }
      ?: throw IllegalArgumentException("Unsupported ELF ABI: class=${info.first}, machine=${info.second}.")
  }

  fun inspect(zipFile: java.io.File): DriverArchiveReport {
    require(zipFile.isFile && zipFile.length() > 0L) { "Driver archive is empty or missing." }
    val libraries = mutableListOf<String>()
    val manifests = mutableListOf<String>()
    val abiLibraries = linkedMapOf<AndroidDriverAbi, String>()
    val warnings = mutableListOf<String>()
    var totalExpanded = 0L
    var hasFirmware = false
    var hasModuleProp = false
    var hasInstaller = false
    var hasEgl = false

    ZipFile(zipFile).use { zip ->
      val entries = zip.entries()
      var count = 0
      val seen = hashSetOf<String>()
      while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        count++
        require(count <= MAX_ENTRIES) { "Archive contains too many entries." }
        val normalized = entry.name.replace('\\\\', '/')
        require(!normalized.startsWith("/") && !Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
          "Archive contains an absolute path: $normalized"
        }
        require(normalized.split('/').none { it == ".." || it == "." }) {
          "Archive contains a path traversal entry: $normalized"
        }
        require(seen.add(normalized)) { "Archive contains duplicate entry: $normalized" }
        if (entry.isDirectory) continue
        val size = entry.size
        if (size >= 0L) {
          require(size <= MAX_ENTRY_BYTES) { "Archive entry is too large: $normalized" }
          totalExpanded += size
          require(totalExpanded <= MAX_TOTAL_BYTES) { "Archive expands beyond the safety limit." }
          if (entry.compressedSize > 0L) {
            require(size / entry.compressedSize.coerceAtLeast(1L) <= MAX_COMPRESSION_RATIO) {
              "Archive entry has a suspicious compression ratio: $normalized"
            }
          }
        }
        val lower = normalized.lowercase()
        val base = lower.substringAfterLast('/')
        if (base == "module.prop") hasModuleProp = true
        if (lower.startsWith("meta-inf/") && (lower.contains("update-binary") || lower.contains("updater-script"))) hasInstaller = true
        if (base == "firmware" || "/firmware/" in lower || lower.endsWith(".fw")) hasFirmware = true
        if (base == "libegl.so" || base.startsWith("libegl_")) hasEgl = true
        if (lower.endsWith(".json")) manifests += normalized
        if (base.endsWith(".so")) libraries += normalized

        if (base.contains("vulkan") || base == "vkgsl.so") {
          val info = zip.getInputStream(entry).use { readElf(it, normalized) }
          val pathAbi = inferAbi(normalized)
          val abi = pathAbi ?: inferAbiFromElf(info)
          if (pathAbi != null) {
            require(info.first == pathAbi.elfClass && info.second == pathAbi.elfMachine) {
              "ELF ABI mismatch for $normalized: expected ${pathAbi.androidName}, found ELF class=${info.first}, machine=${info.second}."
            }
          } else {
            warnings += "Vulkan library ABI inferred from ELF header because no ABI directory was present: $normalized"
          }
          if (abi != null && abi !in abiLibraries) abiLibraries[abi] = normalized
        }
      }
    }

    val kind = when {
      hasModuleProp || hasInstaller -> DriverPackageKind.ROOT_MODULE
      hasEgl || hasFirmware || (libraries.count { it.substringAfterLast('/').contains("vulkan", true) } > 1) -> DriverPackageKind.VENDOR_STACK
      abiLibraries.isNotEmpty() -> DriverPackageKind.VULKAN_ICD
      else -> DriverPackageKind.UNKNOWN
    }
    if (kind == DriverPackageKind.VENDOR_STACK) {
      warnings += "This is a complete vendor stack; do not flatten it into one Vulkan ICD."
    }
    if (kind == DriverPackageKind.ROOT_MODULE) {
      warnings += "Module archive requires a compatible Magisk/KernelSU/APatch installer and device-specific review."
    }
    return DriverArchiveReport(kind, abiLibraries, libraries.sorted(), manifests.sorted(), hasFirmware, warnings.distinct())
  }

  private fun inferAbi(path: String): AndroidDriverAbi? {
    val p = path.lowercase()
    return when {
      listOf("arm64-v8a", "lib64/", "lib/arm64", "aarch64").any { it in p } -> AndroidDriverAbi.ARM64_V8A
      listOf("armeabi-v7a", "armeabi/", "lib/arm/", "lib32/").any { it in p } -> AndroidDriverAbi.ARMEABI_V7A
      listOf("x86_64", "lib/x86_64").any { it in p } -> AndroidDriverAbi.X86_64
      listOf("x86/", "lib/x86").any { it in p } -> AndroidDriverAbi.X86
      else -> null
    }
  }

  private fun inferAbiFromElf(info: Pair<Int, Int>): AndroidDriverAbi? =
    AndroidDriverAbi.values().firstOrNull { it.elfClass == info.first && it.elfMachine == info.second }

  private fun readElf(input: InputStream, source: String): Pair<Int, Int> {
    val h = ByteArray(20)
    var offset = 0
    while (offset < h.size) {
      val n = input.read(h, offset, h.size - offset)
      require(n > 0) { "Truncated ELF header in $source" }
      offset += n
    }
    require(h[0] == 0x7f.toByte() && h[1] == 'E'.code.toByte() && h[2] == 'L'.code.toByte() && h[3] == 'F'.code.toByte()) {
      "$source is not an ELF shared library."
    }
    require((h[4].toInt() and 0xff) in 1..2) { "Unsupported ELF class in $source." }
    val endian = h[5].toInt() and 0xff
    require(endian == 1 || endian == 2) { "Unsupported ELF byte order in $source." }
    val machine = if (endian == 2) {
      ((h[18].toInt() and 0xff) shl 8) or (h[19].toInt() and 0xff)
    } else {
      (h[18].toInt() and 0xff) or ((h[19].toInt() and 0xff) shl 8)
    }
    return (h[4].toInt() and 0xff) to machine
  }
}
