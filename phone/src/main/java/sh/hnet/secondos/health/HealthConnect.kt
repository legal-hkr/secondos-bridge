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
import android.health.connect.datatypes.ElevationGainedRecord
import android.health.connect.datatypes.ExerciseRoute
import android.health.connect.datatypes.ExerciseSegment
import android.health.connect.datatypes.ExerciseSegmentType
import android.health.connect.datatypes.ExerciseSessionRecord
import android.health.connect.datatypes.ExerciseSessionType
import android.health.connect.datatypes.FloorsClimbedRecord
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
import sh.hnet.secondos.R
import sh.hnet.secondos.protocol.wire.HealthKinds
import sh.hnet.secondos.protocol.wire.WorkoutPlace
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

    /** [REFUSED]: Health Connect's checks say that what was to be written can't be, now or later. */
    enum class Outcome { WRITTEN, NOT_PERMITTED, REFUSED, FAILED }

    /**
     * [kinds] of [batch] into Health Connect as recorded by the watch ([manufacturer], [model]: as the watch names
     * itself), all of it or nothing. A quarter written before is replaced when it comes with a higher sum, a day's
     * resting heart rate whenever it comes again. Nothing of them is logged.
     */
    suspend fun write(batch: HealthBatch, kinds: Int, manufacturer: String?, model: String?): Outcome {
        val device = device(manufacturer, model)
        val zone = ZoneId.systemDefault().rules
        val records = ArrayList<Record>(batch.quarters.size * 3 + batch.heart.size + batch.resting.size)
        try {
            for (write in batch.quarters) {
                if (kinds and HealthKinds.STEPS != 0) {
                    for (steps in write.ofSteps) {
                        val (start, end) = steps.time()
                        records += StepsRecord.Builder(metadata(device, steps.id, write.steps), start, end, steps.amount)
                            .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                    }
                    for (distance in write.ofDistance) {
                        val (start, end) = distance.time()
                        records += DistanceRecord.Builder(metadata(device, distance.id, write.distance), start, end, metres(distance.amount))
                            .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                    }
                }
                // The platform's calories are the small ones, a thousandth of a kilocalorie: the unit the watch sends
                if (kinds and HealthKinds.ENERGY != 0) {
                    for (energy in write.ofEnergy) {
                        val (start, end) = energy.time()
                        records += ActiveCaloriesBurnedRecord.Builder(metadata(device, energy.id, write.energy), start, end, Energy.fromCalories(energy.amount.toDouble()))
                            .setStartZoneOffset(zone.getOffset(start)).setEndZoneOffset(zone.getOffset(end)).build()
                    }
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
            // The platform's own checks on a record, beyond the plan's: nothing is written
            return Outcome.REFUSED
        }
        return insert(records)
    }

    /**
     * [kinds] of a workout into Health Connect, all of it or nothing: the session with its pauses, its sets and its
     * route, and beside it what Health Connect keeps in records of their own, by the same time – the heart rate, the
     * climb, the way of one that carries. Written again, it takes the place of what there was. The steps, their way
     * and the energy are in the quarters.
     */
    suspend fun write(workout: WorkoutWrite, kinds: Int, manufacturer: String?, model: String?): Outcome {
        val device = device(manufacturer, model)
        val zone = ZoneId.systemDefault().rules
        fun at(ms: Long): Instant = Instant.ofEpochMilli(workout.startMs + ms)
        fun metadata(id: String) = metadata(device, id, 0, Metadata.RECORDING_METHOD_ACTIVELY_RECORDED)
        val start = at(0)
        val end = Instant.ofEpochMilli(workout.endMs)
        val startOffset = zone.getOffset(start)
        val endOffset = zone.getOffset(end)
        val records = ArrayList<Record>()
        try {
            if (kinds and HealthKinds.WORKOUTS != 0) {
                records += ExerciseSessionRecord.Builder(metadata(workout.id), start, end, TYPES[workout.kind] ?: ExerciseSessionType.EXERCISE_SESSION_TYPE_OTHER_WORKOUT)
                    .setStartZoneOffset(startOffset).setEndZoneOffset(endOffset)
                    .setSegments(workout.parts.map { ExerciseSegment.Builder(at(it.from), at(it.until), if (it.pause) ExerciseSegmentType.EXERCISE_SEGMENT_TYPE_PAUSE else ExerciseSegmentType.EXERCISE_SEGMENT_TYPE_WEIGHTLIFTING).build() })
                    .apply {
                        // Health Connect knows no horses: what it was is said in words
                        if (workout.kind == RIDING) setTitle(context.getString(R.string.title_workout_riding))
                        if (kinds and HealthKinds.ROUTES != 0 && workout.route.isNotEmpty()) setRoute(ExerciseRoute(workout.route.map { place -> location(at(place.at), place) }))
                    }.build()
                if (workout.climbed > 0) {
                    records += ElevationGainedRecord.Builder(metadata(workout.climbId), start, end, metres(workout.climbed)).setStartZoneOffset(startOffset).setEndZoneOffset(endOffset).build()
                }
                if (workout.floors > 0) {
                    records += FloorsClimbedRecord.Builder(metadata(workout.floorsId), start, end, workout.floors.toDouble()).setStartZoneOffset(startOffset).setEndZoneOffset(endOffset).build()
                }
            }
            if (kinds and HealthKinds.STEPS != 0 && workout.distance > 0) {
                records += DistanceRecord.Builder(metadata(workout.distanceId), start, end, metres(workout.distance)).setStartZoneOffset(startOffset).setEndZoneOffset(endOffset).build()
            }
            if (kinds and HealthKinds.HEART != 0) {
                for ((quarter, readings) in workout.heart) {
                    val first = at(readings.first().first)
                    // A stretch of time has some length: the last reading's own second
                    val last = at(readings.last().first).plusSeconds(1)
                    records += HeartRateRecord.Builder(metadata(workout.heartId(quarter)), first, last, readings.map { (at, bpm) -> HeartRateRecord.HeartRateSample(bpm.toLong(), at(at)) })
                        .setStartZoneOffset(zone.getOffset(first)).setEndZoneOffset(zone.getOffset(last)).build()
                }
            }
        } catch (e: IllegalArgumentException) {
            return Outcome.REFUSED
        }
        return insert(records)
    }

    private fun location(at: Instant, place: WorkoutPlace): ExerciseRoute.Location = ExerciseRoute.Location.Builder(at, place.latitude, place.longitude)
        .setHorizontalAccuracy(Length.fromMeters(place.accuracy))
        .apply { place.altitude?.let { setAltitude(Length.fromMeters(it)) } }
        .build()

    private suspend fun insert(records: List<Record>): Outcome {
        val manager = manager ?: return Outcome.FAILED
        // Nothing of these is of a kind the app may write: they count as written, as far as it can
        if (records.isEmpty()) return Outcome.WRITTEN
        return try {
            suspendCancellableCoroutine { continuation -> manager.insertRecords(records, Runnable::run, continuation.asOutcomeReceiver()) }
            Outcome.WRITTEN
        } catch (e: HealthConnectException) {
            when (e.errorCode) {
                HealthConnectException.ERROR_SECURITY -> Outcome.NOT_PERMITTED
                HealthConnectException.ERROR_INVALID_ARGUMENT -> Outcome.REFUSED
                else -> Outcome.FAILED
            }
        } catch (e: SecurityException) {
            Outcome.NOT_PERMITTED
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Whatever else the system's service may answer with: all of it waits on the watch
            Log.i(TAG, "Health Connect: ${e.javaClass.simpleName}")
            Outcome.FAILED
        }
    }

    private fun device(manufacturer: String?, model: String?): Device = Device.Builder().setType(Device.DEVICE_TYPE_WATCH).apply {
        manufacturer?.let(::setManufacturer)
        model?.let(::setModel)
    }.build()

    private fun Counted.time(): Pair<Instant, Instant> = Instant.ofEpochMilli(startMs) to Instant.ofEpochMilli(endMs)

    private fun metres(millimetres: Long): Length = Length.fromMeters(millimetres / 1000.0)

    private fun metadata(device: Device, id: String, version: Long, method: Int = Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED): Metadata = Metadata.Builder()
        .setDevice(device)
        .setRecordingMethod(method)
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
            HealthKinds.WORKOUTS to listOf(HealthPermissions.WRITE_EXERCISE, HealthPermissions.WRITE_ELEVATION_GAINED, HealthPermissions.WRITE_FLOORS_CLIMBED),
            // Apart from the workouts: refused, they go without their routes
            HealthKinds.ROUTES to listOf(HealthPermissions.WRITE_EXERCISE_ROUTE),
        )

        private const val RIDING = "riding"

        /** The watch's kinds of workouts as Health Connect's; the others – riding, "other", one of a later watch – are its "other workout". */
        internal val TYPES: Map<String, Int> = mapOf(
            "walk" to ExerciseSessionType.EXERCISE_SESSION_TYPE_WALKING,
            "run" to ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING,
            "hike" to ExerciseSessionType.EXERCISE_SESSION_TYPE_HIKING,
            "bike" to ExerciseSessionType.EXERCISE_SESSION_TYPE_BIKING,
            HealthWrites.STRENGTH to ExerciseSessionType.EXERCISE_SESSION_TYPE_STRENGTH_TRAINING,
            "treadmill" to ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING_TREADMILL,
            "indoor_bike" to ExerciseSessionType.EXERCISE_SESSION_TYPE_BIKING_STATIONARY,
            "yoga" to ExerciseSessionType.EXERCISE_SESSION_TYPE_YOGA,
            "skating" to ExerciseSessionType.EXERCISE_SESSION_TYPE_SKATING,
            "ice_skating" to ExerciseSessionType.EXERCISE_SESSION_TYPE_ICE_SKATING,
            "skiing" to ExerciseSessionType.EXERCISE_SESSION_TYPE_SKIING,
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
