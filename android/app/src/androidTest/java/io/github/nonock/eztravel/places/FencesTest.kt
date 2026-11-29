package io.github.nonock.eztravel.places

import android.Manifest
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import io.github.nonock.eztravel.backend.Position
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Never with Google's own clients: the circles of a phone's real places would
 * be lost, or replaced by a test's.
 */
@RunWith(AndroidJUnit4::class)
class FencesTest {
    /** Never where the app keeps the places. */
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val home = Position(10.5, 20.25)
    private val work = Position(-1.0, -2.5)
    private val places by lazy { Places(File(folder.root, "places.json")) }

    private val access = Fences.access
    private val watch = Fences.watch
    private val here = Fences.here
    private val start = ExitJob.start
    private val lost = Fences.isLost(context)

    /** The places watched, each time they are set, and whether they can be. */
    private val watched = CopyOnWriteArrayList<Map<Place, Position>>()

    @Volatile
    private var works = true
    private val started = CopyOnWriteArrayList<Exit>()

    @Before
    fun fakes() {
        Fences.access = { Access.ALWAYS }
        Fences.watch = { _, all, done ->
            watched += all
            done(works)
        }
        ExitJob.start = { _, exit -> started += exit }
        Fences.setLost(context, false)
    }

    @After
    fun putBack() {
        context.getSystemService(JobScheduler::class.java).cancel(ExitJob.JOB)
        Fences.access = access
        Fences.watch = watch
        ExitJob.start = start
        Fences.setLost(context, lost)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(50)
        assertTrue(what, condition())
    }

