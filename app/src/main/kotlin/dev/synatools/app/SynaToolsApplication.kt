package dev.synatools.app

import android.app.Application
import dev.synatools.app.drivers.DriverCatalogRepository
import dev.synatools.app.drivers.DriverDownloader
import dev.synatools.app.drivers.DriverManager
import dev.synatools.app.patcher.ApkPatcherEngine
import dev.synatools.app.privileged.PrivilegedClient

class SynaToolsApplication : Application() {

  lateinit var catalogRepository: DriverCatalogRepository
    private set
  lateinit var driverDownloader: DriverDownloader
    private set
  lateinit var driverManager: DriverManager
    private set
  lateinit var privilegedClient: PrivilegedClient
    private set
  val patcherEngine: ApkPatcherEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    ApkPatcherEngine()
  }

  override fun onCreate() {
    super.onCreate()
    instance = this

    catalogRepository = DriverCatalogRepository(this)
    driverDownloader = DriverDownloader(this)
    driverManager = DriverManager(this)
    privilegedClient = PrivilegedClient(this)
  }

  companion object {
    lateinit var instance: SynaToolsApplication
      private set
  }
}
