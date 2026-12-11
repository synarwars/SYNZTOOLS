package dev.synatools.app.drivers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile

class DriverDownloader(private val context: Context) {

  companion object {
    private const val TAG = "SynaTools-Downloader"
    private const val MAX_ARCHIVE_BYTES = 768L * 1024 * 1024
  }

  private val client = OkHttpClient()
  private val storageDir get() = DriverStorage.getDriversDir(context)
  private val json = Json { ignoreUnknownKeys = true }

  fun downloadDriver(driver: DriverMetadata): Flow<DownloadProgress> = flow {
    val destFile = File(storageDir, driver.fileName)
    val tempFile = File(storageDir, "${driver.fileName}.tmp")

    try {
      val request = Request.Builder()
        .url(driver.downloadUrl)
        .header("User-Agent", "SynaTools-DriverCatalog/1.0")
        .build()

      val response = client.newCall(request).execute()
      if (!response.isSuccessful) {
        emit(DownloadProgress.Failed(RuntimeException("HTTP ${response.code} download error: ${response.message}")))
        return@flow
      }

      val body = response.body ?: run {
        emit(DownloadProgress.Failed(RuntimeException("Empty response body")))
        return@flow
      }

      val totalBytes = body.contentLength()
      require(totalBytes <= 0L || totalBytes <= MAX_ARCHIVE_BYTES) { "Driver archive exceeds the 768 MiB download limit." }
      var bytesReadTotal = 0L

      body.byteStream().use { input ->
        FileOutputStream(tempFile).use { output ->
          val buffer = ByteArray(8192)
          var read: Int
          var lastPercent = -1

          while (input.read(buffer).also { read = it } != -1) {
            bytesReadTotal += read
            require(bytesReadTotal <= MAX_ARCHIVE_BYTES) { "Driver archive exceeds the 768 MiB download limit." }
            output.write(buffer, 0, read)

            val percent = if (totalBytes > 0) ((bytesReadTotal * 100) / totalBytes).toInt() else 0
            if (percent != lastPercent) {
              lastPercent = percent
              emit(DownloadProgress.Progress(bytesReadTotal, totalBytes, percent))
            }
          }
        }
      }

      // Rename tmp file to target file
      if (destFile.exists()) destFile.delete()
      require(tempFile.renameTo(destFile)) { "Could not finalize downloaded driver archive." }

      // Inspect zip for meta.json
      var actualLibName = driver.libraryName
      try {
        ZipFile(destFile).use { zip ->
          val metaEntry = zip.getEntry("meta.json")
          if (metaEntry != null) {
            val metaContent = zip.getInputStream(metaEntry).bufferedReader().readText()
            val metaObj = json.parseToJsonElement(metaContent).jsonObject
            val parsedName = metaObj["libraryName"]?.jsonPrimitive?.content
            if (!parsedName.isNullOrEmpty()) {
              actualLibName = parsedName
            }
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Could not inspect zip meta.json: ${e.message}")
      }

      val report = UniversalDriverArchiveInspector.inspect(destFile)
      require(report.kind != DriverPackageKind.UNKNOWN) { "Downloaded archive has no recognized Vulkan driver payload." }
      val selectedLibrary = report.libraryFor(AndroidDriverAbi.ARM64_V8A)
        ?: report.abiLibraries.values.firstOrNull()
        ?: actualLibName
      val inferredType = GpuSupportParser.inferDriverType(
        assetName = driver.fileName,
        releaseName = driver.name,
        bodyText = driver.description,
        libraryName = selectedLibrary
      )
      val updatedMetadata = driver.copy(
        isInstalled = true,
        localPath = destFile.absolutePath,
        libraryName = selectedLibrary,
        driverType = inferredType,
        packageKind = report.kind,
        supportedAbis = report.abiLibraries.keys.map { it.androidName }.toSet(),
        abiLibraries = report.abiLibraries.mapKeys { it.key.androidName },
        archiveEntries = report.files.map { it.path },
        nativeLibraries = report.nativeLibraries,
        jsonManifests = report.manifests
      )

      emit(DownloadProgress.Completed(destFile, updatedMetadata))

    } catch (e: Exception) {
      if (tempFile.exists()) tempFile.delete()
      emit(DownloadProgress.Failed(e))
    }
  }.flowOn(Dispatchers.IO)
}
