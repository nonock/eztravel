package io.github.nonock.eztravel.places

import io.github.nonock.eztravel.backend.Departures
import io.github.nonock.eztravel.backend.Status
import io.github.nonock.eztravel.notifications.PushMessage
import java.time.Duration
import java.time.Instant

/** A place only the phone knows: going out of it may be the start of its [way]. */
enum class Place(val way: Status.Direction) {
    HOME(Status.Direction.OUTBOUND),
    WORK(Status.Direction.INBOUND),
    ;

    companion object {
        /** How far from a place, in meters, the phone is out of it: the least Android advises. */
        const val RADIUS = 150f
    }
}

/** What an exit comes to: a trip to [Start], or [None] and why. */
sealed interface Outcome {
    data class Start(val leave: PushMessage.Leave) : Outcome

    data class None(val why: Why) : Outcome
}

/** Why an exit starts no trip, the first that holds in this order. */
enum class Why {
    /** A trip is under way already: nothing an exit starts replaces it. */
    UNDER_WAY,

    /** The position may be inside the place still, or its precision is unknown. */
    IMPRECISE,

    /** The position is too old to say where the phone is now. */
    OLD,

    /** The way of the place left is not the one watched then. */
    NOT_WATCHED,

    /** No train can be caught any longer, or none was read. */
    NO_TRAIN,

    /** The backend did not answer, or this build has none. */
    NO_ANSWER,
}

/**
 * The phone seen out of [place] by its position [at] that time, right to
 * within [accuracy] meters when known. Android looks only now and then, so
 * this may come minutes after the phone went out, and be told later still.
 */
data class Exit(val place: Place, val at: Instant, val accuracy: Float?) {
    /**
     * When the place was left, at the latest: less the time to be
     * [Place.RADIUS] away on foot, but not the time Android took to look,
     * which nothing tells. A train that could just be caught may be passed
     * over, so a trip under way is never replaced on this account: on time
     * for its train, the phone would seem too late for it.
     */
    private val left: Instant
        get() = at.minus(TO_BE_OUT)

    /**
     * The trip to start, told at [now], if its way is the one watched: for the
     * train picked, if it could surely be caught, the place left at [left] at
     * the latest, or else the next one that could; not for one gone by now. The usual train does not
     * come first: whoever leaves at its time is reminded of it already.
     *
     * None while a trip is [underWay], which nothing here may replace, nor from
     * a position that may be inside, or too old to say where the phone is now.
     */
    fun trip(status: Status, departures: Departures, underWay: Boolean, now: Instant): Outcome {
        val why = when {
            underWay -> Why.UNDER_WAY
            accuracy == null || accuracy > Place.RADIUS -> Why.IMPRECISE
            Duration.between(at, now) > RECENT -> Why.OLD
            status.watching != place.way || departures.direction != place.way -> Why.NOT_WATCHED
            else -> null
        }
        if (why != null) return Outcome.None(why)
        val leg = departures.reminded ?: return Outcome.None(Why.NO_TRAIN)
        val from = leg.from ?: return Outcome.None(Why.NO_TRAIN)
        val caught = leg.departures.orEmpty().filter { leg.catchable(it, left) && it.expected > now }
        val departure = caught.firstOrNull { it.picked } ?: caught.firstOrNull() ?: return Outcome.None(Why.NO_TRAIN)
        return Outcome.Start(
            PushMessage.Leave(
                PushMessage.Train(leg.line, departure.mission, departure.destination, from, departure.knownBy, departure.expected),
                leave = left,
                platform = departure.platform,
                live = !leg.timetable,
                until = departure.expected,
            ),
        )
    }

    private companion object {
        val TO_BE_OUT: Duration = Duration.ofMinutes(2)
        val RECENT: Duration = Duration.ofMinutes(10)
    }
}
