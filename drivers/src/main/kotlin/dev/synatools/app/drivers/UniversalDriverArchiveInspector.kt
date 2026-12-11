package dev.synatools.app.drivers

import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

enum class AndroidDriverAbi(val elfClass: Int, val elfMachine: Int, val androidName: String) {
  ARM64_V8A(2, 183, "arm64-v8a"),
  ARMEABI_V7A(1, 40, "armeabi-v7a"),
  X86_64(2, 62, "x86_64"),
  X86(1, 3, "x86")
}

@kotlinx.serialization.Serializable
enum class DriverPackageKind { VULKAN_ICD, VENDOR_STACK, ROOT_MODULE, UNKNOWN }

data class DriverFileRecord(
  val path: String,
  val size: Long,
  val sha256: String,
  val abi: String? = null,
  val isNativeLibrary: Boolean = false,
  val isVulkanIcd: Boolean = false
)

data class DriverArchiveReport(
  val kind: DriverPackageKind,
  val abiLibraries: Map<AndroidDriverAbi, String>,
  val nativeLibraries: List<String>,
  val manifests: List<String>,
  val hasFirmware: Boolean,
  val warnings: List<String>,
  val files: List<DriverFileRecord>,
  val expandedBytes: Long
) {
  fun libraryFor(abi: AndroidDriverAbi): String? = abiLibraries[abi]
  val nativeLibraryCount: Int get() = files.count { it.isNativeLibrary }
}

/**
 * Reads every regular file in an archive to EOF, verifying ZIP CRC while computing SHA-256.
 * ELF headers are checked for every .so, not just the Vulkan entrypoint. This is inspection,
 * not proof of runtime compatibility with a GPU, kernel, firmware, or Android linker namespace.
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
    val vulkanLibrariesPerAbi = linkedMapOf<AndroidDriverAbi, Int>()
    val warnings = mutableListOf<String>()
    val fileRecords = mutableListOf<DriverFileRecord>()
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
        val normalized = entry.name.replace('\\', '/')
        require(normalized.isNotBlank() && !normalized.startsWith("/") && !Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
          "Archive contains an absolute or empty path: $normalized"
        }
        require(normalized.split('/').none { it == ".." || it == "." || it.isBlank() }) {
          "Archive contains a path traversal entry: $normalized"
        }
        require(seen.add(normalized)) { "Archive contains duplicate entry: $normalized" }
        if (entry.isDirectory) continue

        val declaredSize = entry.size
        if (declaredSize >= 0L) {
          require(declaredSize <= MAX_ENTRY_BYTES) { "Archive entry is too large: $normalized" }
          if (entry.compressedSize > 0L) {
            require(declaredSize / entry.compressedSize.coerceAtLeast(1L) <= MAX_COMPRESSION_RATIO) {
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
        val isSo = lower.endsWith(".so")
        if (isSo) libraries += normalized
        val isVulkan = isSo && (base.contains("vulkan") || base == "vkgsl.so")

        val digest = MessageDigest.getInstance("SHA-256")
        val header = ByteArray(20)
        var headerBytes = 0
        var actualSize = 0L
        zip.getInputStream(entry).use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            actualSize += read
            require(actualSize <= MAX_ENTRY_BYTES) { "Archive entry expands beyond the safety limit: $normalized" }
            totalExpanded += read
            require(totalExpanded <= MAX_TOTAL_BYTES) { "Archive expands beyond the 768 MiB safety limit." }
            digest.update(buffer, 0, read)
            if (isSo && headerBytes < header.size) {
              val copy = minOf(read, header.size - headerBytes)
              System.arraycopy(buffer, 0, header, headerBytes, copy)
              headerBytes += copy
            }
          }
        }
        require(declaredSize < 0L || actualSize == declaredSize) {
          "Archive entry size mismatch for $normalized: declared=$declaredSize, read=$actualSize"
        }

        val elf = if (isSo) {
          require(headerBytes == header.size) { "Native library is truncated: $normalized" }
          readElf(header.inputStream(), normalized)
        } else null
        val abi = elf?.let { inferAbiFromElf(it) }
        val pathAbi = if (isSo) inferAbi(normalized) else null
        if (isSo) {
          require(abi != null) { "Unsupported native library ABI in $normalized (ELF class/machine mismatch)." }
          if (pathAbi != null) {
            require(elf!!.first == pathAbi.elfClass && elf.second == pathAbi.elfMachine) {
              "ELF ABI mismatch for $normalized: path indicates ${pathAbi.androidName}, found ELF class=${elf.first}, machine=${elf.second}."
            }
          }
        }

        if (isVulkan) {
          if (pathAbi == null) {
            warnings += "Vulkan library ABI inferred from ELF header because no ABI directory was present: $normalized"
          }
          val resolvedAbi = pathAbi ?: abi
          if (resolvedAbi != null) {
            vulkanLibrariesPerAbi[resolvedAbi] = (vulkanLibrariesPerAbi[resolvedAbi] ?: 0) + 1
            if (resolvedAbi !in abiLibraries) abiLibraries[resolvedAbi] = normalized
          }
        }

        fileRecords += DriverFileRecord(
          path = normalized,
          size = actualSize,
          sha256 = digest.digest().joinToString("") { "%02x".format(it) },
          abi = abi?.androidName,
          isNativeLibrary = isSo,
          isVulkanIcd = isVulkan
        )
      }
    }

    val kind = when {
      hasModuleProp || hasInstaller -> DriverPackageKind.ROOT_MODULE
      hasEgl || hasFirmware || vulkanLibrariesPerAbi.values.any { it > 1 } -> DriverPackageKind.VENDOR_STACK
      abiLibraries.isNotEmpty() -> DriverPackageKind.VULKAN_ICD
      else -> DriverPackageKind.UNKNOWN
    }
    if (abiLibraries.size > 1) {
      warnings += "Multi-ABI driver package detected: all ABI variants were inspected; activation must select the device ABI without discarding companion files."
    }
    if (kind == DriverPackageKind.VENDOR_STACK) {
      warnings += "Complete vendor stack detected: preserve and validate the entire directory tree; do not flatten it into one Vulkan ICD."
    }
    if (kind == DriverPackageKind.ROOT_MODULE) {
      warnings += "Module archive requires a compatible Magisk/KernelSU/APatch installer and device-specific review."
    }
    return DriverArchiveReport(
      kind, abiLibraries, libraries.sorted(), manifests.sorted(), hasFirmware,
      warnings.distinct(), fileRecords.sortedBy { it.path }, totalExpanded
    )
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
