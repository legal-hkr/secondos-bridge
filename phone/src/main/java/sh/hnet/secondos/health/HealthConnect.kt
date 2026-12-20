package sh.hnet.secondos.health

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.HealthPermissions
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.StepsRecord
import android.health.connect.datatypes.units.Length
import android.os.UserManager
import android.util.Log
import androidx.core.os.asOutcomeReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.Instant
import java.time.ZoneId

/**
 * Health Connect as the app uses it (SPEC §4.15): the platform's own (`android.health.connect`, part of Android 14
 * and later, which is all this app runs on) – not the Jetpack client, which on these versions only wraps it and
 * would bring an exported service for older phones' Health Connect app into the manifest. **Writing only**: the
 * app asks for no permission to read and never reads anything back.
 */
class HealthConnect(private val context: Context) {
    private val manager: HealthConnectManager? = context.getSystemService(HealthConnectManager::class.java)

    /** False where the system has no Health Connect for this user (a work profile). */
    val available: Boolean
        get() = manager != null && context.getSystemService(UserManager::class.java)?.isProfile != true

    /** Every permission the app writes with is granted: they are ordinary runtime permissions, given on Health Connect's own screen. */
    fun granted(): Boolean = PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    enum class Outcome { WRITTEN, NOT_PERMITTED, FAILED }

    /**
     * [writes] into Health Connect as recorded by the watch ([manufacturer], [model]: as the watch names itself). A
     * quarter written before is replaced when it comes with a higher sum. Nothing of them is logged.
     */
    suspend fun write(writes: List<QuarterWrite>, manufacturer: String?, model: String?): Outcome {
        val manager = manager ?: return Outcome.FAILED
        val device = Device.Builder().setType(Device.DEVICE_TYPE_WATCH).apply {
            manufacturer?.let(::setManufacturer)
            model?.let(::setModel)
        }.build()
        val zone = ZoneId.systemDefault().rules
        val records = ArrayList<Record>(writes.size * 2)
        try {
            for (write in writes) {
                val start = Instant.ofEpochMilli(write.startMs)
                val end = Instant.ofEpochMilli(write.endMs)
                records += StepsRecord.Builder(metadata(device, write.stepsId, write.steps), start, end, write.steps)
                    .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                if (write.distance > 0) {
                    records += DistanceRecord.Builder(metadata(device, write.distanceId, write.distance), start, end, Length.fromMeters(write.distance / 1000.0))
                        .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                }
            }
        } catch (e: IllegalArgumentException) {
            // The platform's own checks on a record, beyond the plan's: nothing is written, the quarters wait
            return Outcome.FAILED
        }
        return try {
            suspendCancellableCoroutine { continuation -> manager.insertRecords(records, Runnable::run, continuation.asOutcomeReceiver()) }
            Outcome.WRITTEN
        } catch (e: HealthConnectException) {
            if (e.errorCode == HealthConnectException.ERROR_SECURITY) Outcome.NOT_PERMITTED else Outcome.FAILED
        } catch (e: SecurityException) {
            Outcome.NOT_PERMITTED
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Whatever else the system's service may answer with: the quarters wait on the watch
            Log.i(TAG, "Health Connect: ${e.javaClass.simpleName}")
            Outcome.FAILED
        }
    }

    private fun metadata(device: Device, id: String, version: Long): Metadata = Metadata.Builder()
        .setDevice(device)
        .setRecordingMethod(Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED)
        .setClientRecordId(id)
        .setClientRecordVersion(version)
        .build()

    companion object {
        private const val TAG = "HealthConnect"

        /** What the app asks Health Connect for: to write the two kinds of record a quarter of steps becomes. */
        val PERMISSIONS: Array<String> = arrayOf(HealthPermissions.WRITE_STEPS, HealthPermissions.WRITE_DISTANCE)

        /**
         * Health Connect's own first page, which lists the apps that use it – this one among them, with its
         * permissions a tap away. The page of one app's permissions ([HealthConnectManager.ACTION_MANAGE_HEALTH_PERMISSIONS])
         * is the system's alone to open (seen on Android 17: it asks for `GRANT_RUNTIME_PERMISSIONS`). The platform's SDK
         * has no name for this action; it is what the Jetpack client's `ACTION_HEALTH_CONNECT_SETTINGS` is on Android 14
         * and later.
         */
        fun settingsIntent(): Intent = Intent("android.health.connect.action.HEALTH_HOME_SETTINGS")
    }
}
