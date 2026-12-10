package dev.synatools.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.weight
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dev.synatools.app.SynaToolsApplication
import dev.synatools.app.domain.GameApp
import dev.synatools.app.domain.GameScanner
import dev.synatools.app.domain.PatchOrchestrator
import dev.synatools.app.drivers.DownloadProgress
import dev.synatools.app.drivers.DriverCatalogRepository
import dev.synatools.app.drivers.DriverMetadata
import dev.synatools.app.drivers.GpuDetector
import dev.synatools.app.privileged.OperatingMode
import dev.synatools.app.ui.components.ProgressModal
import dev.synatools.app.ui.screens.CatalogScreen
import dev.synatools.app.ui.screens.DiagnosticsScreen
import dev.synatools.app.ui.screens.GameDetailSheet
import dev.synatools.app.ui.screens.GamesScreen
import dev.synatools.app.ui.theme.BgDark
import dev.synatools.app.ui.theme.SynaToolsTheme
import dev.synatools.app.ui.theme.PrimaryNeon
import dev.synatools.app.ui.theme.SurfaceDark
import dev.synatools.app.ui.theme.TextSecondary
import dev.synatools.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
  GAMES("Games", Icons.Default.SportsEsports),
  CATALOG("Catalog", Icons.Default.Download),
  DIAGNOSTICS("Diagnostics", Icons.Default.Info)
}

class MainActivity : ComponentActivity() {

  private val app by lazy { SynaToolsApplication.instance }
  private val scanner by lazy { GameScanner(this) }
  private val orchestrator by lazy {
    PatchOrchestrator(
      this,
      app.patcherEngine,
      app.privilegedClient,
      app.driverManager,
      app.driverDownloader
    )
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContent {
      SynaToolsTheme {
        MainContent()
      }
    }
  }

  override fun onResume() {
    super.onResume()
    lifecycleScope.launch {
      runCatching { app.privilegedClient.refreshCapabilities() }
        .onFailure { android.util.Log.w("SynaTools", "Capability refresh failed on resume", it) }
    }
    val prefs = getSharedPreferences("synatools_patch_status", MODE_PRIVATE)
    val activePackage = prefs.getString("active_package", null)
    val activeApp = prefs.getString("active_app", "Patched app")
    val activeDriver = prefs.getString("active_driver", "Driver")
    if (prefs.getBoolean("overlay_enabled", true) && !activePackage.isNullOrBlank() &&
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
      runCatching {
        PatchStatusOverlayService.update(this, activePackage, activeApp.orEmpty(), activeDriver.orEmpty())
      }.onFailure {
        android.util.Log.e("SynaTools", "Unable to restore patch status overlay", it)
      }
    }
  }

  @Composable
  private fun MainContent() {
    var currentScreen by rememberSaveable { mutableStateOf(Screen.GAMES) }

    val shizukuState by app.privilegedClient.shizukuState.collectAsState()
    val rootStatus by app.privilegedClient.rootStatus.collectAsState()
    val operatingMode by app.privilegedClient.operatingMode.collectAsState()
    val modePreference by app.privilegedClient.modePreference.collectAsState()

    // Do not create an EGL context during initial Compose composition on the UI thread.
    // Some vendor EGL implementations terminate or throw when queried from this path.
    var detectedGpu by remember {
      mutableStateOf(
        dev.synatools.app.drivers.AdrenoGpu(
          model = null,
          gen = dev.synatools.app.drivers.AdrenoGen.UNKNOWN,
          rawRenderer = "Detecting GPU…",
          family = dev.synatools.app.drivers.GpuFamily.UNKNOWN,
          vendor = dev.synatools.app.drivers.GpuVendor.UNKNOWN
        )
      )
    }

    var games by remember { mutableStateOf<List<GameApp>>(emptyList()) }
    var isGamesLoading by remember { mutableStateOf(false) }

    var catalogDrivers by remember { mutableStateOf<List<DriverMetadata>>(emptyList()) }
    var isCatalogLoading by remember { mutableStateOf(false) }
    val downloadingMap = remember { mutableStateMapOf<String, Int>() }

    var selectedGamePackage by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedGame = remember(games, selectedGamePackage) {
      selectedGamePackage?.let { pkg -> games.find { it.packageName == pkg } }
    }
    var patchProgressStep by remember { mutableStateOf<String?>(null) }
    var patchProgressPercent by remember { mutableFloatStateOf(0f) }
    val patchStatusPrefs = remember { getSharedPreferences("synatools_patch_status", MODE_PRIVATE) }
    var activePatchStatus by remember {
      mutableStateOf(patchStatusPrefs.getString("active_status", null))
    }

    val storageLauncher = rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult()
    ) {
      // Refreshes view state when returning from settings
    }

