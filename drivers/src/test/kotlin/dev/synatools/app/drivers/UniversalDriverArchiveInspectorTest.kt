package dev.synatools.app.drivers

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalDriverArchiveInspectorTest {
  private fun elf64Arm64(): ByteArray = ByteArray(64).also {
    it[0] = 0x7f
    it[1] = 'E'.code.toByte()
    it[2] = 'L'.code.toByte()
    it[3] = 'F'.code.toByte()
    it[4] = 2
    it[5] = 1
    it[18] = 183.toByte()
  }

  private fun archive(entries: Map<String, ByteArray>): File {
    val file = File.createTempFile("synatools-driver-", ".zip")
    ZipOutputStream(file.outputStream()).use { zip ->
      entries.forEach { (name, bytes) ->
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
      }
    }
    return file
  }

  @Test
  fun detectsArm64PanvkIcd() {
    val zip = archive(mapOf("lib/arm64-v8a/libvulkan_panfrost.so" to elf64Arm64()))
    try {
      val report = UniversalDriverArchiveInspector.inspect(zip)
      assertEquals(DriverPackageKind.VULKAN_ICD, report.kind)
      assertEquals("lib/arm64-v8a/libvulkan_panfrost.so", report.libraryFor(AndroidDriverAbi.ARM64_V8A))
      assertNotNull(report.abiLibraries[AndroidDriverAbi.ARM64_V8A])
    } finally { zip.delete() }
  }

  @Test
  fun rejectsArchivePathTraversal() {
    val zip = archive(mapOf("../system/lib64/libvulkan.so" to elf64Arm64()))
    try {
      var rejected = false
      try { UniversalDriverArchiveInspector.inspect(zip) } catch (_: IllegalArgumentException) { rejected = true }
      assertTrue(rejected)
    } finally { zip.delete() }
  }

  @Test
  fun classifiesPanvkAsMaliFamily() {
    val type = GpuSupportParser.inferDriverType("panvk_faux123.zip", "PanVK", "", "libvulkan_panfrost.so")
    val support = GpuSupportParser.parse("panvk_faux123.zip", "Mesa PanVK", bodyText = "Mali-G57")
    assertEquals(DriverType.PANVK, type)
    assertEquals(CompatibilityStatus.COMPATIBLE, support.isCompatibleWith(GpuDetector.parseGpuString("Mali-G57")))
    assertEquals(CompatibilityStatus.INCOMPATIBLE, support.isCompatibleWith(GpuDetector.parseGpuString("Adreno 750")))
  }
}
