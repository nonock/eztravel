package io.github.nonock.eztravel.places

import io.github.nonock.eztravel.backend.Departures
import io.github.nonock.eztravel.backend.Departures.Departure
import io.github.nonock.eztravel.backend.Departures.Leg
import io.github.nonock.eztravel.backend.Departures.State
import io.github.nonock.eztravel.backend.Status
import io.github.nonock.eztravel.backend.Status.Direction
import io.github.nonock.eztravel.notifications.PushMessage
import io.github.nonock.eztravel.notifications.PushMessage.Line
import io.github.nonock.eztravel.notifications.PushMessage.Mode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

class ExitTest {
    private val l = Line("L", Mode.TRAIN)

    private fun at(time: String) = Instant.parse("2026-11-03T${time}Z")

    private fun train(time: String, journey: String, state: State = State.ON_TIME, picked: Boolean = false, usual: Boolean = false) =
        Departure(at(time), at(time), null, "PALO", "Gare Centrale", "2", state, journey, picked, usual)

    /** The ride of line L, twelve minutes from home to its platform. */
    private fun ride(vararg trains: Departure) =
        Leg(l, null, "Les Aubépines", "Gare Centrale", trains.toList(), Duration.ofMinutes(12))

    private fun morning(vararg legs: Leg) = Departures(Direction.OUTBOUND, legs.toList())

    private fun watching(way: Direction?) = Status(way, null, null, null, emptyList(), emptyList())

    private val trains = morning(ride(train("06:52:00", "a"), train("06:58:00", "b"), train("07:10:00", "c")))

    /** Seen out of home at 6:48, so gone since 6:46: in time for the 6:58. */
    private val out = Exit(Place.HOME, at("06:48:00"), accuracy = 20f)

    /** What the exit comes to, told at [now]. */
    private fun Exit.outcome(
        departures: Departures = trains,
        now: Instant = at("06:50:00"),
        status: Status = watching(Direction.OUTBOUND),
        underWay: Boolean = false,
    ) = trip(status, departures, underWay, now)

    /** The aimed time of the train the trip is for, if one starts. */
    private fun Exit.caught(
        departures: Departures = trains,
        now: Instant = at("06:50:00"),
        status: Status = watching(Direction.OUTBOUND),
        underWay: Boolean = false,
    ) = (outcome(departures, now, status, underWay) as? Outcome.Start)?.leave?.train?.aimed

    /** Why no trip starts, if none does. */
    private fun Exit.why(
        departures: Departures = trains,
        now: Instant = at("06:50:00"),
        status: Status = watching(Direction.OUTBOUND),
        underWay: Boolean = false,
    ) = (outcome(departures, now, status, underWay) as? Outcome.None)?.why

    @Test
    fun goingOutStartsTheTripForTheNextTrainThatCanBeCaughtSinceThen() {
        val late = train("06:58:00", "b").copy(expected = at("06:59:00"))
        val departures = morning(ride(train("06:52:00", "a"), late, train("07:10:00", "c")))
        // Told five minutes after: too late to leave then for the 6:58, which is nevertheless caught.
        assertEquals(
            Outcome.Start(
                PushMessage.Leave(
                    PushMessage.Train(l, "PALO", "Gare Centrale", "Les Aubépines", at("06:58:00"), at("06:59:00")),
                    leave = at("06:46:00"),
                    platform = "2",
                    live = true,
                    until = at("06:59:00"),
                ),
            ),
            out.trip(watching(Direction.OUTBOUND), departures, underWay = false, now = at("06:53:00")),
        )
    }

    @Test
    fun theTrainPickedComesFirstIfItCanBeCaughtButNotTheUsualOne() {
        val picked = { state: State -> morning(ride(train("06:58:00", "b"), train("07:10:00", "c", state, picked = true))) }
        assertEquals(at("07:10:00"), out.caught(picked(State.ON_TIME)))
        assertEquals(at("06:58:00"), out.caught(picked(State.CANCELLED)))
        // Picked, but gone out too late for it.
        val missed = morning(ride(train("06:52:00", "a", picked = true), train("06:58:00", "b")))
        assertEquals(at("06:58:00"), out.caught(missed))
        // Out at another time than usual: the usual train may be much later.
        val usual = morning(ride(train("06:58:00", "b"), train("07:10:00", "c", usual = true)))
        assertEquals(at("06:58:00"), out.caught(usual))
    }

