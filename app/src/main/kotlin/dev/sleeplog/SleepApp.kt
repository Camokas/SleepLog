package dev.sleeplog

import android.app.Application
import android.content.Context
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.net.HttpTransport
import dev.sleeplog.net.UrlTransport
import dev.sleeplog.sync.DropboxClient
import dev.sleeplog.sync.KeystoreVault
import dev.sleeplog.sync.SyncManager
import dev.sleeplog.sync.TokenVault
import dev.sleeplog.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

open class SleepApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Created on first use; nothing runs until the screen asks for data. */
    val repository: SleepRepository by lazy { SleepRepository(this, appScope, clock = DeviceClock) }

    private val transport: HttpTransport by lazy { createTransport() }

    val sync: SyncManager by lazy {
        SyncManager(
            repo = repository,
            client = DropboxClient(transport, createVault(), DeviceClock),
            prefs = getSharedPreferences("sync", Context.MODE_PRIVATE),
            scope = appScope,
            clock = DeviceClock,
            io = Dispatchers.IO,
            builtInKey = BuildConfig.DROPBOX_APP_KEY,
        )
    }

    val updates: UpdateManager by lazy {
        UpdateManager(
            transport = transport,
            prefs = getSharedPreferences("updates", Context.MODE_PRIVATE),
            scope = appScope,
            clock = DeviceClock,
            io = Dispatchers.IO,
            current = BuildConfig.VERSION_NAME,
        )
    }

    // Replaced in tests, which must not touch the network or the device keystore.
    protected open fun createTransport(): HttpTransport = UrlTransport()

    protected open fun createVault(): TokenVault = KeystoreVault(File(noBackupFilesDir, "dropbox.bin"))
}

/** The system clock in whatever time zone the phone is in right now, even after travelling. */
object DeviceClock : Clock() {
    override fun getZone(): ZoneId = ZoneId.systemDefault()
    override fun instant(): Instant = Instant.now()
    override fun withZone(zone: ZoneId): Clock = system(zone)
}
