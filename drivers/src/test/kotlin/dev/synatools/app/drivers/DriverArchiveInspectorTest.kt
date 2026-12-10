package dev.synatools.app.drivers

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverArchiveInspectorTest {
  @Test fun inventoriesAllRelevantPackageFilesAndIdentifiesArm64Vulkan() {
    val archive = File.createTempFile("syna-driver-inspector", ".zip")
    try {
      ZipOutputStream(archive.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("lib64/hw/vulkan.adreno.so"))
        val elf = ByteArray(20)
        elf[0] = 0x7f; elf[1] = 'E'.code.toByte(); elf[2] = 'L'.code.toByte(); elf[3] = 'F'.code.toByte()
        elf[4] = 2; elf[5] = 1; elf[18] = 183.toByte()
        zip.write(elf); zip.closeEntry()
        zip.putNextEntry(ZipEntry("meta.json")); zip.write("{\"libraryName\":\"lib64/hw/vulkan.adreno.so\"}".toByteArray()); zip.closeEntry()
        zip.putNextEntry(ZipEntry("etc/permissions/android.hardware.vulkan.version-1_3.xml")); zip.write("<permissions/>".toByteArray()); zip.closeEntry()
        zip.putNextEntry(ZipEntry("files.sh")); zip.write("echo inventory".toByteArray()); zip.closeEntry()
        zip.putNextEntry(ZipEntry("firmware/gpu.bin")); zip.write(byteArrayOf(1,2,3)); zip.closeEntry()
      }
      val report = DriverArchiveInspector.inspect(archive)
      assertEquals(5, report.entries.size)
      assertTrue(report.hasAndroidArm64VulkanCandidate)
      assertEquals(1, report.jsonManifests.size)
      assertEquals(1, report.xmlMetadata.size)
      assertEquals(1, report.scripts.size)
      assertEquals(1, report.firmwareAndBlobs.size)
    } finally { archive.delete() }
  }

  @Test fun doesNotTreatUnidentifiedLibrariesAsVulkanCandidates() {
    val archive = File.createTempFile("syna-driver-inspector", ".zip")
    try {
      ZipOutputStream(archive.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("lib64/libEGL_adreno.so")); zip.write(byteArrayOf(1,2,3)); zip.closeEntry()
      }
      val report = DriverArchiveInspector.inspect(archive)
      assertTrue(report.vulkanCandidates.isEmpty())
      assertFalse(report.hasAndroidArm64VulkanCandidate)
    } finally { archive.delete() }
  }
}
