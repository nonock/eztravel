package io.github.nonock.eztravel.places

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import io.github.nonock.eztravel.backend.AppBackend
import io.github.nonock.eztravel.notifications.LiveTrip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException
import java.time.Instant

/** An exit's look at the trains, run by the system once the app may use a network: in the background, it has none. */
class ExitJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            try {
                start(applicationContext, exit(params.extras))
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** Stopped, when the network goes: run again once it is back, if the exit is still recent. */
    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return true
    }

    companion object {
        /** One at a time, the latest exit in place of one waiting; the watchdog's is another. */
        const val JOB = 2

        private const val PLACE = "place"
        private const val AT = "at"
        private const val ACCURACY = "accuracy"

        /** What an exit does; tests put a fake in its place. */
        @Volatile
        var start: suspend (Context, Exit) -> Unit = { context, exit -> trip(context, exit, Instant.now()) }

        /** Where the last exit is kept; tests put another file in its place. */
        @Volatile
        var log: (Context) -> ExitLog = ExitLog::of

        fun schedule(context: Context, exit: Exit) {
            context.getSystemService(JobScheduler::class.java).schedule(job(context, exit))
        }

        internal fun job(context: Context, exit: Exit): JobInfo =
            JobInfo.Builder(JOB, ComponentName(context, ExitJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExtras(
                    PersistableBundle().apply {
                        putString(PLACE, exit.place.name)
                        putLong(AT, exit.at.toEpochMilli())
                        exit.accuracy?.let { putDouble(ACCURACY, it.toDouble()) }
                    },
                )
                // Run at once, even while the phone sleeps.
                .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(true) }
                .build()

        internal fun exit(extras: PersistableBundle) = Exit(
            Place.valueOf(extras.getString(PLACE)!!),
            Instant.ofEpochMilli(extras.getLong(AT)),
            if (extras.containsKey(ACCURACY)) extras.getDouble(ACCURACY).toFloat() else null,
        )

        /**
         * Starts the trip of [exit] at [now], if there is one to start: see
         * [Exit.trip]. Nothing without an answer from the backend: the app,
         * once opened, says so. Then keeps what the exit came to.
         */
        internal suspend fun trip(context: Context, exit: Exit, now: Instant) {
            val backend = AppBackend.current
            val outcome = when {
                !backend.configured -> Outcome.None(Why.NO_ANSWER)
                LiveTrip.underWay(context, now) -> Outcome.None(Why.UNDER_WAY)
                else -> try {
                    val (status, departures) = backend.status() to backend.departures()
                    // Again: the reminder may have come while they were read.
                    exit.trip(status, departures, LiveTrip.underWay(context, now), now)
                } catch (_: IOException) {
                    Outcome.None(Why.NO_ANSWER)
                } catch (_: JSONException) {
                    Outcome.None(Why.NO_ANSWER)
                }
            }
            if (outcome is Outcome.Start) LiveTrip.leave(context, outcome.leave, now)
            try {
                log(context).keep(LastExit.of(exit, now, outcome))
            } catch (_: IOException) {
                // Only the Places page misses it.
            }
        }
    }
}
