package io.github.nonock.eztravel.places

import io.github.nonock.eztravel.backend.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PlacesTest {
    /** Never where the app keeps them: a test would forget the real ones. */
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "places.json") }
    private val home = Position(10.5, 20.25)
    private val work = Position(-1.0, -2.5)

    @Test
    fun eachPlaceIsKeptReplacedAndForgottenByItself() {
        val places = Places(file)
        assertEquals(emptyMap<Place, Position>(), places.all())
        places.set(Place.HOME, home)
        places.set(Place.WORK, work)
        // From the file: as once the app is started again.
        assertEquals(mapOf(Place.HOME to home, Place.WORK to work), Places(file).all())
        places.set(Place.HOME, work)
        assertEquals(mapOf(Place.HOME to work, Place.WORK to work), Places(file).all())
        places.set(Place.HOME, null)
        assertEquals(mapOf(Place.WORK to work), Places(file).all())
        places.set(Place.WORK, null)
        assertEquals(emptyMap<Place, Position>(), Places(file).all())
        // Nothing else is left behind.
        assertEquals(listOf(file), folder.root.listFiles()!!.toList())
    }

    @Test
    fun aFileThatCannotBeReadHoldsNoPlaceAndIsWrittenAnew() {
        for (broken in listOf("", "not json", """{"HOME": {"lat": 1.0}}""", """{"HOME": {"lat": "north", "lon": 2.0}}""")) {
            file.writeText(broken)
            assertEquals(broken, emptyMap<Place, Position>(), Places(file).all())
            Places(file).set(Place.WORK, work)
            assertEquals(mapOf(Place.WORK to work), Places(file).all())
        }
        // A place this version does not know is left out.
        file.writeText("""{"GYM": {"lat": 1.0, "lon": 2.0}, "HOME": {"lat": 10.5, "lon": 20.25}}""")
        assertEquals(mapOf(Place.HOME to home), Places(file).all())
    }

    @Test
    fun aPlaceThatCannotBeSavedIsAnError() {
        val places = Places(File(folder.root, "missing/places.json"))
        assertThrows(IOException::class.java) { places.set(Place.HOME, home) }
        assertEquals(emptyMap<Place, Position>(), places.all())
    }
}