    fun requestStoragePermission() {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        try {
          val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:$packageName")
          }
          storageLauncher.launch(intent)
        } catch (e: Exception) {
          val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
          storageLauncher.launch(intent)
        }
      }
    }

    var includeSystemApps by rememberSaveable { mutableStateOf(false) }

    fun loadGames(includeSystem: Boolean = includeSystemApps) {
      lifecycleScope.launch {
        isGamesLoading = true
        try {
          games = runCatching {
            scanner.scanGames(includeAllApps = includeSystem)
          }.onFailure { error ->
            android.util.Log.e("SynaTools", "Game scan failed; keeping the app open", error)
          }.getOrDefault(emptyList())
        } finally {
          isGamesLoading = false
        }
      }
    }

    fun loadCatalog() {
      lifecycleScope.launch {
        isCatalogLoading = true
        try {
          catalogDrivers = runCatching {
            app.catalogRepository.fetchAllSources()
          }.onFailure { error ->
            android.util.Log.e("SynaTools", "Driver catalog load failed; keeping the app open", error)
          }.getOrDefault(emptyList())
        } finally {
          isCatalogLoading = false
        }
      }
    }

    LaunchedEffect(Unit) {
      withContext(Dispatchers.IO) {
        detectedGpu = runCatching { GpuDetector.detect() }
          .getOrElse { error ->
            android.util.Log.e("SynaTools", "GPU detection failed", error)
            dev.synatools.app.drivers.AdrenoGpu(
              model = null,
              gen = dev.synatools.app.drivers.AdrenoGen.UNKNOWN,
              rawRenderer = "GPU detection unavailable",
              family = dev.synatools.app.drivers.GpuFamily.UNKNOWN,
              vendor = dev.synatools.app.drivers.GpuVendor.UNKNOWN
            )
          }
      }
      runCatching { app.privilegedClient.refreshCapabilities() }
        .onFailure { android.util.Log.w("SynaTools", "Initial capability probe failed", it) }
      loadGames()
      loadCatalog()
    }

    Scaffold(
      bottomBar = {
        Column {
          NavigationBar(
            containerColor = SurfaceDark,
            contentColor = PrimaryNeon
          ) {
            Screen.entries.forEach { screen ->
              NavigationBarItem(
                selected = currentScreen == screen,
                onClick = { currentScreen = screen },
                icon = { Icon(screen.icon, contentDescription = screen.title) },
                label = null,
                alwaysShowLabel = false,
                colors = NavigationBarItemDefaults.colors(
                  selectedIconColor = Color.Black,
                  indicatorColor = PrimaryNeon,
                  unselectedIconColor = TextSecondary
                )
              )
            }
          }
          Row(
            modifier = Modifier.fillMaxWidth().clickable {
              runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://saweria.co/synarwars")))
              }.onFailure {
                Toast.makeText(this@MainActivity, "Unable to open donation page", Toast.LENGTH_SHORT).show()
              }
            }.padding(vertical = 7.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center
          ) {
            Text("Donate", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
          }
        }
      },
      containerColor = BgDark
    ) { padding ->
      Column(
        modifier = Modifier
          .fillMaxSize()
          .padding(padding)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Image(
            painter = painterResource(id = R.drawable.synatools_logo),
            contentDescription = "SynaTools logo",
            modifier = Modifier.size(38.dp)
          )
          androidx.compose.foundation.layout.Spacer(Modifier.width(10.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text("SynaTools", color = PrimaryNeon, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text("Created by @synarwars", color = TextSecondary, fontSize = 11.sp)
          }
        }
        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
        when (currentScreen) {
          Screen.GAMES -> GamesScreen(
            games = games,
            isLoading = isGamesLoading,
            detectedGpu = detectedGpu,
            operatingMode = operatingMode,
            rootStatus = rootStatus,
            shizukuState = shizukuState,
            modePreference = modePreference,
            patchStatusLabel = activePatchStatus,
            onChangeModePreference = { pref ->
              app.privilegedClient.setModePreference(pref)
            },
            includeSystemApps = includeSystemApps,
            onToggleSystemApps = {
              includeSystemApps = it
              loadGames(it)
            },
            onRefresh = {
              lifecycleScope.launch {
                app.privilegedClient.refreshCapabilities()
                loadGames(includeSystemApps)
              }
            },
            onRequestShizuku = {
              lifecycleScope.launch {
                app.privilegedClient.requestPermission()
                app.privilegedClient.refreshCapabilities()
              }
            },
            onRequestStorage = { requestStoragePermission() },
            onSelectGame = { selectedGamePackage = it.packageName }
          )

          Screen.CATALOG -> CatalogScreen(
            drivers = catalogDrivers,
            sources = DriverCatalogRepository.DEFAULT_SOURCES,
            detectedGpu = detectedGpu,
            isLoading = isCatalogLoading,
            downloadingMap = downloadingMap,
            onRefresh = { loadCatalog() },
            onDownloadDriver = { driver ->
              lifecycleScope.launch {
                app.driverDownloader.downloadDriver(driver).collect { progress ->
                  when (progress) {
                    is DownloadProgress.Progress -> {
                      downloadingMap[driver.id] = progress.percentage
                    }
                    is DownloadProgress.Completed -> {
                      downloadingMap.remove(driver.id)
                      Toast.makeText(this@MainActivity, "Downloaded ${driver.name}", Toast.LENGTH_SHORT).show()
                      loadCatalog()
                    }
                    is DownloadProgress.Failed -> {
                      downloadingMap.remove(driver.id)
                      Toast.makeText(this@MainActivity, "Download failed: ${progress.error.message}", Toast.LENGTH_LONG).show()
                    }
                  }
                }
              }
            },
            onImportZip = { uri ->
              lifecycleScope.launch {
                val mime = contentResolver.getType(uri).orEmpty().lowercase()
                val originalName = runCatching {
                  contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                  }
                }.getOrNull()
                val inferredExtension = originalName?.substringAfterLast('.', "")?.lowercase()
                val extension = when {
                  mime.contains("json") -> "json"
                  mime.contains("zip") -> "zip"
                  inferredExtension in setOf("so", "zip", "json") -> inferredExtension!!
                  else -> "so"
                }
                val safeBaseName = originalName?.substringAfterLast('/')?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                  ?.takeIf { it.endsWith(".$extension", ignoreCase = true) }
                  ?: "custom_driver_${System.currentTimeMillis()}.$extension"
                val res = app.driverManager.importDriverFromUri(uri, safeBaseName)
                if (res.isSuccess) {
                  Toast.makeText(this@MainActivity, "Custom driver imported!", Toast.LENGTH_SHORT).show()
                  loadCatalog()
                } else {
                  Toast.makeText(this@MainActivity, "Failed to import: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
              }
            }
          )

          Screen.DIAGNOSTICS -> DiagnosticsScreen(
            detectedGpu = detectedGpu,
            operatingMode = operatingMode,
            rootStatus = rootStatus,
            shizukuState = shizukuState,
            modePreference = modePreference,
            onChangeModePreference = { pref ->
              app.privilegedClient.setModePreference(pref)
            },
            privilegedClient = app.privilegedClient
          )
        }

        // Detail Sheet
        selectedGame?.let { game ->
          GameDetailSheet(
            game = game,
            availableDrivers = catalogDrivers,
            detectedGpu = detectedGpu,
            isRootMode = operatingMode == OperatingMode.ROOT,
            privilegedClient = app.privilegedClient,
            onDismiss = { selectedGamePackage = null },
            onPatchGame = { targetGame, driver, skiaRenderer ->
              selectedGamePackage = null
              if (detectedGpu.family != dev.synatools.app.drivers.GpuFamily.ADRENO) {
                Toast.makeText(
                  this@MainActivity,
                  "Custom driver activation is currently limited to detected Adreno GPUs. This GPU is diagnostics-only; no compatible vendor backend is registered.",
                  Toast.LENGTH_LONG
                ).show()
                return@GameDetailSheet
              }
              lifecycleScope.launch {
                patchProgressStep = if (operatingMode == OperatingMode.ROOT) {
                  "Starting Root zero-patch driver workflow..."
                } else {
                  "Starting APK patch workflow..."
                }
                patchProgressPercent = 0.05f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                  Settings.canDrawOverlays(this@MainActivity) &&
                  patchStatusPrefs.getBoolean("overlay_enabled", true)) {
                  PatchStatusOverlayService.update(
                    this@MainActivity, targetGame.packageName, targetGame.appName,
                    driver.name, "PATCHING", 5
                  )
                }

                val res = orchestrator.patchAndInstallGame(
                  targetGame,
                  driver,
                  skiaRenderer
                ) { step, progress ->
                  patchProgressStep = step
                  patchProgressPercent = progress
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    Settings.canDrawOverlays(this@MainActivity) &&
                    patchStatusPrefs.getBoolean("overlay_enabled", true)) {
                    PatchStatusOverlayService.update(
                      this@MainActivity, targetGame.packageName, targetGame.appName,
                      driver.name, "PATCHING", (progress * 100).toInt().coerceIn(0, 100)
                    )
                  }
                }

                patchProgressStep = null
                if (res.isSuccess) {
                  val msg = if (operatingMode == OperatingMode.ROOT) {
                    "Root driver ${driver.name} enabled for ${targetGame.appName} (Zero APK Patch)!"
                  } else {
                    "Successfully injected ${driver.name} into ${targetGame.appName}!"
                  }
                  Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                  activePatchStatus = "${targetGame.appName} • ${driver.name}"
                  patchStatusPrefs.edit()
                    .putString("active_status", activePatchStatus)
                    .putString("active_package", targetGame.packageName)
                    .putString("active_app", targetGame.appName)
                    .putString("active_driver", driver.name)
                    .putBoolean("overlay_enabled", true)
                    .apply()
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this@MainActivity)) {
                    PatchStatusOverlayService.update(this@MainActivity, targetGame.packageName, targetGame.appName, driver.name, "PATCHED", 100)
                  } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Toast.makeText(this@MainActivity, "Allow display over other apps to enable the floating patch status.", Toast.LENGTH_LONG).show()
                    runCatching {
                      startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }
                  }
                  app.privilegedClient.refreshCapabilities()
                  loadGames()
                  loadCatalog()
                } else {
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    Settings.canDrawOverlays(this@MainActivity) &&
                    patchStatusPrefs.getBoolean("overlay_enabled", true)) {
                    PatchStatusOverlayService.update(
                      this@MainActivity, targetGame.packageName, targetGame.appName,
                      driver.name, "FAILED", -1
                    )
                  }
                  Toast.makeText(this@MainActivity, "Failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
              }
            },
            onUnpatchGame = { targetGame ->
              selectedGamePackage = null
              lifecycleScope.launch {
                patchProgressStep = "Restoring stock configuration..."
                patchProgressPercent = 0.1f
                val res = orchestrator.unpatchGame(targetGame) { step, progress ->
                  patchProgressStep = step
                  patchProgressPercent = progress
                }
                patchProgressStep = null
                if (res.isSuccess) {
                  Toast.makeText(this@MainActivity, "Restored stock configuration for ${targetGame.appName}", Toast.LENGTH_SHORT).show()
                  if (patchStatusPrefs.getString("active_package", null) == targetGame.packageName) {
                    activePatchStatus = null
                    patchStatusPrefs.edit().clear().apply()
                    PatchStatusOverlayService.stop(this@MainActivity)
                  }
                  app.privilegedClient.refreshCapabilities()
                  loadGames()
                  loadCatalog()
                } else {
                  Toast.makeText(this@MainActivity, "Restore failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
              }
            }
          )
        }

        // Progress Modal
        patchProgressStep?.let { step ->
          ProgressModal(
            step = step,
            progress = patchProgressPercent,
            onDismiss = {}
          )
        }
        }
      }
    }
  }
}
