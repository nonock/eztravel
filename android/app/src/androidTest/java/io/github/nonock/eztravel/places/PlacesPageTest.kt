package io.github.nonock.eztravel.places

import android.Manifest
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nonock.eztravel.R
import io.github.nonock.eztravel.ScreenTesting
import io.github.nonock.eztravel.backend.Position
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class PlacesPageTest : ScreenTesting() {
    /** Never where the app keeps the places, nor with Google's services, nor with the phone's permissions. */
    @get:Rule
    val folder = TemporaryFolder()

    private val here = Position(10.5, 20.25)
    private val places by lazy { Places(File(folder.root, "places.json")) }

    private val access = Fences.access
    private val watch = Fences.watch
    private val locate = Fences.here
    private val lost = Fences.isLost(context)

    private val watched = CopyOnWriteArrayList<Map<Place, Position>>()

    @Volatile
    private var allowed = Access.ALWAYS

    @Volatile
    private var works = true

    @Volatile
    private var found: suspend () -> Fix? = { Fix(here, 50f) }

    @Before
    fun fakes() {
        Fences.access = { allowed }
        Fences.watch = { _, all, done ->
            watched += all
            done(works)
        }
        Fences.here = { found() }
    }

    @After
    fun putBack() {
        Fences.access = access
        Fences.watch = watch
        Fences.here = locate
        Fences.setLost(context, lost)
    }

    /** Taps "I'm here" for [place]: the first is home's, the second work's. */
    private fun tapHere(place: Place) = compose.onAllNodesWithText(text(R.string.places_here))[place.ordinal].performClick()

    @Test
    fun aPlaceIsSetWhereThePhoneIsThenWatchedThenForgotten() {
        compose.setContent { PlacesPage(places = places) }
        compose.onAllNodesWithText(text(R.string.places_unset)).assertCountEquals(2)
        // Nothing set: nothing is said of what is watched.
        compose.onNodeWithText(text(R.string.places_watched)).assertDoesNotExist()
        tapHere(Place.WORK)
        waitFor(text(R.string.places_set))
        compose.onAllNodesWithText(text(R.string.places_unset)).assertCountEquals(1)
        compose.onNodeWithText(text(R.string.places_watched)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.places_always)).assertDoesNotExist()
        assertEquals(mapOf(Place.WORK to here), places.all())
        assertEquals(mapOf(Place.WORK to here), watched.last())
        compose.onNodeWithContentDescription(text(R.string.places_forget, text(R.string.places_home))).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.places_forget, text(R.string.places_work))).performClick()
        compose.onAllNodesWithText(text(R.string.places_unset)).assertCountEquals(2)
        assertEquals(emptyMap<Place, Position>(), places.all())
        assertEquals(emptyMap<Place, Position>(), watched.last())
    }

    @Test
    fun aPositionNotFoundOrNotSureEnoughSetsNothing() {
        compose.setContent { PlacesPage(places = places) }
        for (unsure in listOf(null, Fix(here, null), Fix(here, 50.5f))) {
            found = { unsure }
            tapHere(Place.HOME)
            waitFor(text(R.string.places_not_found))
            assertEquals(emptyMap<Place, Position>(), places.all())
            // Said no more once it works.
            found = { Fix(here, 10f) }
            tapHere(Place.HOME)
            waitFor(text(R.string.places_set))
            compose.onNodeWithText(text(R.string.places_not_found)).assertDoesNotExist()
            compose.onNodeWithContentDescription(text(R.string.places_forget, text(R.string.places_home))).performClick()
        }
    }

    @Test
    fun whileThePhoneLooksForWhereItIsNothingElseIsAsked() {
        val gate = CompletableDeferred<Fix?>()
        found = { gate.await() }
        compose.setContent { PlacesPage(places = places) }
        tapHere(Place.HOME)
        waitFor(text(R.string.places_locating))
        val buttons = compose.onAllNodesWithText(text(R.string.places_here))
        buttons[0].assertIsNotEnabled()
        buttons[1].assertIsNotEnabled()
        gate.complete(Fix(here, 10f))
        waitFor(text(R.string.places_set))
        compose.onNodeWithText(text(R.string.places_locating)).assertDoesNotExist()
        buttons[1].assertIsEnabled()
    }

    /** Takes what the page asks the user to allow, and answers once the test has [allowed] it or not. */
    private class Asked : ActivityResultRegistry(), ActivityResultRegistryOwner {
        val permissions = CopyOnWriteArrayList<List<String>>()
        private var code = 0

        override val activityResultRegistry = this

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            @Suppress("UNCHECKED_CAST")
            permissions += (input as Array<String>).toList()
            code = requestCode
        }

        fun answer() = dispatchResult(code, emptyMap<String, Boolean>())
    }

    @Test
    fun thePrecisePositionIsAskedForFirst() {
        allowed = Access.NONE
        val asked = Asked()
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides asked) { PlacesPage(places = places) }
        }
        tapHere(Place.WORK)
        compose.waitUntil { asked.permissions.size == 1 }
        // Android only gives the precise one along with the approximate one.
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), asked.permissions.single().toSet())
        // Refused, or approximate only.
        compose.runOnUiThread { asked.answer() }
        waitFor(text(R.string.places_not_allowed))
        assertEquals(emptyMap<Place, Position>(), places.all())
        // Allowed: the place asked for is set, without another tap.
        tapHere(Place.WORK)
        compose.waitUntil { asked.permissions.size == 2 }
        allowed = Access.WHILE_SHOWN
        compose.runOnUiThread { asked.answer() }
        waitFor(text(R.string.places_set))
        compose.onNodeWithText(text(R.string.places_not_allowed)).assertDoesNotExist()
        assertEquals(mapOf(Place.WORK to here), places.all())
        assertEquals(2, asked.permissions.size)
    }

    @Test
    fun withAPlaceSetButNotLeaveToAlwaysKnowARowOpensTheAppsSettings() {
        allowed = Access.WHILE_SHOWN
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val started = CopyOnWriteArrayList<Intent>()
        // Android's page is not opened in the test: the intent is kept.
        val settings = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                    started += intent
                    Instrumentation.ActivityResult(0, null)
                } else {
                    null
                }
        }
        // The page is resumed as the test says: as on coming back from Android's settings.
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        instrumentation.addMonitor(settings)
        try {
            compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            compose.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) { PlacesPage(places = places) }
            }
            // Nothing is asked for before there is a place to watch.
            compose.onNodeWithText(text(R.string.places_always)).assertDoesNotExist()
            tapHere(Place.HOME)
            waitFor(text(R.string.places_always))
            compose.onNodeWithText(text(R.string.places_watched)).assertDoesNotExist()
            assertEquals(emptyMap<Place, Position>(), watched.last())
            compose.onNodeWithText(text(R.string.places_always)).performClick()
            compose.waitUntil { started.isNotEmpty() }
            // For this app only.
            assertEquals(Uri.parse("package:${context.packageName}"), started.single().data)
            compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            allowed = Access.ALWAYS
            compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            waitFor(text(R.string.places_watched))
            compose.onNodeWithText(text(R.string.places_always)).assertDoesNotExist()
            assertEquals(mapOf(Place.HOME to here), watched.last())
        } finally {
            instrumentation.removeMonitor(settings)
        }
    }

    @Test
    fun placesThatCannotBeWatchedSaySo() {
        works = false
        places.set(Place.HOME, here)
        compose.setContent { PlacesPage(places = places) }
        waitFor(text(R.string.places_unwatched))
        compose.onNodeWithText(text(R.string.places_watched)).assertDoesNotExist()
    }

    @Test
    fun aPlaceThatCannotBeSavedSaysSo() {
        compose.setContent { PlacesPage(places = Places(File(folder.root, "missing/places.json"))) }
        tapHere(Place.HOME)
        waitFor(text(R.string.places_not_saved))
        compose.onAllNodesWithText(text(R.string.places_unset)).assertCountEquals(2)
    }
}
