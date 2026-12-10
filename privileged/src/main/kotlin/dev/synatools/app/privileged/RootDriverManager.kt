package dev.synatools.app.privileged

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

data class RootStatus(
  val isRootAvailable: Boolean,
  val providerName: String = "",
  val activeCarrierPkg: String = "",
  val stockDriverProp: String = "",
  val viaShellBridge: Boolean = false
)

data class CarrierInfo(
  val packageName: String,
  val codePath: String,
  val libArm64Dir: String,
  val requiresOverlayMount: Boolean
)

class RootDriverManager(
  private val context: Context,
  private val shizukuServiceProvider: suspend () -> IPrivilegedService? = { null }
) {
  companion object {
    private const val TAG = "SynaTools-Root"
    private const val SYNA_ROOT_DIR = "/data/adb/synatools"
    private const val STOCK_PROP_FILE = "$SYNA_ROOT_DIR/stock_driver_prop"

    private val CANDIDATE_CARRIERS = listOf(
      "com.google.android.apps.wellbeing",
      "com.google.android.tts",
      "com.google.android.gms",
      "com.google.android.ext.services"
    )
  }

  data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val isSuccess: Boolean get() = exitCode == 0
    val combined: String get() = "$stdout\n$stderr".trim()
  }

  suspend fun execRoot(script: String): ShellResult = withContext(Dispatchers.IO) {
    // 1. Try direct `su -c` from our app process
    val direct = runDirectSu(script)
    if (direct.isSuccess) {
      return@withContext direct
    }

    // 2. Fallback: if user granted root to `com.android.shell` (UID 2000) and Shizuku service is active
    try {
      val svc = shizukuServiceProvider()
      if (svc != null && svc.hasShellRootAccess()) {
        val raw = svc.execRootScript(script)
        val firstNewline = raw.indexOf('\n')
        if (firstNewline > 0) {
          val code = raw.substring(0, firstNewline).trim().toIntOrNull() ?: -1
          val out = raw.substring(firstNewline + 1)
          return@withContext ShellResult(code, out, "")
        } else {
          val code = raw.trim().toIntOrNull() ?: -1
          return@withContext ShellResult(code, "", "")
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Shell bridge root fallback failed: ${e.message}")
    }

    direct
  }

  private fun runDirectSu(script: String): ShellResult {
    return try {
      val proc = ProcessBuilder("su", "-c", script)
        .redirectErrorStream(false)
        .start()
      val stdout = proc.inputStream.bufferedReader().use { it.readText() }
      val stderr = proc.errorStream.bufferedReader().use { it.readText() }
      val exitCode = proc.waitFor()
      ShellResult(exitCode, stdout.trim(), stderr.trim())
    } catch (e: Exception) {
      ShellResult(-1, "", e.message ?: "su execution failed")
    }
  }

  suspend fun detectRootStatus(): RootStatus = withContext(Dispatchers.IO) {
    val probeScript = """
      id
      if [ -x /data/adb/ksud ]; then
        /data/adb/ksud -V 2>/dev/null || echo "KernelSU"
      elif command -v ksud >/dev/null 2>&1; then
        ksud -V 2>/dev/null
      elif command -v magisk >/dev/null 2>&1; then
        echo "Magisk $(magisk -v 2>/dev/null)"
      elif [ -x /data/adb/apd ]; then
        /data/adb/apd -V 2>/dev/null || echo "APatch"
      else
        su -v 2>/dev/null || echo "Root (su)"
      fi
      echo "DRV0=$(getprop ro.gfx.driver.0)"
      if [ -f $STOCK_PROP_FILE ]; then
        echo "STOCK=$(cat $STOCK_PROP_FILE)"
      fi
    """.trimIndent()

    val direct = runDirectSu(probeScript)
    if (direct.isSuccess && direct.stdout.contains("uid=0")) {
      return@withContext parseRootStatusOutput(direct.stdout, viaShell = false)
    }

    try {
      val svc = shizukuServiceProvider()
      if (svc != null && svc.hasShellRootAccess()) {
        val raw = svc.execRootScript(probeScript)
        val firstNewline = raw.indexOf('\n')
        val out = if (firstNewline > 0) raw.substring(firstNewline + 1) else raw
        if (out.contains("uid=0")) {
          return@withContext parseRootStatusOutput(out, viaShell = true)
        }
      }
    } catch (_: Exception) {
    }

    RootStatus(isRootAvailable = false)
  }

  private fun parseRootStatusOutput(output: String, viaShell: Boolean): RootStatus {
    val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val providerLine = lines.drop(1).firstOrNull { !it.startsWith("DRV0=") && !it.startsWith("STOCK=") } ?: "Root"
    val provider = when {
      providerLine.contains("ksud", ignoreCase = true) -> {
        val ver = providerLine.substringAfter("ksud", "").trim()
        if (ver.isNotEmpty()) "KernelSU Next ($ver)" else "KernelSU Next"
      }
      providerLine.contains("KernelSU", ignoreCase = true) -> providerLine
      providerLine.contains("Magisk", ignoreCase = true) -> providerLine
      providerLine.contains("APatch", ignoreCase = true) || providerLine.contains("apd", ignoreCase = true) -> "APatch"
      else -> providerLine
    }
    val drv0 = lines.firstOrNull { it.startsWith("DRV0=") }?.substringAfter("DRV0=")?.trim().orEmpty()
    val stock = lines.firstOrNull { it.startsWith("STOCK=") }?.substringAfter("STOCK=")?.trim()
      ?.takeIf { it.isNotEmpty() } ?: drv0

    return RootStatus(
      isRootAvailable = true,
      providerName = if (viaShell) "$provider (via Shell)" else provider,
      activeCarrierPkg = drv0,
      stockDriverProp = stock,
      viaShellBridge = viaShell
    )
  }

  /**
   * Resolves a preinstalled system package that satisfies all 5 Android GraphicsEnvironment.chooseDriver
   * checks:
   * 1. FLAG_SYSTEM (MATCH_SYSTEM_ONLY)
   * 2. forceQueryable=true (visible to untrusted_app without <queries>)
   * 3. targetSdkVersion >= 26
   * 4. primaryCpuAbi == arm64-v8a
   * 5. applicationInfo.metaData != null
   */
  suspend fun resolveCarrierPackage(): Result<CarrierInfo> = withContext(Dispatchers.IO) {
    val pm = context.packageManager
    for (pkg in CANDIDATE_CARRIERS) {
      try {
        val pkgInfo = pm.getPackageInfo(
          pkg,
          android.content.pm.PackageManager.MATCH_SYSTEM_ONLY or
            android.content.pm.PackageManager.GET_META_DATA
        )
        val appInfo = pkgInfo.applicationInfo ?: continue
        if (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0) continue
        if (appInfo.targetSdkVersion < 26 || appInfo.metaData == null) continue
        val sourceDir = appInfo.sourceDir ?: continue
        val codePath = File(sourceDir).parentFile?.absolutePath ?: continue
        val nativeLibDir = appInfo.nativeLibraryDir ?: "$codePath/lib/arm64"
        if (!nativeLibDir.endsWith("arm64") && !nativeLibDir.contains("arm64")) continue

        val isOnDataPartition = codePath.startsWith("/data/")
        return@withContext Result.success(
          CarrierInfo(
            packageName = pkg,
            codePath = codePath,
            libArm64Dir = nativeLibDir,
            requiresOverlayMount = !isOnDataPartition
          )
        )
      } catch (_: Exception) {
      }
    }

    // Fallback: scan all installed system packages for a qualifying carrier
    try {
      val installed = pm.getInstalledPackages(
        android.content.pm.PackageManager.MATCH_SYSTEM_ONLY or
          android.content.pm.PackageManager.GET_META_DATA
      )
      val match = installed
        .mapNotNull { info ->
          val app = info.applicationInfo ?: return@mapNotNull null
          val src = app.sourceDir ?: return@mapNotNull null
          val codePath = File(src).parentFile?.absolutePath ?: return@mapNotNull null
          val nlib = app.nativeLibraryDir ?: ""
          if (app.metaData != null && app.targetSdkVersion >= 26 && nlib.endsWith("/arm64")) {
            CarrierInfo(
              packageName = info.packageName,
              codePath = codePath,
              libArm64Dir = nlib,
              requiresOverlayMount = !codePath.startsWith("/data/")
            )
          } else null
        }
        .sortedBy { it.requiresOverlayMount } // Prefer /data/app carriers first
        .firstOrNull()

      if (match != null) {
        return@withContext Result.success(match)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed scanning system packages for carrier", e)
    }

    Result.failure(IllegalStateException("No suitable system GraphicsEnvironment carrier package found"))
  }

  /**
   * Extracts the Vulkan driver `.so` from [driverZip] and applies it per-app via Root
   * WITHOUT modifying or reinstalling the target APK.
   */
  suspend fun applyRootDriver(
    packageName: String,
    driverZip: File,
    libraryNameHint: String,
    configJson: String,
  ): Result<CarrierInfo> = withContext(Dispatchers.IO) {
    val carrier = resolveCarrierPackage().getOrElse { return@withContext Result.failure(it) }

    // 1. Extract the .so from the AdrenoTools / Turnip .zip into shared staging or world-readable cache
    val sharedDir = File("/sdcard/Download/SynaTools")
    val extractedSo = if (sharedDir.exists() || sharedDir.mkdirs()) {
      File(sharedDir, ".root_staged_${packageName}_vulkan.so")
    } else {
      File(context.cacheDir, "root_staged_${packageName}_vulkan.so")
    }
    try {
      extractVulkanSoFromZip(driverZip, libraryNameHint, extractedSo)
      extractedSo.setReadable(true, false)
    } catch (e: Exception) {
      return@withContext Result.failure(RuntimeException("Failed to extract Vulkan .so from ${driverZip.name}: ${e.message}", e))
    }

    // 2. Stage extracted .so to world-accessible path or copy directly via su from our app cache path.
    // Note: In Android's GraphicsEnvironment updatable-driver path, BOTH libvulkan.so and libEGL.so
    // switch to the carrier's linker namespace. Since custom Turnip/AdrenoTools zips only ship a
    // Vulkan ICD (vulkan.*.so) and no standalone GLES driver, the selected GLES implementation must be compatible with the selected Vulkan driver;
    // packages so libEGL.so routes OpenGL ES calls onto the custom Vulkan driver instead of aborting.
    val srcPath = extractedSo.absolutePath
    val driverFingerprint = sha256(driverZip)
    writeRootDriverConfigs(packageName, configJson)

    val script = """
      set -e
      mkdir -p "$SYNA_ROOT_DIR/drivers/$packageName/hal_override"
      mkdir -p "$SYNA_ROOT_DIR/carrier_backup/${carrier.packageName}"
      ACTIVE_HASH_FILE="$SYNA_ROOT_DIR/active_driver_sha256"
      CUR_OPT_IN=$(settings get global updatable_driver_production_opt_in_apps)
      [ "${'$'}CUR_OPT_IN" = "null" ] && CUR_OPT_IN=""
      OTHER_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -n "${'$'}OTHER_OPT_IN" ]; then
        if [ ! -f "${'$'}ACTIVE_HASH_FILE" ] || [ "$(cat "${'$'}ACTIVE_HASH_FILE")" != "$driverFingerprint" ]; then
          echo "ROOT_DRIVER_CONFLICT: another opted-in app is using a different or unknown driver bundle; restore other Root targets first."
          exit 17
        fi
      fi
      mkdir -p "/data/local/tmp/synatools/$packageName"
      mkdir -p "/sdcard/Download/SynaTools/configs"

      # Save original stock ro.gfx.driver.0 once
      CUR_DRV0=$(getprop ro.gfx.driver.0)
      if [ ! -f "$STOCK_PROP_FILE" ] && [ -n "${'$'}CUR_DRV0" ] && [ "${'$'}CUR_DRV0" != "${carrier.packageName}" ]; then
        echo "${'$'}CUR_DRV0" > "$STOCK_PROP_FILE"
      fi

      # Copy driver .so into per-app root store
      cp "$srcPath" "$SYNA_ROOT_DIR/drivers/$packageName/vulkan.driver.so"
      chmod 755 "$SYNA_ROOT_DIR/drivers/$packageName/vulkan.driver.so"

      # Also prepare a live-gpu-driver compatible HAL override copy (same_process_hal_file)
      cp "$srcPath" "$SYNA_ROOT_DIR/drivers/$packageName/hal_override/vulkan.driver.so"
      chmod 644 "$SYNA_ROOT_DIR/drivers/$packageName/hal_override/vulkan.driver.so"
      chcon u:object_r:same_process_hal_file:s0 "$SYNA_ROOT_DIR/drivers/$packageName/hal_override/vulkan.driver.so" 2>/dev/null || true

      # Prepare carrier lib/arm64 directory (with overlay mount if carrier is on read-only /system)
      if [ "${carrier.requiresOverlayMount}" = "true" ]; then
        OVERLAY_DIR="$SYNA_ROOT_DIR/carrier_overlay/${carrier.packageName}"
        mkdir -p "${'$'}OVERLAY_DIR/lib/arm64"
        cp -f "${carrier.codePath}/"*.apk "${'$'}OVERLAY_DIR/" 2>/dev/null || true
        if ! mount | grep -q "on ${carrier.codePath} "; then
          chcon -R u:object_r:system_file:s0 "${'$'}OVERLAY_DIR" 2>/dev/null || true
          mount --bind "${'$'}OVERLAY_DIR" "${carrier.codePath}"
        fi
      fi

      mkdir -p "${carrier.libArm64Dir}"
      VK_HW=$(getprop ro.hardware.vulkan)
      [ -z "${'$'}VK_HW" ] && VK_HW="adreno"
      BOARD_PLT=$(getprop ro.board.platform)
      BACKUP_DIR="$SYNA_ROOT_DIR/carrier_backup/${carrier.packageName}"
      OWNED_LIST="${'$'}BACKUP_DIR/owned_files"

      # Preserve OEM carrier libraries. Never remove unrelated .so files.
      for TARGET_NAME in "vulkan.${'$'}VK_HW.so"; do
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      done

      if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
        TARGET_NAME="vulkan.${'$'}BOARD_PLT.so"
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      fi

      if [ "${carrier.requiresOverlayMount}" = "true" ]; then
        chcon -R u:object_r:system_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      else
        chcon -R u:object_r:apk_data_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      fi

      # Point ro.gfx.driver.0 to the carrier package via resetprop
      if [ -x /data/adb/ksu/bin/resetprop ]; then
        /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif [ -x /data/adb/ap/bin/resetprop ]; then
        /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v magisk >/dev/null 2>&1; then
        magisk resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v resetprop >/dev/null 2>&1; then
        resetprop ro.gfx.driver.0 "${carrier.packageName}"
      fi

      # Opt-in the target package in Settings.Global.updatable_driver_production_opt_in_apps
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        NEW_OPT_IN="$packageName"
      else
        NEW_OPT_IN="${'$'}NEW_OPT_IN,$packageName"
      fi
      settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      printf '%s' "$driverFingerprint" > "${'$'}ACTIVE_HASH_FILE"

      # Ensure package is not in opt_out list
      CUR_OPT_OUT=$(settings get global updatable_driver_production_opt_out_apps)
      if [ "${'$'}CUR_OPT_OUT" != "null" ] && [ -n "${'$'}CUR_OPT_OUT" ]; then
        NEW_OPT_OUT=$(echo "${'$'}CUR_OPT_OUT" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
        if [ -z "${'$'}NEW_OPT_OUT" ]; then
          settings delete global updatable_driver_production_opt_out_apps
        else
          settings put global updatable_driver_production_opt_out_apps "${'$'}NEW_OPT_OUT"
        fi
      fi

      # Force-stop target app so next launch unloads Zygote builtin driver and loads our custom driver
      am force-stop "$packageName"
      echo "ROOT_APPLY_OK"
    """.trimIndent()

    val res = execRoot(script)
    extractedSo.delete()

    if (!res.isSuccess || !res.stdout.contains("ROOT_APPLY_OK")) {
      return@withContext Result.failure(
        RuntimeException("Root driver injection failed (exit ${res.exitCode}): ${res.combined}")
      )
    }

    Result.success(carrier)
  }

  /**
   * Removes [packageName] from the shared Root driver opt-in set and restores stock driver behavior
   * when no other target packages remain opted in.
   */
  suspend fun removeRootDriver(packageName: String): Result<Unit> = withContext(Dispatchers.IO) {
    val carrier = resolveCarrierPackage().getOrNull()
    val carrierLibDir = carrier?.libArm64Dir ?: ""

    val script = """
      # Remove package from updatable_driver_production_opt_in_apps
      CUR_OPT_IN=$(settings get global updatable_driver_production_opt_in_apps)
      [ "${'$'}CUR_OPT_IN" = "null" ] && CUR_OPT_IN=""
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        settings delete global updatable_driver_production_opt_in_apps
      else
        settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      fi

      # Remove per-app files
      rm -rf "$SYNA_ROOT_DIR/drivers/$packageName"
      rm -rf "/data/local/tmp/synatools/$packageName"
      rm -f "/sdcard/Download/SynaTools/configs/$packageName.json"
      rm -rf "/sdcard/Android/data/$packageName/files/synatools"

      # If no apps remain opted in, clean carrier dir and restore stock ro.gfx.driver.0
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        if [ -n "$carrierLibDir" ]; then
          BACKUP_DIR="$SYNA_ROOT_DIR/carrier_backup/${carrier?.packageName ?: ""}"
          if [ -f "${'$'}BACKUP_DIR/owned_files" ]; then
            while IFS= read -r TARGET_NAME; do
              [ -z "${'$'}TARGET_NAME" ] && continue
              TARGET_PATH="${'$'}carrierLibDir/${'$'}TARGET_NAME"
              if [ -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
                cp -p "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" "${'$'}TARGET_PATH"
                chown system:system "${'$'}TARGET_PATH" 2>/dev/null || true
              else
                rm -f "${'$'}TARGET_PATH"
              fi
            done < "${'$'}BACKUP_DIR/owned_files"
            rm -rf "${'$'}BACKUP_DIR"
          fi
        fi
        if [ "${carrier?.requiresOverlayMount == true}" = "true" ]; then
          umount "${carrier?.codePath ?: ""}" 2>/dev/null || true
          rm -rf "$SYNA_ROOT_DIR/carrier_overlay/${carrier?.packageName ?: ""}"
        fi
        rm -f "$SYNA_ROOT_DIR/active_driver_sha256"
        if [ -f "$STOCK_PROP_FILE" ]; then
          STOCK_DRV=$(cat "$STOCK_PROP_FILE")
          if [ -n "${'$'}STOCK_DRV" ]; then
            if [ -x /data/adb/ksu/bin/resetprop ]; then
              /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif [ -x /data/adb/ap/bin/resetprop ]; then
              /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v magisk >/dev/null 2>&1; then
              magisk resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v resetprop >/dev/null 2>&1; then
              resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            fi
          fi
        fi
      else
        # Another app is still opted in: ensure its staged driver is active in carrierLibDir
        LAST_PKG=$(echo "${'$'}NEW_OPT_IN" | tr ',' '\n' | tail -n 1)
        if [ -n "${'$'}LAST_PKG" ] && [ -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" ] && [ -n "$carrierLibDir" ]; then
          VK_HW=$(getprop ro.hardware.vulkan)
          [ -z "${'$'}VK_HW" ] && VK_HW="adreno"
          cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chown system:system "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chmod 755 "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}VK_HW.so" 2>/dev/null || true
          BOARD_PLT=$(getprop ro.board.platform)
          if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
            cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chown system:system "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chmod 755 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so" 2>/dev/null || true
          fi
        fi
      fi

      am force-stop "$packageName"
      echo "ROOT_REMOVE_OK"
    """.trimIndent()

    val res = execRoot(script)

    if (res.isSuccess) {
      Result.success(Unit)
    } else {
      Result.failure(RuntimeException("Failed removing root driver for $packageName: ${res.combined}"))
    }
  }

  suspend fun getOptedInRootPackages(): Set<String> = withContext(Dispatchers.IO) {
    try {
      val raw = android.provider.Settings.Global.getString(
        context.contentResolver,
        "updatable_driver_production_opt_in_apps"
      )
      if (!raw.isNullOrBlank() && raw != "null") {
        return@withContext raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
      }
    } catch (_: Exception) {
    }
    val res = execRoot("settings get global updatable_driver_production_opt_in_apps")
    if (!res.isSuccess || res.stdout == "null" || res.stdout.isBlank()) return@withContext emptySet()
    res.stdout.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
  }


  suspend fun getDriverConfigRoot(packageName: String): String = withContext(Dispatchers.IO) {
    val localDownloadCfg = File("/sdcard/Download/SynaTools/configs/$packageName.json")
    if (localDownloadCfg.exists() && localDownloadCfg.canRead()) {
      return@withContext localDownloadCfg.readText()
    }
    val tmpCfg = File("/data/local/tmp/synatools/$packageName/synatools_driver_config.json")
    if (tmpCfg.exists() && tmpCfg.canRead()) {
      return@withContext tmpCfg.readText()
    }
    val res = execRoot("cat '/data/local/tmp/synatools/$packageName/synatools_driver_config.json' 2>/dev/null || cat '/sdcard/Download/SynaTools/configs/$packageName.json' 2>/dev/null")
    if (res.isSuccess) res.stdout else ""
  }

  suspend fun getPipelineLogsRoot(packageName: String, maxLines: Int = 150): String = withContext(Dispatchers.IO) {
    val takeCount = if (maxLines in 10..500) maxLines else 150
    val script = """
      PID=$(pidof "$packageName" 2>/dev/null | awk '{print ${'$'}1}')
      OUT=$(logcat -d -s SynaTools-Bootstrap SynaTools-Bridge SynaTools-PLTHook Turnip freedreno vulkan Adreno MESA TU GraphicsEnvironment | tail -n $takeCount)
      if [ -n "${'$'}OUT" ]; then
        echo "${'$'}OUT"
      elif [ -n "${'$'}PID" ]; then
        logcat -d --pid="${'$'}PID" | tail -n $takeCount
      else
        echo "No pipeline logs found in logcat buffer."
      fi
    """.trimIndent()
    val res = execRoot(script)
    if (res.isSuccess && res.stdout.isNotBlank()) res.stdout else "No pipeline logs available."
  }

  suspend fun getPackageProcessIdRoot(packageName: String): Int = withContext(Dispatchers.IO) {
    val res = execRoot("pidof '$packageName' 2>/dev/null")
    if (!res.isSuccess) return@withContext -1
    res.stdout.trim().split("\\s+".toRegex()).firstOrNull()?.toIntOrNull() ?: -1
  }

  private suspend fun writeRootDriverConfigs(packageName: String, configJson: String) {
    try {
      val dlDir = File("/sdcard/Download/SynaTools/configs").apply { mkdirs() }
      File(dlDir, "$packageName.json").writeText(configJson)
    } catch (_: Exception) {
    }
    val escaped = configJson.replace("'", "'\\''")
    execRoot(
      """
      mkdir -p "/data/local/tmp/synatools/$packageName"
      mkdir -p "/sdcard/Download/SynaTools/configs"
      printf '%s' '$escaped' > "/data/local/tmp/synatools/$packageName/synatools_driver_config.json"
      printf '%s' '$escaped' > "/sdcard/Download/SynaTools/configs/$packageName.json"
      chmod -R 777 "/data/local/tmp/synatools/$packageName"
      """.trimIndent()
    )
  }


  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun is64BitLibraryPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.startsWith("lib64/") || "/lib64/" in lower || "arm64-v8a" in lower || "/arm64/" in lower || lower.startsWith("libvulkan_")
  }

  private fun extractVulkanSoFromZip(driverZip: File, libraryNameHint: String, destFile: File) {
    if (driverZip.extension.equals("so", ignoreCase = true)) {
      require(driverZip.name.contains("vulkan", ignoreCase = true)) { "Standalone library is not named as a Vulkan ICD." }
      driverZip.copyTo(destFile, overwrite = true)
      validateArm64Elf(destFile)
      return
    }
    ZipFile(driverZip).use { zip ->
      var targetLibName = libraryNameHint

      // Check meta.json inside the zip first
      val metaEntry = zip.getEntry("meta.json")
      if (metaEntry != null) {
        try {
          val metaStr = zip.getInputStream(metaEntry).bufferedReader().use { it.readText() }
          val json = JSONObject(metaStr)
          val metaLib = json.optString("libraryName", "")
          if (metaLib.isNotBlank()) {
            targetLibName = metaLib
          }
        } catch (_: Exception) {
        }
      }

      val entries = zip.entries().asSequence().toList()
      val chosenEntry = entries.firstOrNull { !it.isDirectory && it.name == targetLibName }
        ?: entries.firstOrNull { !it.isDirectory && it.name.substringAfterLast('/') == targetLibName && is64BitLibraryPath(it.name) }
        ?: entries.filter { !it.isDirectory && it.name.endsWith(".so", ignoreCase = true) && it.name.substringAfterLast('/').contains("vulkan", ignoreCase = true) }
          .sortedByDescending { if (is64BitLibraryPath(it.name)) 1 else 0 }
          .firstOrNull()
        ?: throw IllegalArgumentException("No Vulkan ICD library matching '$targetLibName' was found inside ${driverZip.name}")

      require(is64BitLibraryPath(chosenEntry.name)) {
        "Selected Vulkan ICD is not in a 64-bit library path: ${chosenEntry.name}"
      }
      zip.getInputStream(chosenEntry).use { input ->
        destFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
      validateArm64Elf(destFile)
    }
  }

  private fun validateArm64Elf(file: File) {
    val header = ByteArray(20)
    file.inputStream().use { input ->
      var offset = 0
      while (offset < header.size) {
        val count = input.read(header, offset, header.size - offset)
        require(count > 0) { "Truncated ELF header in ${file.name}" }
        offset += count
      }
    }
    require(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
      header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()) {
      "${file.name} is not an ELF shared library."
    }
    require(header[4].toInt() == 2) { "${file.name} is not a 64-bit ELF library." }
    val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
    require(machine == 183) { "${file.name} is not an ARM64/AArch64 library (ELF machine=$machine)." }
  }
}
}BACKUP_DIR/owned_files"

      # Preserve OEM carrier libraries. Never remove unrelated .so files.
      for TARGET_NAME in "vulkan.${'$'}VK_HW.so"; do
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      done

      if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
        TARGET_NAME="vulkan.${'$'}BOARD_PLT.so"
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      fi

      if [ "${carrier.requiresOverlayMount}" = "true" ]; then
        chcon -R u:object_r:system_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      else
        chcon -R u:object_r:apk_data_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      fi

      # Point ro.gfx.driver.0 to the carrier package via resetprop
      if [ -x /data/adb/ksu/bin/resetprop ]; then
        /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif [ -x /data/adb/ap/bin/resetprop ]; then
        /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v magisk >/dev/null 2>&1; then
        magisk resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v resetprop >/dev/null 2>&1; then
        resetprop ro.gfx.driver.0 "${carrier.packageName}"
      fi

      # Opt-in the target package in Settings.Global.updatable_driver_production_opt_in_apps
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        NEW_OPT_IN="$packageName"
      else
        NEW_OPT_IN="${'$'}NEW_OPT_IN,$packageName"
      fi
      settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      printf '%s' "$driverFingerprint" > "${'$'}ACTIVE_HASH_FILE"

      # Ensure package is not in opt_out list
      CUR_OPT_OUT=$(settings get global updatable_driver_production_opt_out_apps)
      if [ "${'$'}CUR_OPT_OUT" != "null" ] && [ -n "${'$'}CUR_OPT_OUT" ]; then
        NEW_OPT_OUT=$(echo "${'$'}CUR_OPT_OUT" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
        if [ -z "${'$'}NEW_OPT_OUT" ]; then
          settings delete global updatable_driver_production_opt_out_apps
        else
          settings put global updatable_driver_production_opt_out_apps "${'$'}NEW_OPT_OUT"
        fi
      fi

      # Force-stop target app so next launch unloads Zygote builtin driver and loads our custom driver
      am force-stop "$packageName"
      echo "ROOT_APPLY_OK"
    """.trimIndent()

    val res = execRoot(script)
    extractedSo.delete()

    if (!res.isSuccess || !res.stdout.contains("ROOT_APPLY_OK")) {
      return@withContext Result.failure(
        RuntimeException("Root driver injection failed (exit ${res.exitCode}): ${res.combined}")
      )
    }

    Result.success(carrier)
  }

  /**
   * Removes [packageName] from the shared Root driver opt-in set and restores stock driver behavior
   * when no other target packages remain opted in.
   */
  suspend fun removeRootDriver(packageName: String): Result<Unit> = withContext(Dispatchers.IO) {
    val carrier = resolveCarrierPackage().getOrNull()
    val carrierLibDir = carrier?.libArm64Dir ?: ""

    val script = """
      # Remove package from updatable_driver_production_opt_in_apps
      CUR_OPT_IN=$(settings get global updatable_driver_production_opt_in_apps)
      [ "${'$'}CUR_OPT_IN" = "null" ] && CUR_OPT_IN=""
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        settings delete global updatable_driver_production_opt_in_apps
      else
        settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      fi

      # Remove per-app files
      rm -rf "$SYNA_ROOT_DIR/drivers/$packageName"
      rm -rf "/data/local/tmp/synatools/$packageName"
      rm -f "/sdcard/Download/SynaTools/configs/$packageName.json"
      rm -rf "/sdcard/Android/data/$packageName/files/synatools"

      # If no apps remain opted in, clean carrier dir and restore stock ro.gfx.driver.0
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        if [ -n "$carrierLibDir" ]; then
          BACKUP_DIR="$SYNA_ROOT_DIR/carrier_backup/${carrier?.packageName ?: ""}"
          if [ -f "${'$'}BACKUP_DIR/owned_files" ]; then
            while IFS= read -r TARGET_NAME; do
              [ -z "${'$'}TARGET_NAME" ] && continue
              TARGET_PATH="${'$'}carrierLibDir/${'$'}TARGET_NAME"
              if [ -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
                cp -p "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" "${'$'}TARGET_PATH"
                chown system:system "${'$'}TARGET_PATH" 2>/dev/null || true
              else
                rm -f "${'$'}TARGET_PATH"
              fi
            done < "${'$'}BACKUP_DIR/owned_files"
            rm -rf "${'$'}BACKUP_DIR"
          fi
        fi
        if [ "${carrier?.requiresOverlayMount == true}" = "true" ]; then
          umount "${carrier?.codePath ?: ""}" 2>/dev/null || true
          rm -rf "$SYNA_ROOT_DIR/carrier_overlay/${carrier?.packageName ?: ""}"
        fi
        rm -f "$SYNA_ROOT_DIR/active_driver_sha256"
        if [ -f "$STOCK_PROP_FILE" ]; then
          STOCK_DRV=$(cat "$STOCK_PROP_FILE")
          if [ -n "${'$'}STOCK_DRV" ]; then
            if [ -x /data/adb/ksu/bin/resetprop ]; then
              /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif [ -x /data/adb/ap/bin/resetprop ]; then
              /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v magisk >/dev/null 2>&1; then
              magisk resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v resetprop >/dev/null 2>&1; then
              resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            fi
          fi
        fi
      else
        # Another app is still opted in: ensure its staged driver is active in carrierLibDir
        LAST_PKG=$(echo "${'$'}NEW_OPT_IN" | tr ',' '\n' | tail -n 1)
        if [ -n "${'$'}LAST_PKG" ] && [ -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" ] && [ -n "$carrierLibDir" ]; then
          VK_HW=$(getprop ro.hardware.vulkan)
          [ -z "${'$'}VK_HW" ] && VK_HW="adreno"
          cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chown system:system "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chmod 755 "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}VK_HW.so" 2>/dev/null || true
          BOARD_PLT=$(getprop ro.board.platform)
          if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
            cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chown system:system "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chmod 755 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so" 2>/dev/null || true
          fi
        fi
      fi

      am force-stop "$packageName"
      echo "ROOT_REMOVE_OK"
    """.trimIndent()

    val res = execRoot(script)

    if (res.isSuccess) {
      Result.success(Unit)
    } else {
      Result.failure(RuntimeException("Failed removing root driver for $packageName: ${res.combined}"))
    }
  }

  suspend fun getOptedInRootPackages(): Set<String> = withContext(Dispatchers.IO) {
    try {
      val raw = android.provider.Settings.Global.getString(
        context.contentResolver,
        "updatable_driver_production_opt_in_apps"
      )
      if (!raw.isNullOrBlank() && raw != "null") {
        return@withContext raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
      }
    } catch (_: Exception) {
    }
    val res = execRoot("settings get global updatable_driver_production_opt_in_apps")
    if (!res.isSuccess || res.stdout == "null" || res.stdout.isBlank()) return@withContext emptySet()
    res.stdout.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
  }


  suspend fun getDriverConfigRoot(packageName: String): String = withContext(Dispatchers.IO) {
    val localDownloadCfg = File("/sdcard/Download/SynaTools/configs/$packageName.json")
    if (localDownloadCfg.exists() && localDownloadCfg.canRead()) {
      return@withContext localDownloadCfg.readText()
    }
    val tmpCfg = File("/data/local/tmp/synatools/$packageName/synatools_driver_config.json")
    if (tmpCfg.exists() && tmpCfg.canRead()) {
      return@withContext tmpCfg.readText()
    }
    val res = execRoot("cat '/data/local/tmp/synatools/$packageName/synatools_driver_config.json' 2>/dev/null || cat '/sdcard/Download/SynaTools/configs/$packageName.json' 2>/dev/null")
    if (res.isSuccess) res.stdout else ""
  }

  suspend fun getPipelineLogsRoot(packageName: String, maxLines: Int = 150): String = withContext(Dispatchers.IO) {
    val takeCount = if (maxLines in 10..500) maxLines else 150
    val script = """
      PID=$(pidof "$packageName" 2>/dev/null | awk '{print ${'$'}1}')
      OUT=$(logcat -d -s SynaTools-Bootstrap SynaTools-Bridge SynaTools-PLTHook Turnip freedreno vulkan Adreno MESA TU GraphicsEnvironment | tail -n $takeCount)
      if [ -n "${'$'}OUT" ]; then
        echo "${'$'}OUT"
      elif [ -n "${'$'}PID" ]; then
        logcat -d --pid="${'$'}PID" | tail -n $takeCount
      else
        echo "No pipeline logs found in logcat buffer."
      fi
    """.trimIndent()
    val res = execRoot(script)
    if (res.isSuccess && res.stdout.isNotBlank()) res.stdout else "No pipeline logs available."
  }

  suspend fun getPackageProcessIdRoot(packageName: String): Int = withContext(Dispatchers.IO) {
    val res = execRoot("pidof '$packageName' 2>/dev/null")
    if (!res.isSuccess) return@withContext -1
    res.stdout.trim().split("\\s+".toRegex()).firstOrNull()?.toIntOrNull() ?: -1
  }

  private suspend fun writeRootDriverConfigs(packageName: String, configJson: String) {
    try {
      val dlDir = File("/sdcard/Download/SynaTools/configs").apply { mkdirs() }
      File(dlDir, "$packageName.json").writeText(configJson)
    } catch (_: Exception) {
    }
    val escaped = configJson.replace("'", "'\\''")
    execRoot(
      """
      mkdir -p "/data/local/tmp/synatools/$packageName"
      mkdir -p "/sdcard/Download/SynaTools/configs"
      printf '%s' '$escaped' > "/data/local/tmp/synatools/$packageName/synatools_driver_config.json"
      printf '%s' '$escaped' > "/sdcard/Download/SynaTools/configs/$packageName.json"
      chmod -R 777 "/data/local/tmp/synatools/$packageName"
      """.trimIndent()
    )
  }


  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun is64BitLibraryPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.startsWith("lib64/") || "/lib64/" in lower || "arm64-v8a" in lower || "/arm64/" in lower || lower.startsWith("libvulkan_")
  }

  private fun extractVulkanSoFromZip(driverZip: File, libraryNameHint: String, destFile: File) {
    if (driverZip.extension.equals("so", ignoreCase = true)) {
      require(driverZip.name.contains("vulkan", ignoreCase = true)) { "Standalone library is not named as a Vulkan ICD." }
      driverZip.copyTo(destFile, overwrite = true)
      validateArm64Elf(destFile)
      return
    }
    ZipFile(driverZip).use { zip ->
      var targetLibName = libraryNameHint

      // Check meta.json inside the zip first
      val metaEntry = zip.getEntry("meta.json")
      if (metaEntry != null) {
        try {
          val metaStr = zip.getInputStream(metaEntry).bufferedReader().use { it.readText() }
          val json = JSONObject(metaStr)
          val metaLib = json.optString("libraryName", "")
          if (metaLib.isNotBlank()) {
            targetLibName = metaLib
          }
        } catch (_: Exception) {
        }
      }

      val entries = zip.entries().asSequence().toList()
      val chosenEntry = entries.firstOrNull { !it.isDirectory && it.name == targetLibName }
        ?: entries.firstOrNull { !it.isDirectory && it.name.substringAfterLast('/') == targetLibName && is64BitLibraryPath(it.name) }
        ?: entries.filter { !it.isDirectory && it.name.endsWith(".so", ignoreCase = true) && it.name.substringAfterLast('/').contains("vulkan", ignoreCase = true) }
          .sortedByDescending { if (is64BitLibraryPath(it.name)) 1 else 0 }
          .firstOrNull()
        ?: throw IllegalArgumentException("No Vulkan ICD library matching '$targetLibName' was found inside ${driverZip.name}")

      require(is64BitLibraryPath(chosenEntry.name)) {
        "Selected Vulkan ICD is not in a 64-bit library path: ${chosenEntry.name}"
      }
      zip.getInputStream(chosenEntry).use { input ->
        destFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
      validateArm64Elf(destFile)
    }
  }

  private fun validateArm64Elf(file: File) {
    val header = ByteArray(20)
    file.inputStream().use { input ->
      var offset = 0
      while (offset < header.size) {
        val count = input.read(header, offset, header.size - offset)
        require(count > 0) { "Truncated ELF header in ${file.name}" }
        offset += count
      }
    }
    require(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
      header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()) {
      "${file.name} is not an ELF shared library."
    }
    require(header[4].toInt() == 2) { "${file.name} is not a 64-bit ELF library." }
    val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
    require(machine == 183) { "${file.name} is not an ARM64/AArch64 library (ELF machine=$machine)." }
  }
}
}BACKUP_DIR/owned_files"

      # Preserve OEM carrier libraries. Never remove unrelated .so files.
      for TARGET_NAME in "vulkan.${'$'}VK_HW.so"; do
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      done

      if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
        TARGET_NAME="vulkan.${'$'}BOARD_PLT.so"
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      fi

      if [ "${carrier.requiresOverlayMount}" = "true" ]; then
        chcon -R u:object_r:system_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      else
        chcon -R u:object_r:apk_data_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      fi

      # Point ro.gfx.driver.0 to the carrier package via resetprop
      if [ -x /data/adb/ksu/bin/resetprop ]; then
        /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif [ -x /data/adb/ap/bin/resetprop ]; then
        /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v magisk >/dev/null 2>&1; then
        magisk resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v resetprop >/dev/null 2>&1; then
        resetprop ro.gfx.driver.0 "${carrier.packageName}"
      fi

      # Opt-in the target package in Settings.Global.updatable_driver_production_opt_in_apps
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        NEW_OPT_IN="$packageName"
      else
        NEW_OPT_IN="${'$'}NEW_OPT_IN,$packageName"
      fi
      settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      printf '%s' "$driverFingerprint" > "${'$'}ACTIVE_HASH_FILE"

      # Ensure package is not in opt_out list
      CUR_OPT_OUT=$(settings get global updatable_driver_production_opt_out_apps)
      if [ "${'$'}CUR_OPT_OUT" != "null" ] && [ -n "${'$'}CUR_OPT_OUT" ]; then
        NEW_OPT_OUT=$(echo "${'$'}CUR_OPT_OUT" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
        if [ -z "${'$'}NEW_OPT_OUT" ]; then
          settings delete global updatable_driver_production_opt_out_apps
        else
          settings put global updatable_driver_production_opt_out_apps "${'$'}NEW_OPT_OUT"
        fi
      fi

      # Force-stop target app so next launch unloads Zygote builtin driver and loads our custom driver
      am force-stop "$packageName"
      echo "ROOT_APPLY_OK"
    """.trimIndent()

    val res = execRoot(script)
    extractedSo.delete()

    if (!res.isSuccess || !res.stdout.contains("ROOT_APPLY_OK")) {
      return@withContext Result.failure(
        RuntimeException("Root driver injection failed (exit ${res.exitCode}): ${res.combined}")
      )
    }

    Result.success(carrier)
  }

  /**
   * Removes [packageName] from the shared Root driver opt-in set and restores stock driver behavior
   * when no other target packages remain opted in.
   */
  suspend fun removeRootDriver(packageName: String): Result<Unit> = withContext(Dispatchers.IO) {
    val carrier = resolveCarrierPackage().getOrNull()
    val carrierLibDir = carrier?.libArm64Dir ?: ""

    val script = """
      # Remove package from updatable_driver_production_opt_in_apps
      CUR_OPT_IN=$(settings get global updatable_driver_production_opt_in_apps)
      [ "${'$'}CUR_OPT_IN" = "null" ] && CUR_OPT_IN=""
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        settings delete global updatable_driver_production_opt_in_apps
      else
        settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      fi

      # Remove per-app files
      rm -rf "$SYNA_ROOT_DIR/drivers/$packageName"
      rm -rf "/data/local/tmp/synatools/$packageName"
      rm -f "/sdcard/Download/SynaTools/configs/$packageName.json"
      rm -rf "/sdcard/Android/data/$packageName/files/synatools"

      # If no apps remain opted in, clean carrier dir and restore stock ro.gfx.driver.0
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        if [ -n "$carrierLibDir" ]; then
          BACKUP_DIR="$SYNA_ROOT_DIR/carrier_backup/${carrier?.packageName ?: ""}"
          if [ -f "${'$'}BACKUP_DIR/owned_files" ]; then
            while IFS= read -r TARGET_NAME; do
              [ -z "${'$'}TARGET_NAME" ] && continue
              TARGET_PATH="${'$'}carrierLibDir/${'$'}TARGET_NAME"
              if [ -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
                cp -p "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" "${'$'}TARGET_PATH"
                chown system:system "${'$'}TARGET_PATH" 2>/dev/null || true
              else
                rm -f "${'$'}TARGET_PATH"
              fi
            done < "${'$'}BACKUP_DIR/owned_files"
            rm -rf "${'$'}BACKUP_DIR"
          fi
        fi
        if [ "${carrier?.requiresOverlayMount == true}" = "true" ]; then
          umount "${carrier?.codePath ?: ""}" 2>/dev/null || true
          rm -rf "$SYNA_ROOT_DIR/carrier_overlay/${carrier?.packageName ?: ""}"
        fi
        rm -f "$SYNA_ROOT_DIR/active_driver_sha256"
        if [ -f "$STOCK_PROP_FILE" ]; then
          STOCK_DRV=$(cat "$STOCK_PROP_FILE")
          if [ -n "${'$'}STOCK_DRV" ]; then
            if [ -x /data/adb/ksu/bin/resetprop ]; then
              /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif [ -x /data/adb/ap/bin/resetprop ]; then
              /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v magisk >/dev/null 2>&1; then
              magisk resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v resetprop >/dev/null 2>&1; then
              resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            fi
          fi
        fi
      else
        # Another app is still opted in: ensure its staged driver is active in carrierLibDir
        LAST_PKG=$(echo "${'$'}NEW_OPT_IN" | tr ',' '\n' | tail -n 1)
        if [ -n "${'$'}LAST_PKG" ] && [ -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" ] && [ -n "$carrierLibDir" ]; then
          VK_HW=$(getprop ro.hardware.vulkan)
          [ -z "${'$'}VK_HW" ] && VK_HW="adreno"
          cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chown system:system "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chmod 755 "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}VK_HW.so" 2>/dev/null || true
          BOARD_PLT=$(getprop ro.board.platform)
          if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
            cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chown system:system "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chmod 755 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so" 2>/dev/null || true
          fi
        fi
      fi

      am force-stop "$packageName"
      echo "ROOT_REMOVE_OK"
    """.trimIndent()

    val res = execRoot(script)

    if (res.isSuccess) {
      Result.success(Unit)
    } else {
      Result.failure(RuntimeException("Failed removing root driver for $packageName: ${res.combined}"))
    }
  }

  suspend fun getOptedInRootPackages(): Set<String> = withContext(Dispatchers.IO) {
    try {
      val raw = android.provider.Settings.Global.getString(
        context.contentResolver,
        "updatable_driver_production_opt_in_apps"
      )
      if (!raw.isNullOrBlank() && raw != "null") {
        return@withContext raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
      }
    } catch (_: Exception) {
    }
    val res = execRoot("settings get global updatable_driver_production_opt_in_apps")
    if (!res.isSuccess || res.stdout == "null" || res.stdout.isBlank()) return@withContext emptySet()
    res.stdout.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
  }


  suspend fun getDriverConfigRoot(packageName: String): String = withContext(Dispatchers.IO) {
    val localDownloadCfg = File("/sdcard/Download/SynaTools/configs/$packageName.json")
    if (localDownloadCfg.exists() && localDownloadCfg.canRead()) {
      return@withContext localDownloadCfg.readText()
    }
    val tmpCfg = File("/data/local/tmp/synatools/$packageName/synatools_driver_config.json")
    if (tmpCfg.exists() && tmpCfg.canRead()) {
      return@withContext tmpCfg.readText()
    }
    val res = execRoot("cat '/data/local/tmp/synatools/$packageName/synatools_driver_config.json' 2>/dev/null || cat '/sdcard/Download/SynaTools/configs/$packageName.json' 2>/dev/null")
    if (res.isSuccess) res.stdout else ""
  }

  suspend fun getPipelineLogsRoot(packageName: String, maxLines: Int = 150): String = withContext(Dispatchers.IO) {
    val takeCount = if (maxLines in 10..500) maxLines else 150
    val script = """
      PID=$(pidof "$packageName" 2>/dev/null | awk '{print ${'$'}1}')
      OUT=$(logcat -d -s SynaTools-Bootstrap SynaTools-Bridge SynaTools-PLTHook Turnip freedreno vulkan Adreno MESA TU GraphicsEnvironment | tail -n $takeCount)
      if [ -n "${'$'}OUT" ]; then
        echo "${'$'}OUT"
      elif [ -n "${'$'}PID" ]; then
        logcat -d --pid="${'$'}PID" | tail -n $takeCount
      else
        echo "No pipeline logs found in logcat buffer."
      fi
    """.trimIndent()
    val res = execRoot(script)
    if (res.isSuccess && res.stdout.isNotBlank()) res.stdout else "No pipeline logs available."
  }

  suspend fun getPackageProcessIdRoot(packageName: String): Int = withContext(Dispatchers.IO) {
    val res = execRoot("pidof '$packageName' 2>/dev/null")
    if (!res.isSuccess) return@withContext -1
    res.stdout.trim().split("\\s+".toRegex()).firstOrNull()?.toIntOrNull() ?: -1
  }

  private suspend fun writeRootDriverConfigs(packageName: String, configJson: String) {
    try {
      val dlDir = File("/sdcard/Download/SynaTools/configs").apply { mkdirs() }
      File(dlDir, "$packageName.json").writeText(configJson)
    } catch (_: Exception) {
    }
    val escaped = configJson.replace("'", "'\\''")
    execRoot(
      """
      mkdir -p "/data/local/tmp/synatools/$packageName"
      mkdir -p "/sdcard/Download/SynaTools/configs"
      printf '%s' '$escaped' > "/data/local/tmp/synatools/$packageName/synatools_driver_config.json"
      printf '%s' '$escaped' > "/sdcard/Download/SynaTools/configs/$packageName.json"
      chmod -R 777 "/data/local/tmp/synatools/$packageName"
      """.trimIndent()
    )
  }


  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun is64BitLibraryPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.startsWith("lib64/") || "/lib64/" in lower || "arm64-v8a" in lower || "/arm64/" in lower || lower.startsWith("libvulkan_")
  }

  private fun extractVulkanSoFromZip(driverZip: File, libraryNameHint: String, destFile: File) {
    if (driverZip.extension.equals("so", ignoreCase = true)) {
      require(driverZip.name.contains("vulkan", ignoreCase = true)) { "Standalone library is not named as a Vulkan ICD." }
      driverZip.copyTo(destFile, overwrite = true)
      validateArm64Elf(destFile)
      return
    }
    ZipFile(driverZip).use { zip ->
      var targetLibName = libraryNameHint

      // Check meta.json inside the zip first
      val metaEntry = zip.getEntry("meta.json")
      if (metaEntry != null) {
        try {
          val metaStr = zip.getInputStream(metaEntry).bufferedReader().use { it.readText() }
          val json = JSONObject(metaStr)
          val metaLib = json.optString("libraryName", "")
          if (metaLib.isNotBlank()) {
            targetLibName = metaLib
          }
        } catch (_: Exception) {
        }
      }

      val entries = zip.entries().asSequence().toList()
      val chosenEntry = entries.firstOrNull { !it.isDirectory && it.name == targetLibName }
        ?: entries.firstOrNull { !it.isDirectory && it.name.substringAfterLast('/') == targetLibName && is64BitLibraryPath(it.name) }
        ?: entries.filter { !it.isDirectory && it.name.endsWith(".so", ignoreCase = true) && it.name.substringAfterLast('/').contains("vulkan", ignoreCase = true) }
          .sortedByDescending { if (is64BitLibraryPath(it.name)) 1 else 0 }
          .firstOrNull()
        ?: throw IllegalArgumentException("No Vulkan ICD library matching '$targetLibName' was found inside ${driverZip.name}")

      require(is64BitLibraryPath(chosenEntry.name)) {
        "Selected Vulkan ICD is not in a 64-bit library path: ${chosenEntry.name}"
      }
      zip.getInputStream(chosenEntry).use { input ->
        destFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
      validateArm64Elf(destFile)
    }
  }

  private fun validateArm64Elf(file: File) {
    val header = ByteArray(20)
    file.inputStream().use { input ->
      var offset = 0
      while (offset < header.size) {
        val count = input.read(header, offset, header.size - offset)
        require(count > 0) { "Truncated ELF header in ${file.name}" }
        offset += count
      }
    }
    require(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
      header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()) {
      "${file.name} is not an ELF shared library."
    }
    require(header[4].toInt() == 2) { "${file.name} is not a 64-bit ELF library." }
    val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
    require(machine == 183) { "${file.name} is not an ARM64/AArch64 library (ELF machine=$machine)." }
  }
}
}BACKUP_DIR/owned_files"

      # Preserve OEM carrier libraries. Never remove unrelated .so files.
      for TARGET_NAME in "vulkan.${'$'}VK_HW.so"; do
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      done

      if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
        TARGET_NAME="vulkan.${'$'}BOARD_PLT.so"
        TARGET_PATH="${carrier.libArm64Dir}/${'$'}TARGET_NAME"
        if [ -f "${'$'}TARGET_PATH" ] && [ ! -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
          cp -p "${'$'}TARGET_PATH" "${'$'}BACKUP_DIR/${'$'}TARGET_NAME"
        fi
        if ! grep -qxF "${'$'}TARGET_NAME" "${'$'}OWNED_LIST" 2>/dev/null; then
          echo "${'$'}TARGET_NAME" >> "${'$'}OWNED_LIST"
        fi
        cp -f "$srcPath" "${'$'}TARGET_PATH"
        chown system:system "${'$'}TARGET_PATH"
        chmod 755 "${'$'}TARGET_PATH"
      fi

      if [ "${carrier.requiresOverlayMount}" = "true" ]; then
        chcon -R u:object_r:system_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      else
        chcon -R u:object_r:apk_data_file:s0 "${carrier.libArm64Dir}" 2>/dev/null || true
      fi

      # Point ro.gfx.driver.0 to the carrier package via resetprop
      if [ -x /data/adb/ksu/bin/resetprop ]; then
        /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif [ -x /data/adb/ap/bin/resetprop ]; then
        /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v magisk >/dev/null 2>&1; then
        magisk resetprop ro.gfx.driver.0 "${carrier.packageName}"
      elif command -v resetprop >/dev/null 2>&1; then
        resetprop ro.gfx.driver.0 "${carrier.packageName}"
      fi

      # Opt-in the target package in Settings.Global.updatable_driver_production_opt_in_apps
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        NEW_OPT_IN="$packageName"
      else
        NEW_OPT_IN="${'$'}NEW_OPT_IN,$packageName"
      fi
      settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      printf '%s' "$driverFingerprint" > "${'$'}ACTIVE_HASH_FILE"

      # Ensure package is not in opt_out list
      CUR_OPT_OUT=$(settings get global updatable_driver_production_opt_out_apps)
      if [ "${'$'}CUR_OPT_OUT" != "null" ] && [ -n "${'$'}CUR_OPT_OUT" ]; then
        NEW_OPT_OUT=$(echo "${'$'}CUR_OPT_OUT" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
        if [ -z "${'$'}NEW_OPT_OUT" ]; then
          settings delete global updatable_driver_production_opt_out_apps
        else
          settings put global updatable_driver_production_opt_out_apps "${'$'}NEW_OPT_OUT"
        fi
      fi

      # Force-stop target app so next launch unloads Zygote builtin driver and loads our custom driver
      am force-stop "$packageName"
      echo "ROOT_APPLY_OK"
    """.trimIndent()

    val res = execRoot(script)
    extractedSo.delete()

    if (!res.isSuccess || !res.stdout.contains("ROOT_APPLY_OK")) {
      return@withContext Result.failure(
        RuntimeException("Root driver injection failed (exit ${res.exitCode}): ${res.combined}")
      )
    }

    Result.success(carrier)
  }

  /**
   * Removes [packageName] from the shared Root driver opt-in set and restores stock driver behavior
   * when no other target packages remain opted in.
   */
  suspend fun removeRootDriver(packageName: String): Result<Unit> = withContext(Dispatchers.IO) {
    val carrier = resolveCarrierPackage().getOrNull()
    val carrierLibDir = carrier?.libArm64Dir ?: ""

    val script = """
      # Remove package from updatable_driver_production_opt_in_apps
      CUR_OPT_IN=$(settings get global updatable_driver_production_opt_in_apps)
      [ "${'$'}CUR_OPT_IN" = "null" ] && CUR_OPT_IN=""
      NEW_OPT_IN=$(echo "${'$'}CUR_OPT_IN" | tr ',' '\n' | grep -v '^$' | grep -vxF "$packageName" | tr '\n' ',' | sed 's/,$//')
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        settings delete global updatable_driver_production_opt_in_apps
      else
        settings put global updatable_driver_production_opt_in_apps "${'$'}NEW_OPT_IN"
      fi

      # Remove per-app files
      rm -rf "$SYNA_ROOT_DIR/drivers/$packageName"
      rm -rf "/data/local/tmp/synatools/$packageName"
      rm -f "/sdcard/Download/SynaTools/configs/$packageName.json"
      rm -rf "/sdcard/Android/data/$packageName/files/synatools"

      # If no apps remain opted in, clean carrier dir and restore stock ro.gfx.driver.0
      if [ -z "${'$'}NEW_OPT_IN" ]; then
        if [ -n "$carrierLibDir" ]; then
          BACKUP_DIR="$SYNA_ROOT_DIR/carrier_backup/${carrier?.packageName ?: ""}"
          if [ -f "${'$'}BACKUP_DIR/owned_files" ]; then
            while IFS= read -r TARGET_NAME; do
              [ -z "${'$'}TARGET_NAME" ] && continue
              TARGET_PATH="${'$'}carrierLibDir/${'$'}TARGET_NAME"
              if [ -f "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" ]; then
                cp -p "${'$'}BACKUP_DIR/${'$'}TARGET_NAME" "${'$'}TARGET_PATH"
                chown system:system "${'$'}TARGET_PATH" 2>/dev/null || true
              else
                rm -f "${'$'}TARGET_PATH"
              fi
            done < "${'$'}BACKUP_DIR/owned_files"
            rm -rf "${'$'}BACKUP_DIR"
          fi
        fi
        if [ "${carrier?.requiresOverlayMount == true}" = "true" ]; then
          umount "${carrier?.codePath ?: ""}" 2>/dev/null || true
          rm -rf "$SYNA_ROOT_DIR/carrier_overlay/${carrier?.packageName ?: ""}"
        fi
        rm -f "$SYNA_ROOT_DIR/active_driver_sha256"
        if [ -f "$STOCK_PROP_FILE" ]; then
          STOCK_DRV=$(cat "$STOCK_PROP_FILE")
          if [ -n "${'$'}STOCK_DRV" ]; then
            if [ -x /data/adb/ksu/bin/resetprop ]; then
              /data/adb/ksu/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif [ -x /data/adb/ap/bin/resetprop ]; then
              /data/adb/ap/bin/resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v magisk >/dev/null 2>&1; then
              magisk resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            elif command -v resetprop >/dev/null 2>&1; then
              resetprop ro.gfx.driver.0 "${'$'}STOCK_DRV"
            fi
          fi
        fi
      else
        # Another app is still opted in: ensure its staged driver is active in carrierLibDir
        LAST_PKG=$(echo "${'$'}NEW_OPT_IN" | tr ',' '\n' | tail -n 1)
        if [ -n "${'$'}LAST_PKG" ] && [ -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" ] && [ -n "$carrierLibDir" ]; then
          VK_HW=$(getprop ro.hardware.vulkan)
          [ -z "${'$'}VK_HW" ] && VK_HW="adreno"
          cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chown system:system "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chmod 755 "$carrierLibDir/vulkan.${'$'}VK_HW.so"
          chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}VK_HW.so" 2>/dev/null || true
          BOARD_PLT=$(getprop ro.board.platform)
          if [ -n "${'$'}BOARD_PLT" ] && [ "${'$'}BOARD_PLT" != "${'$'}VK_HW" ]; then
            cp -f "$SYNA_ROOT_DIR/drivers/${'$'}LAST_PKG/vulkan.driver.so" "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chown system:system "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chmod 755 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so"
            chcon u:object_r:apk_data_file:s0 "$carrierLibDir/vulkan.${'$'}BOARD_PLT.so" 2>/dev/null || true
          fi
        fi
      fi

      am force-stop "$packageName"
      echo "ROOT_REMOVE_OK"
    """.trimIndent()

    val res = execRoot(script)

    if (res.isSuccess) {
      Result.success(Unit)
    } else {
      Result.failure(RuntimeException("Failed removing root driver for $packageName: ${res.combined}"))
    }
  }

  suspend fun getOptedInRootPackages(): Set<String> = withContext(Dispatchers.IO) {
    try {
      val raw = android.provider.Settings.Global.getString(
        context.contentResolver,
        "updatable_driver_production_opt_in_apps"
      )
      if (!raw.isNullOrBlank() && raw != "null") {
        return@withContext raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
      }
    } catch (_: Exception) {
    }
    val res = execRoot("settings get global updatable_driver_production_opt_in_apps")
    if (!res.isSuccess || res.stdout == "null" || res.stdout.isBlank()) return@withContext emptySet()
    res.stdout.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
  }


  suspend fun getDriverConfigRoot(packageName: String): String = withContext(Dispatchers.IO) {
    val localDownloadCfg = File("/sdcard/Download/SynaTools/configs/$packageName.json")
    if (localDownloadCfg.exists() && localDownloadCfg.canRead()) {
      return@withContext localDownloadCfg.readText()
    }
    val tmpCfg = File("/data/local/tmp/synatools/$packageName/synatools_driver_config.json")
    if (tmpCfg.exists() && tmpCfg.canRead()) {
      return@withContext tmpCfg.readText()
    }
    val res = execRoot("cat '/data/local/tmp/synatools/$packageName/synatools_driver_config.json' 2>/dev/null || cat '/sdcard/Download/SynaTools/configs/$packageName.json' 2>/dev/null")
    if (res.isSuccess) res.stdout else ""
  }

  suspend fun getPipelineLogsRoot(packageName: String, maxLines: Int = 150): String = withContext(Dispatchers.IO) {
    val takeCount = if (maxLines in 10..500) maxLines else 150
    val script = """
      PID=$(pidof "$packageName" 2>/dev/null | awk '{print ${'$'}1}')
      OUT=$(logcat -d -s SynaTools-Bootstrap SynaTools-Bridge SynaTools-PLTHook Turnip freedreno vulkan Adreno MESA TU GraphicsEnvironment | tail -n $takeCount)
      if [ -n "${'$'}OUT" ]; then
        echo "${'$'}OUT"
      elif [ -n "${'$'}PID" ]; then
        logcat -d --pid="${'$'}PID" | tail -n $takeCount
      else
        echo "No pipeline logs found in logcat buffer."
      fi
    """.trimIndent()
    val res = execRoot(script)
    if (res.isSuccess && res.stdout.isNotBlank()) res.stdout else "No pipeline logs available."
  }

  suspend fun getPackageProcessIdRoot(packageName: String): Int = withContext(Dispatchers.IO) {
    val res = execRoot("pidof '$packageName' 2>/dev/null")
    if (!res.isSuccess) return@withContext -1
    res.stdout.trim().split("\\s+".toRegex()).firstOrNull()?.toIntOrNull() ?: -1
  }

  private suspend fun writeRootDriverConfigs(packageName: String, configJson: String) {
    try {
      val dlDir = File("/sdcard/Download/SynaTools/configs").apply { mkdirs() }
      File(dlDir, "$packageName.json").writeText(configJson)
    } catch (_: Exception) {
    }
    val escaped = configJson.replace("'", "'\\''")
    execRoot(
      """
      mkdir -p "/data/local/tmp/synatools/$packageName"
      mkdir -p "/sdcard/Download/SynaTools/configs"
      printf '%s' '$escaped' > "/data/local/tmp/synatools/$packageName/synatools_driver_config.json"
      printf '%s' '$escaped' > "/sdcard/Download/SynaTools/configs/$packageName.json"
      chmod -R 777 "/data/local/tmp/synatools/$packageName"
      """.trimIndent()
    )
  }


  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  private fun is64BitLibraryPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.startsWith("lib64/") || "/lib64/" in lower || "arm64-v8a" in lower || "/arm64/" in lower || lower.startsWith("libvulkan_")
  }

  private fun extractVulkanSoFromZip(driverZip: File, libraryNameHint: String, destFile: File) {
    if (driverZip.extension.equals("so", ignoreCase = true)) {
      require(driverZip.name.contains("vulkan", ignoreCase = true)) { "Standalone library is not named as a Vulkan ICD." }
      driverZip.copyTo(destFile, overwrite = true)
      validateArm64Elf(destFile)
      return
    }
    ZipFile(driverZip).use { zip ->
      var targetLibName = libraryNameHint

      // Check meta.json inside the zip first
      val metaEntry = zip.getEntry("meta.json")
      if (metaEntry != null) {
        try {
          val metaStr = zip.getInputStream(metaEntry).bufferedReader().use { it.readText() }
          val json = JSONObject(metaStr)
          val metaLib = json.optString("libraryName", "")
          if (metaLib.isNotBlank()) {
            targetLibName = metaLib
          }
        } catch (_: Exception) {
        }
      }

      val entries = zip.entries().asSequence().toList()
      val chosenEntry = entries.firstOrNull { !it.isDirectory && it.name == targetLibName }
        ?: entries.firstOrNull { !it.isDirectory && it.name.substringAfterLast('/') == targetLibName && is64BitLibraryPath(it.name) }
        ?: entries.filter { !it.isDirectory && it.name.endsWith(".so", ignoreCase = true) && it.name.substringAfterLast('/').contains("vulkan", ignoreCase = true) }
          .sortedByDescending { if (is64BitLibraryPath(it.name)) 1 else 0 }
          .firstOrNull()
        ?: throw IllegalArgumentException("No Vulkan ICD library matching '$targetLibName' was found inside ${driverZip.name}")

      require(is64BitLibraryPath(chosenEntry.name)) {
        "Selected Vulkan ICD is not in a 64-bit library path: ${chosenEntry.name}"
      }
      zip.getInputStream(chosenEntry).use { input ->
        destFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
      validateArm64Elf(destFile)
    }
  }

  private fun validateArm64Elf(file: File) {
    val header = ByteArray(20)
    file.inputStream().use { input ->
      var offset = 0
      while (offset < header.size) {
        val count = input.read(header, offset, header.size - offset)
        require(count > 0) { "Truncated ELF header in ${file.name}" }
        offset += count
      }
    }
    require(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
      header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()) {
      "${file.name} is not an ELF shared library."
    }
    require(header[4].toInt() == 2) { "${file.name} is not a 64-bit ELF library." }
    val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
    require(machine == 183) { "${file.name} is not an ARM64/AArch64 library (ELF machine=$machine)." }
  }
}