    /** A client of Google's of which only [answers] are used: each takes the call's arguments. */
    private inline fun <reified T> fake(answers: Map<String, (Array<Any?>) -> Any?>): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answers.getValue(method.name)(args ?: emptyArray())
        } as T

    private fun circle(place: String) = Geofence.Builder()
        .setRequestId(place)
        .setCircularRegion(home.lat, home.lon, Place.RADIUS)
        .setExpirationDuration(Geofence.NEVER_EXPIRE)
        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_EXIT)
        .build()

    /** What Google's services send when the phone goes out of the circles of [places]. */
    private fun out(vararg places: String, transition: Int = Geofence.GEOFENCE_TRANSITION_EXIT, location: Location? = seen()): Intent {
        val circles = ArrayList(
            places.map { place ->
                val parcel = Parcel.obtain()
                (circle(place) as Parcelable).writeToParcel(parcel, 0)
                parcel.marshall().also { parcel.recycle() }
            },
        )
        return Fences.exits(context)
            .putExtra("com.google.android.location.intent.extra.transition", transition)
            .putExtra("com.google.android.location.intent.extra.geofence_list", circles)
            .putExtra("com.google.android.location.intent.extra.triggering_location", location)
    }

    private fun seen(accuracy: Float? = 20f) = Location("test").apply {
        latitude = home.lat
        longitude = home.lon
        time = Instant.parse("2026-11-03T06:48:00Z").toEpochMilli()
        accuracy?.let { this.accuracy = it }
    }

    private fun exit(intent: Intent) = GeofencingEvent.fromIntent(intent)?.let(Fences::exit)

    @Test
    fun theAppKeepsThePlacesOutOfAndroidsBackups() {
        // Only where: nothing is read nor written there.
        assertEquals(context.noBackupFilesDir, Places.of(context).file.parentFile)
    }

    @Test
    fun onlyGoingOutOfThePlacesSetIsWatchedFromNowOn() {
        val removed = CopyOnWriteArrayList<Any?>()
        val added = CopyOnWriteArrayList<Array<Any?>>()
        val results = CopyOnWriteArrayList<Boolean>()
        fun client(result: Task<Void>) = fake<GeofencingClient>(
            mapOf(
                "removeGeofences" to { args -> Tasks.forResult<Void>(null).also { removed += args[0] } },
                "addGeofences" to { args -> result.also { added += args } },
            ),
        )
        Fences.set(context, client(Tasks.forResult(null)), mapOf(Place.HOME to home)) { results += it }
        waitFor("set") { results.size == 1 }
        // Work, not set, is no longer watched.
        assertEquals(listOf(listOf("WORK")), removed)
        val (request, told) = added.single().let { it[0] as GeofencingRequest to it[1] as PendingIntent }
        val circle = request.geofences.single()
        assertEquals(listOf("HOME", home.lat, home.lon, 150f), listOf(circle.requestId, circle.latitude, circle.longitude, circle.radius))
        assertEquals(Geofence.GEOFENCE_TRANSITION_EXIT to Geofence.NEVER_EXPIRE, circle.transitionTypes to circle.expirationTime)
        // Set while already out, it tells nothing.
        assertEquals(0, request.initialTrigger)
        assertEquals(context.packageName, told.creatorPackage)

        // Both set: nothing to take away. Google's services may refuse, as with location off.
        Fences.set(context, client(Tasks.forException(IllegalStateException())), mapOf(Place.HOME to home, Place.WORK to work)) { results += it }
        waitFor("refused") { results.size == 2 }
        assertEquals(2, (added.last()[0] as GeofencingRequest).geofences.size)
        assertEquals(1, removed.size)

        // None set: none is left.
        Fences.set(context, client(Tasks.forResult(null)), emptyMap()) { results += it }
        assertEquals(listOf(true, false, true), results)
        assertEquals(listOf("HOME", "WORK"), removed.last())
        assertEquals(2, added.size)
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
    fun googlesServicesCanFillInWhatTheyTell() {
        lateinit var told: PendingIntent
        val client = fake<GeofencingClient>(
            mapOf(
                "removeGeofences" to { Tasks.forResult<Void>(null) },
                "addGeofences" to { args -> Tasks.forResult<Void>(null).also { told = args[1] as PendingIntent } },
            ),
        )
        Fences.set(context, client, mapOf(Place.HOME to home)) {}
        assertTrue(told.isBroadcast)
        assertFalse(told.isImmutable)
        // To the app's receiver by name, though: no other app can take it.
        assertEquals(PlacesReceiver::class.java.name, Fences.exits(context).component?.className)
    }

    @Test
    fun withoutLeaveToKnowAlwaysNoPlaceIsWatched() {
        places.set(Place.HOME, home)
        for (less in listOf(Access.NONE, Access.WHILE_SHOWN)) {
            Fences.access = { less }
            Fences.refresh(context, places)
        }
        Fences.access = { Access.ALWAYS }
        Fences.refresh(context, places)
        assertEquals(listOf(emptyMap(), emptyMap(), mapOf(Place.HOME to home)), watched)
    }

    @Test
    fun circlesLostAreSetAnewAtTheNextLaunchButNotOthers() {
        // Set anew on the way out, a circle would miss the exit.
        Fences.again(context)
        Fences.again(context, places)
        assertEquals(0, watched.size)
        // Refused: tried again until it works.
        works = false
        Fences.refresh(context, places)
        assertTrue(Fences.isLost(context))
        Fences.again(context, places)
        assertEquals(2, watched.size)
        works = true
        Fences.again(context, places)
        assertFalse(Fences.isLost(context))
        Fences.again(context, places)
        assertEquals(3, watched.size)
    }

    @Test
    fun anExitSaysWhichPlaceWhenAndHowSurely() {
        val at = Instant.parse("2026-11-03T06:48:00Z")
        assertEquals(Exit(Place.HOME, at, 20f), exit(out("HOME")))
        assertEquals(Exit(Place.WORK, at, null), exit(out("WORK", location = seen(accuracy = null))))
        // A place of another version first.
        assertEquals(Exit(Place.HOME, at, 20f), exit(out("GYM", "HOME")))
        assertNull(exit(out("GYM")))
        assertNull(exit(out("HOME", transition = Geofence.GEOFENCE_TRANSITION_ENTER)))
        // Without a position, nothing says when, nor without a circle, where from: no event at all, or an error.
        assertNull(exit(out("HOME", location = null)))
        val nowhere = out("HOME").apply { removeExtra("com.google.android.location.intent.extra.geofence_list") }
        assertNull(GeofencingEvent.fromIntent(nowhere))
        assertNull(exit(nowhere.putExtra("gms_error_code", GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE)))
    }

    @Test
    fun anExitIsHandedToAJobAsItWas() {
        for (exit in listOf(
            Exit(Place.HOME, Instant.parse("2026-11-03T06:48:00.123Z"), 20f),
            Exit(Place.WORK, Instant.parse("2026-11-03T17:05:00Z"), null),
        )) {
            assertEquals(exit, ExitJob.exit(ExitJob.job(context, exit).extras))
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
    fun theJobWaitsForANetworkTheAppMayUseAndNothingElse() {
        val job = ExitJob.job(context, Exit(Place.HOME, Instant.now(), 20f))
        @Suppress("DEPRECATION")
        assertEquals(JobInfo.NETWORK_TYPE_ANY, job.networkType)
        assertTrue(job.isExpedited)
    }

    @Test
    fun whatGooglesServicesTellReachesTheAppInTheBackground() {
        context.sendBroadcast(out("HOME"))
        waitFor("the exit is handled") { started.isNotEmpty() }
        assertEquals(listOf(Exit(Place.HOME, Instant.parse("2026-11-03T06:48:00Z"), 20f)), started)
        // Nothing in it, or not an exit: nothing to do.
        context.sendBroadcast(Fences.exits(context))
        context.sendBroadcast(out("HOME", transition = Geofence.GEOFENCE_TRANSITION_ENTER))
        // An error, as with location turned off: the circles are lost.
        assertFalse(Fences.isLost(context))
        context.sendBroadcast(Fences.exits(context).putExtra("gms_error_code", GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE))
        waitFor("the circles are known lost") { Fences.isLost(context) }
        assertEquals(1, started.size)
        assertEquals(0, watched.size)
    }

    @Test
    fun theCirclesAreSetAnewOnceThePhoneRestartsOrTheAppIsUpdated() {
        // As the system sends it: only it may send these, so without their action here.
        Fences.access = { Access.NONE }
        context.sendBroadcast(Intent(context, PlacesReceiver::class.java))
        waitFor("set anew") { watched.isNotEmpty() }
        assertEquals(listOf(emptyMap<Place, Position>()), watched)
        // Android tells the app of both, though it is not running.
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val told = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue(action, told.any { it.activityInfo.name == PlacesReceiver::class.java.name })
        }
    }

    @Test
    fun whatTheUserAllowsIsWhatAndroidSays() {
        val allowed = { permission: String -> context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED }
        val precise = allowed(Manifest.permission.ACCESS_FINE_LOCATION)
        // Not asked for before Android 10.
        val always = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertEquals(Access.of(precise, always, Build.VERSION.SDK_INT), access(context))
    }

    /** Not on an emulator without Google's services. */
    private fun assumeGooglesServices() = assumeTrue(
        "no Google services here",
        runCatching { context.packageManager.getPackageInfo("com.google.android.gms", 0) }.isSuccess,
    )

    /** Google's own services: they may refuse, but always answer. */
    @Test
    fun googlesOwnServicesAnswerWhereNoPlaceIsSet() {
        assumeGooglesServices()
        assumeTrue("this phone's own circles are left alone", Places.of(context).all().isEmpty())
        val results = CopyOnWriteArrayList<Boolean>()
        // No circle is set, and none of the phone's is there to be taken away.
        watch(context, emptyMap()) { results += it }
        waitFor("answered") { results.isNotEmpty() }
        assertEquals(listOf(true), results)
    }

    @Test
    fun googlesOwnServicesSayWhereThePhoneIsOrNothing() = runBlocking {
        assumeGooglesServices()
        val here = here(context)
        assertTrue(here == null || here.position.lat in -90.0..90.0 && here.position.lon in -180.0..180.0)
    }

    @Test
    fun thePositionAskedForSaysHowSureItIsOrIsNone() = runBlocking {
        fun client(answer: Task<Location>) = fake<FusedLocationProviderClient>(mapOf("getCurrentLocation" to { answer }))
        assertEquals(Fix(home, 20f), Fences.precise(client(Tasks.forResult(seen()))))
        assertEquals(Fix(home, null), Fences.precise(client(Tasks.forResult(seen(accuracy = null)))))
        // Not found, refused, or never an answer.
        assertNull(Fences.precise(client(Tasks.forResult(null))))
        assertNull(Fences.precise(client(Tasks.forException(SecurityException()))))
        assertNull(Fences.precise(client(TaskCompletionSource<Location>().task), timeoutMs = 50))
    }
}