    @Test
    fun cancelledTrainsAndThoseGoneByNowAreLeftOut() {
        val cancelled = morning(ride(train("06:58:00", "b", State.CANCELLED), train("07:10:00", "c")))
        assertEquals(at("07:10:00"), out.caught(cancelled))
        // Three minutes to the platform: the 6:52 could be caught, but the exit is told as it leaves.
        val near = morning(trains.legs[0].copy(reach = Duration.ofMinutes(3)))
        assertEquals(at("06:52:00"), out.caught(near, now = at("06:51:59")))
        assertEquals(at("06:58:00"), out.caught(near, now = at("06:52:00")))
    }

    @Test
    fun theTripStartsOnTheWayOfThePlaceLeftWhileItIsWatched() {
        assertEquals(at("06:58:00"), out.caught())
        assertEquals(Why.NOT_WATCHED, out.why(status = watching(null)))
        assertEquals(Why.NOT_WATCHED, out.why(status = watching(Direction.INBOUND)))
        // The window changed between the two reads.
        assertEquals(Why.NOT_WATCHED, out.why(trains.copy(direction = Direction.INBOUND)))
        // Out of work, on the way home.
        val work = out.copy(place = Place.WORK)
        assertEquals(Why.NOT_WATCHED, work.why())
        assertEquals(at("06:58:00"), work.caught(trains.copy(direction = Direction.INBOUND), status = watching(Direction.INBOUND)))
    }

    @Test
    fun aTripUnderWayIsLeftAlone() {
        assertEquals(Why.UNDER_WAY, out.why(underWay = true))
        // Whatever else would also keep the trip from starting.
        assertEquals(Why.UNDER_WAY, out.copy(accuracy = null).why(status = watching(null), underWay = true))
    }

    @Test
    fun aPositionThatMayBeInsideOrIsOldStartsNothing() {
        assertEquals(at("06:58:00"), out.copy(accuracy = Place.RADIUS).caught())
        assertEquals(Why.IMPRECISE, out.copy(accuracy = Place.RADIUS + 1).why())
        assertEquals(Why.IMPRECISE, out.copy(accuracy = null).why())
        // Long after, as when the phone had no network: where it is now is anyone's guess.
        assertEquals(at("07:10:00"), out.caught(now = at("06:58:00")))
        assertEquals(Why.OLD, out.why(now = at("06:58:01")))
        // Imprecise and old: the first is said.
        assertEquals(Why.IMPRECISE, out.copy(accuracy = null).why(now = at("06:58:01")))
        // Either one before the way: it is what the trial is to learn about.
        assertEquals(Why.OLD, out.why(now = at("06:58:01"), status = watching(null)))
    }

    @Test
    fun withNoTrainToCatchOrNoneReadNothingStarts() {
        assertEquals(Why.NO_TRAIN, out.why(morning(ride(train("06:52:00", "a")))))
        val leg = trains.legs[0]
        assertEquals(Why.NO_TRAIN, out.why(morning(leg.copy(departures = null))))
        assertEquals(Why.NO_TRAIN, out.why(morning(leg.copy(reach = null))))
        assertEquals(Why.NO_TRAIN, out.why(morning(leg.copy(from = null))))
    }

    @Test
    fun aRideWithoutLiveTimesOrWithoutATimetableStartsItTooAndSaysSo() {
        val scheduled = morning(trains.legs[0].copy(timetable = true))
        assertEquals(false, (out.outcome(scheduled) as Outcome.Start).leave.live)
        // A metro gives the expected times only.
        val metro = morning(ride(train("06:58:00", "m").copy(aimed = null, expected = at("06:58:30"))))
        assertEquals(at("06:58:30"), out.caught(metro))
    }
}
