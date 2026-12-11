package dev.synatools.app.drivers

import kotlinx.serialization.Serializable

@Serializable
data class DriverMetadata(
  val id: String,
  val name: String,
  val version: String,
  val author: String,
  val description: String = "",
  val downloadUrl: String,
  val fileName: String,
  val fileSize: Long = 0L,
  val libraryName: String = "libvulkan_freedreno.so",
  val sourceRepo: String = "",
  val releaseDate: String = "",
  val gpuSupport: GpuSupport = GpuSupport(),
  val driverType: DriverType = DriverType.UNKNOWN,
  var isInstalled: Boolean = false,
  var localPath: String? = null,
  val archiveEntries: List<String> = emptyList(),
  val nativeLibraries: List<String> = emptyList(),
  val jsonManifests: List<String> = emptyList(),
  val platformAbi: String = "android-bionic",
  val supportedAbis: Set<String> = emptySet(),
  val abiLibraries: Map<String, String> = emptyMap(),
  val packageKind: DriverPackageKind = DriverPackageKind.UNKNOWN
) {
  val canActivateWithCurrentBackend: Boolean
    get() = driverType == DriverType.TURNIP && packageKind == DriverPackageKind.VULKAN_ICD && "arm64-v8a" in supportedAbis && gpuSupport.confidence == SupportConfidence.EXPLICIT && (gpuSupport.supportedGens.isNotEmpty() || GpuFamily.ADRENO in gpuSupport.supportedFamilies)
}

@Serializable
data class DriverSource(
  val id: String,
  val name: String,
  val repoOwner: String,
  val repoName: String,
  val branch: String = "main",
  val isEnabled: Boolean = true
)

@Serializable
data class DriverConfig(
  val driverDir: String,
  val driverName: String,
  val hookLibDir: String = "",
  val skiaRenderer: String = "default",
  val driverId: String = "",
  val driverTitle: String = "",
  val mode: String = "patch",
  val carrierPackage: String = "",
  val targetGpuFamily: String = "UNKNOWN",
  val driverType: String = "UNKNOWN",
  val packageKind: String = "UNKNOWN",
  val targetAbi: String = ""
)

sealed class DownloadProgress {
  data class Progress(val bytesRead: Long, val totalBytes: Long, val percentage: Int) : DownloadProgress()
  data class Completed(val file: java.io.File, val metadata: DriverMetadata) : DownloadProgress()
  data class Failed(val error: Throwable) : DownloadProgress()
}
