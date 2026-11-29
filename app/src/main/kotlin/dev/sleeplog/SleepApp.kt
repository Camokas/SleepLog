package dev.sleeplog

import android.app.Application
import dev.sleeplog.data.SleepRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class SleepApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Created on first use; nothing runs until the screen asks for data. */
    val repository: SleepRepository by lazy { SleepRepository(this, appScope, clock = DeviceClock) }
}

/** The system clock in whatever time zone the phone is in right now, even after travelling. */
object DeviceClock : Clock() {
    override fun getZone(): ZoneId = ZoneId.systemDefault()
    override fun instant(): Instant = Instant.now()
    override fun withZone(zone: ZoneId): Clock = system(zone)
}
