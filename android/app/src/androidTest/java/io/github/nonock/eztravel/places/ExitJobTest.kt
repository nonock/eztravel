package io.github.nonock.eztravel.places

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.nonock.eztravel.backend.AppBackend
import io.github.nonock.eztravel.backend.Departures
import io.github.nonock.eztravel.backend.FakeBackend
import io.github.nonock.eztravel.backend.Status
import io.github.nonock.eztravel.backend.Status.Direction
import io.github.nonock.eztravel.notifications.LiveTrip
import io.github.nonock.eztravel.notifications.PushMessage
import io.github.nonock.eztravel.notifications.PushMessage.Line
import io.github.nonock.eztravel.notifications.PushMessage.Mode
import io.github.nonock.eztravel.notifications.onTheWay
import io.github.nonock.eztravel.notifications.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

@RunWith(AndroidJUnit4::class)
class ExitJobTest {
    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val l = Line("L", Mode.TRAIN)

    /** Out of home two minutes ago, so gone four minutes ago. */
    private val out = Exit(Place.HOME, now.minus(Duration.ofMinutes(2)), 20f)
    private val departure = now.plus(Duration.ofMinutes(20))
    private val departures = Departures(
        Direction.OUTBOUND,
        listOf(
            Departures.Leg(
                l,
                null,
                "Les Aubépines",
                "Gare Centrale",
                listOf(Departures.Departure(departure, departure, null, "PALO", "Gare Centrale", "2", Departures.State.ON_TIME, "j1")),
                Duration.ofMinutes(12),
            ),
        ),
    )
    private val watching = Status(Direction.OUTBOUND, null, null, null, emptyList(), emptyList())

    /** The reminder of another train. */
    private val reminder = PushMessage.Leave(
        PushMessage.Train(l, "PILO", "Gare Centrale", "Les Aubépines", now.plus(Duration.ofMinutes(40))),
        leave = now.plus(Duration.ofMinutes(25)),
        platform = null,
        live = true,
        until = null,
    )

    private val backend = AppBackend.current
    private val start = ExitJob.start
    private val log = ExitJob.log

    /** Never the phone's own last exit, which the Places page shows. */
    private val kept = ExitLog(File(context.cacheDir, "exit-job-test.json"))

    @Before
    fun noTrip() {
        kept.file.delete()
        ExitJob.log = { kept }
        clear()
    }

    @After
    fun putBack() {
        jobs.cancel(ExitJob.JOB)
        AppBackend.current = backend
        ExitJob.start = start
        ExitJob.log = log
        kept.file.delete()
        clear()
    }

    private fun clear() {
        LiveTrip.end(context)
        manager.cancelAll()
        waitFor("no trip is left") { title() == null }
    }

    private fun title(): String? =
        manager.activeNotifications.singleOrNull { it.tag == LiveTrip.TAG }?.notification?.extras?.getString(Notification.EXTRA_TITLE)

