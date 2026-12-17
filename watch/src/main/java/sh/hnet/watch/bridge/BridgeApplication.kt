package sh.hnet.watch.bridge

import android.app.Application

/**
 * The bridge's process: persistent (started at boot and restarted by the system, as Android's own Phone and NFC), no
 * UI, its own uid (LOGIKA-1 D39 A).
 */
class BridgeApplication : Application() {
    lateinit var bridge: Bridge
        private set

    override fun onCreate() {
        super.onCreate()
        bridge = Bridge(this).also { it.start() }
    }
}
