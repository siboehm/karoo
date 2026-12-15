package dev.karooride

import android.content.Context
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The beeper's direct path ([Beeper.writeHalBeep]) and the choice between the two paths. Nothing here reaches a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BeeperHalTest {
    init { useTestSetup() }

    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    /** The body after the interface token, as the vendor service's `createTypedArrayList(BeeperCommand.CREATOR)` reads it. */
    @Test fun parcelIsCountThenPresenceFrequencyDuration() {
        val p = Parcel.obtain()
        Beeper.writeHalBeep(p, arrayOf(3000 to 250, null to 80, 760 to 30))
        p.setDataPosition(0)
        p.enforceInterface(Beeper.HAL_DESCRIPTOR)
        val ints = List(10) { p.readInt() }
        assertEquals(listOf(3, 1, 3000, 250, 1, 0, 80, 1, 760, 30), ints)
        assertEquals(0, p.dataAvail())
        p.recycle()
    }

    /** A stand-in for the vendor's BeeperCommand: it writes itself as theirs does (frequency, then durationMs). */
    private class Command(val frequency: Int, val durationMs: Int) : android.os.Parcelable {
        override fun describeContents() = 0
        override fun writeToParcel(p: Parcel, flags: Int) { p.writeInt(frequency); p.writeInt(durationMs) }
    }

    /** Our hand-written bytes are the bytes Android's own `writeTypedList` makes, which is what their generated client sends. A rest is frequency 0. */
    @Test fun parcelBytesEqualAndroidsTypedList() {
        val ours = Parcel.obtain(); val theirs = Parcel.obtain()
        Beeper.writeHalBeep(ours, arrayOf(null to 5, 3000 to 250))
        theirs.writeInterfaceToken("io.hammerhead.hal.service.IPhoneROMController")
        theirs.writeTypedList(listOf(Command(0, 5), Command(3000, 250)))
        assertEquals(theirs.marshall().joinToString("") { "%02x".format(it) }, ours.marshall().joinToString("") { "%02x".format(it) })
        ours.recycle(); theirs.recycle()
    }

    @Test fun transactionIsFourteen() = assertEquals(14, Beeper.HAL_BEEP)

    @Test fun theHalPathIsTheDefaultAndTheSwitchPersists() {
        ctx.getSharedPreferences("ride", Context.MODE_PRIVATE).edit().clear().commit()
        Beeper.connect(ctx)
        assertEquals("hal", Beeper.via)
        // Nothing is bound in the test: the sound goes the other way, and the line says so.
        assertEquals("via=appstore(hal unbound) sent=false", Beeper.play(3000 to 250))
        Beeper.setVia(ctx, "appstore")
        assertEquals("appstore", ctx.getSharedPreferences("ride", Context.MODE_PRIVATE).getString("beeper", null))
        assertEquals("via=appstore sent=false", Beeper.play(3000 to 250))
        Beeper.connect(ctx); assertEquals("appstore", Beeper.via)
        Beeper.setVia(ctx, "nonsense"); assertEquals("hal", Beeper.via)
    }
}