    /** The system shows and takes away notifications, and runs jobs, a moment after asked. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue(what, condition())
    }

    private fun assertNoTrip() {
        SystemClock.sleep(500)
        assertNull(title())
    }

    @Test
    fun goingOutShowsTheTripOnTheWayToItsTrain() {
        AppBackend.current = FakeBackend(status = watching, departures = departures)
        // Through the system: the job, then the trip, as from the receiver.
        ExitJob.schedule(context, out)
        val train = PushMessage.Train(l, "PALO", "Gare Centrale", "Les Aubépines", departure, departure)
        val expected = PushMessage.Leave(train, out.at.minus(Duration.ofMinutes(2)), "2", live = true, until = departure)
        waitFor("the trip shows") { title() == expected.onTheWay(context.resources).title }
        assertTrue(LiveTrip.underWay(context, now))
        // Kept for the Places page, with the train's departure.
        waitFor("the exit is kept") { kept.last() != null }
        val last = kept.last()!!
        assertEquals(listOf(out, departure, null), listOf(last.exit, last.train, last.why))
        assertTrue(last.handled >= now)
    }

    @Test
    fun withATripUnderWayNothingIsEvenRead() = runBlocking {
        val backend = FakeBackend(status = watching, departures = departures)
        AppBackend.current = backend
        LiveTrip.leave(context, reminder, now)
        waitFor("the reminder shows") { title() != null }
        ExitJob.trip(context, out, now)
        assertEquals(0, backend.statusReads.get())
        // Its notification swiped away, the widget still has it.
        manager.cancelAll()
        waitFor("swiped away") { title() == null }
        ExitJob.trip(context, out, now)
        assertEquals(0, backend.statusReads.get())
        assertNoTrip()
        assertEquals(LastExit(out, now, null, Why.UNDER_WAY), kept.last())
    }

    @Test
    fun theReminderComingWhileTheTrainsAreReadStays() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val slow = FakeBackend(status = watching, departures = departures, statusGate = gate)
        AppBackend.current = slow
        val exit = async(Dispatchers.IO) { ExitJob.trip(context, out, now) }
        waitFor("the status is asked for") { slow.statusReads.get() == 1 }
        LiveTrip.leave(context, reminder, now)
        waitFor("the reminder shows") { title() != null }
        gate.complete(Unit)
        exit.await()
        SystemClock.sleep(500)
        assertEquals(1, slow.departuresReads.get())
        assertEquals(reminder.text(context.resources).title, title())
    }

    @Test
    fun theReminderReplacesATripStartedByAnExit() = runBlocking {
        AppBackend.current = FakeBackend(status = watching, departures = departures)
        ExitJob.trip(context, out, now)
        waitFor("the trip shows") { title() != null }
        // Gone out early, then the time to leave for the usual train: nothing silences its reminder.
        SystemClock.sleep(500)
        LiveTrip.leave(context, reminder, now)
        waitFor("the reminder shows") { title() == reminder.text(context.resources).title }
    }

    @Test
    fun anExitThatCannotBeKeptStillStartsItsTrip() = runBlocking {
        AppBackend.current = FakeBackend(status = watching, departures = departures)
        ExitJob.log = { ExitLog(File(context.cacheDir, "no-such-folder/last-exit.json")) }
        ExitJob.trip(context, out, now)
        waitFor("the trip shows") { title() != null }
    }

    @Test
    fun withNothingToStartOrNoAnswerNoTripStarts() = runBlocking {
        val whys = mutableListOf<Why?>()
        for (silent in listOf(
            FakeBackend(departures = departures),
            FakeBackend(failing = true),
            FakeBackend(garbled = true),
        )) {
            AppBackend.current = silent
            ExitJob.trip(context, out, now)
            whys += kept.last()?.why
        }
        // A build without a server reads nothing.
        val none = FakeBackend(configured = false, status = watching, departures = departures)
        AppBackend.current = none
        ExitJob.trip(context, out, now)
        whys += kept.last()?.why
        assertEquals(0, none.statusReads.get())
        assertNoTrip()
        assertEquals(listOf(Why.NOT_WATCHED, Why.NO_ANSWER, Why.NO_ANSWER, Why.NO_ANSWER), whys)
    }

    @Test
    fun anExitTheSystemStopsStartsNothing() {
        val gate = CompletableDeferred<Unit>()
        val slow = FakeBackend(status = watching, departures = departures, statusGate = gate)
        AppBackend.current = slow
        ExitJob.schedule(context, out)
        waitFor("the status is asked for") { slow.statusReads.get() == 1 }
        jobs.cancel(ExitJob.JOB)
        waitFor("its answer is no longer waited for") { slow.statusDropped.get() == 1 }
        gate.complete(Unit)
        assertNoTrip()
        // Not handled: nothing to tell of it.
        assertNull(kept.last())
    }

    @Test
    fun aTripIsUnderWayUntilItsTrainHasLeft() {
        val later = reminder.train.aimed
        assertEquals(false, LiveTrip.underWay(context, now))
        LiveTrip.leave(context, reminder, now)
        waitFor("the reminder shows") { title() != null }
        manager.cancelAll()
        waitFor("swiped away") { title() == null }
        assertEquals(listOf(true, true, false), listOf(now, later.minusSeconds(1), later).map { LiveTrip.underWay(context, it) })
    }
}
