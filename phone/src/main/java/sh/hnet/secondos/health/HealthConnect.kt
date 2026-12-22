package sh.hnet.secondos.health

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.HealthPermissions
import android.health.connect.datatypes.ActiveCaloriesBurnedRecord
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.RestingHeartRateRecord
import android.health.connect.datatypes.StepsRecord
import android.health.connect.datatypes.units.Energy
import android.health.connect.datatypes.units.Length
import android.os.UserManager
import android.util.Log
import androidx.core.os.asOutcomeReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import sh.hnet.secondos.protocol.wire.HealthKinds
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

    /**
     * The kinds of data the app may write now ([HealthKinds] as bits): those with every permission they need. They
     * are ordinary runtime permissions, given and taken on Health Connect's own screens.
     */
    fun kinds(): Int = kinds { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    enum class Outcome { WRITTEN, NOT_PERMITTED, FAILED }

    /**
     * [kinds] of [batch] into Health Connect as recorded by the watch ([manufacturer], [model]: as the watch names
     * itself), all of it or nothing. A quarter written before is replaced when it comes with a higher sum, a day's
     * resting heart rate whenever it comes again. Nothing of them is logged.
     */
    suspend fun write(batch: HealthBatch, kinds: Int, manufacturer: String?, model: String?): Outcome {
        val manager = manager ?: return Outcome.FAILED
        val device = Device.Builder().setType(Device.DEVICE_TYPE_WATCH).apply {
            manufacturer?.let(::setManufacturer)
            model?.let(::setModel)
        }.build()
        val zone = ZoneId.systemDefault().rules
        val records = ArrayList<Record>(batch.quarters.size * 3 + batch.heart.size + batch.resting.size)
        try {
            for (write in batch.quarters) {
                val start = Instant.ofEpochMilli(write.startMs)
                val end = Instant.ofEpochMilli(write.endMs)
                if (kinds and HealthKinds.STEPS != 0) {
                    records += StepsRecord.Builder(metadata(device, write.stepsId, write.steps), start, end, write.steps)
                        .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                    if (write.distance > 0) {
                        records += DistanceRecord.Builder(metadata(device, write.distanceId, write.distance), start, end, Length.fromMeters(write.distance / 1000.0))
                            .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                    }
                }
                // The platform's calories are the small ones, a thousandth of a kilocalorie: the unit the watch sends
                if (kinds and HealthKinds.ENERGY != 0 && write.energy > 0) {
                    records += ActiveCaloriesBurnedRecord.Builder(metadata(device, write.energyId, write.energy), start, end, Energy.fromCalories(write.energy.toDouble()))
                        .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                }
            }
            if (kinds and HealthKinds.HEART != 0) {
                for (write in batch.heart) {
                    val start = Instant.ofEpochMilli(write.startMs)
                    val end = Instant.ofEpochMilli(write.endMs)
                    records += HeartRateRecord.Builder(metadata(device, write.id, 0), start, end, listOf(HeartRateRecord.HeartRateSample(write.bpm, start)))
                        .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                }
                // The latest word on a day is the one that counts: it can be lower than the one before – that is how
                // a resting rate goes over the day – or higher, after everything was deleted on the watch
                for (write in batch.resting) {
                    val at = Instant.ofEpochMilli(write.atMs)
                    records += RestingHeartRateRecord.Builder(metadata(device, write.id, batch.version), at, write.bpm).setZoneOffset(zone.getOffset(at)).build()
                }
            }
        } catch (e: IllegalArgumentException) {
            // The platform's own checks on a record, beyond the plan's: nothing is written, all of it waits
            return Outcome.FAILED
        }
        // Nothing of these is of a kind the app may write: they count as written, as far as it can
        if (records.isEmpty()) return Outcome.WRITTEN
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

        /** What each kind of data needs to be written: the permissions for the records it becomes. */
        private val NEEDS: Map<Int, List<String>> = mapOf(
            HealthKinds.STEPS to listOf(HealthPermissions.WRITE_STEPS, HealthPermissions.WRITE_DISTANCE),
            HealthKinds.ENERGY to listOf(HealthPermissions.WRITE_ACTIVE_CALORIES_BURNED),
            HealthKinds.HEART to listOf(HealthPermissions.WRITE_HEART_RATE, HealthPermissions.WRITE_RESTING_HEART_RATE),
        )

        /** What the app asks Health Connect for, for [kinds] of data: to write, never to read. */
        fun permissions(kinds: Int = HealthKinds.ALL): Array<String> = NEEDS.filterKeys { kinds and it != 0 }.values.flatten().toTypedArray()

        /** The kinds of data that have every permission they need, by [granted]. */
        fun kinds(granted: (String) -> Boolean): Int = NEEDS.entries.fold(0) { kinds, (kind, needs) -> if (needs.all(granted)) kinds or kind else kinds }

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
