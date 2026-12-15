package dev.karooride

import android.view.KeyEvent
import androidx.compose.runtime.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The four buttons, pressed on the real activity. Bottom-right is the one with three jobs: released, it acts on the
 * page (the map zooms, an interval starts); held, it opens the ride menu; in the menu it chooses. One press must do
 * exactly one of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w240dp-h400dp-xhdpi")
class KeysTest {
    init { useTestSetup() }

    private val activity by lazy { Robolectric.buildActivity(MainActivity::class.java).setup().get() }
    @Suppress("UNCHECKED_CAST")
    private fun <T> state(name: String): T = (MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as State<T>).value
    private val IN = KeyEvent.KEYCODE_NAVIGATE_IN

    /** A press of [code]; [repeats] > 0 holds it: the first repeat carries the long-press flag, as the Karoo sends it after 250 ms. */
    private fun press(code: Int, repeats: Int = 0) {
        activity.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0))
        for (r in 1..repeats) activity.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, r, 0, 0, 0, if (r == 1) KeyEvent.FLAG_LONG_PRESS else 0))
        activity.onKeyUp(code, KeyEvent(0, 0, KeyEvent.ACTION_UP, code, 0))
    }
    private fun onTheMap() { press(KeyEvent.KEYCODE_NAVIGATE_NEXT); assertEquals(1, state<Int>("page")) }

    @Test fun releasedItZoomsHeldItOpensTheMenu() {
        onTheMap()
        val zoom = state<Int>("zoom")
        press(IN)
        assertEquals(zoom + 1, state<Int>("zoom"))
        press(IN, repeats = 12)
        assertTrue(state("menu"))
        assertEquals("the hold that opens the menu does not also zoom", zoom + 1, state<Int>("zoom"))
    }

    @Test fun choosingInThePickerDoesNotAlsoActOnThePage() {
        onTheMap()
        val zoom = state<Int>("zoom")
        press(IN, repeats = 2)                       // the ride menu, cursor on ROUTE
        press(IN)                                    // no route is on: the picker
        assertTrue(state("picker"))
        press(IN)                                    // chooses the row under the cursor; the menu goes
        assertFalse(state("menu")); assertFalse(state("picker"))
        assertEquals("the press that chose a route must not zoom the map under the menu", zoom, state<Int>("zoom"))
    }

    @Test fun aFirmPressThatChoosesDoesNotOpenTheMenuAgain() {
        onTheMap()
        press(IN, repeats = 2)
        press(IN)
        assertTrue(state("picker"))
        press(IN, repeats = 3)                       // held a little over 250 ms, as with gloves
        assertFalse("the press that chose and closed the menu opened it again", state("menu"))
    }

    @Test fun backLeavesThePickerThenTheMenu() {
        onTheMap()
        press(IN, repeats = 2); press(IN)
        press(KeyEvent.KEYCODE_BACK)
        assertFalse(state("picker")); assertTrue("back in the picker returns to the menu", state("menu"))
        press(KeyEvent.KEYCODE_BACK)
        assertFalse(state("menu"))
        assertFalse("north-up is not switched by the press that left the menu", state("northUp"))
    }
}
