package fr.neezer.mobile.bridge

import android.content.Context
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The swipes that change the title, on the table the web reads too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NzSwipeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val table = JSONObject(
        File(System.getProperty("nz.repoRoot"), "webapp/test/data/swipe-direction.json").readText(),
    )
    private fun car() = context.getSharedPreferences(NzSwipe.CAR_FILE, Context.MODE_PRIVATE)

    @Before
    fun fresh() {
        NzSwipe.forget()
        car().edit().clear().commit()
        context.getSharedPreferences("gestures", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun leftIsTheNextTitleUnlessInverted() {
        val rows = table.getJSONArray("swipes")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val left = row.getString("finger") == "left"
            assertEquals(
                row.toString(),
                row.getString("asks") == "next",
                NzSwipe.forward(left, row.getBoolean("inverted")),
            )
        }
    }

    /** Whatever the car's old switch held, the upgraded phone swipes naturally. */
    @Test
    fun theCarsOldSwitchIsDroppedAndEveryoneStartsNatural() {
        val rows = table.getJSONArray("carUpgrade")
        for (i in 0 until rows.length()) {
            fresh()
            val row = rows.getJSONObject(i)
            if (!row.isNull("carInvertSwipe")) {
                car().edit().putBoolean(NzSwipe.CAR_KEY, row.getBoolean("carInvertSwipe")).commit()
            }
            val inverted = NzSwipe.inverted(context)
            assertEquals(row.toString(), row.getBoolean("inverted"), inverted)
            assertEquals(row.toString(), row.getString("leftAfter") == "next", NzSwipe.forward(true, inverted))
            assertFalse(car().contains(NzSwipe.CAR_KEY))
        }
    }

    @Test
    fun theChoiceIsLiveAndSurvivesTheProcess() {
        assertFalse(NzSwipe.inverted(context))
        NzSwipe.setInverted(context, true)
        assertTrue(NzSwipe.changes.value)
        NzSwipe.forget()
        assertTrue(NzSwipe.inverted(context))
        assertTrue(NzSwipe.changes.value)
    }
}
