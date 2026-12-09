package io.github.nonock.eztravel.places

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class ExitLogTest {
    /** Never where the app keeps it: a test would replace the real one. */
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "last-exit.json") }

    private fun at(time: String) = Instant.parse("2026-11-03T${time}Z")

    private val started = LastExit(Exit(Place.HOME, at("06:48:00"), 20f), handled = at("06:50:30"), train = at("06:59:00"), why = null)
    private val skipped = LastExit(Exit(Place.WORK, at("16:02:00"), null), handled = at("16:05:00"), train = null, why = Why.IMPRECISE)

    @Test
    fun theLastExitIsKeptInPlaceOfTheOneBefore() {
        val log = ExitLog(file)
        assertNull(log.last())
        log.keep(started)
        // From the file: as once the app is started again.
        assertEquals(started, ExitLog(file).last())
        log.keep(skipped)
        assertEquals(skipped, ExitLog(file).last())
        // Nothing else is left behind.
        assertEquals(listOf(file), folder.root.listFiles()!!.toList())
    }

    @Test
    fun aFileThatCannotBeReadHoldsNoExitAndIsWrittenAnew() {
        for (broken in listOf(
            "",
            "not json",
            """{"place": "HOME", "at": 1}""",
            """{"place": "GYM", "at": 1, "handled": 2}""",
            """{"place": "HOME", "at": 1, "handled": 2, "why": "BORED"}""",
        )) {
            file.writeText(broken)
            assertNull(broken, ExitLog(file).last())
            ExitLog(file).keep(skipped)
            assertEquals(skipped, ExitLog(file).last())
        }
    }
}
