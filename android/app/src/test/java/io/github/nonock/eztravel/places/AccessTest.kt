package io.github.nonock.eztravel.places

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessTest {
    @Test
    fun onlyThePrecisePositionCountsAndAndroid10AndLaterAskApartForAlways() {
        for (sdk in listOf(28, 29, 37)) {
            assertEquals(Access.NONE, Access.of(precise = false, always = false, sdk))
            assertEquals(Access.NONE, Access.of(precise = false, always = true, sdk))
            assertEquals(Access.ALWAYS, Access.of(precise = true, always = true, sdk))
        }
        // Until Android 9, leave to know is leave to always know.
        assertEquals(Access.ALWAYS, Access.of(precise = true, always = false, sdk = 28))
        assertEquals(Access.WHILE_SHOWN, Access.of(precise = true, always = false, sdk = 29))
        assertEquals(Access.WHILE_SHOWN, Access.of(precise = true, always = false, sdk = 37))
    }
}
