package app.contained

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TroubleTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun closed(reason: Int) = shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(
        ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder().setProcessName(context.packageName).setPid(1).setReason(reason).setTimestamp(System.currentTimeMillis() + 1_000).build())

    @Test fun saysWhichStepFailedAndWhy() {
        val trouble = Trouble(context)
        trouble.step(Trouble.VIDEO, "Getting ready to film")
        val report = trouble.failed(Trouble.VIDEO, IOException("Failed to load from EpContext model. Error code: 1002"))
        assertTrue(report.summary, "Getting ready to film" in report.summary && "AI chip" in report.summary)
        assertTrue(report.details, "1002" in report.details)
        assertNull(trouble.leftover())
    }

    @Test fun noticesThatThePhoneClosedTheApp() {
        Trouble(context).step(Trouble.VIDEO, "Filming, step 1 of 8")
        closed(ApplicationExitInfo.REASON_LOW_MEMORY)
        val later = Trouble(context)
        assertFalse(later.careful)
        assertTrue("ran out of memory" in later.leftover()!!.summary)
        assertTrue(later.careful)
        assertNull(later.leftover())
    }

    @Test fun closingTheAppIsNoTrouble() {
        Trouble(context).step(Trouble.PICTURE, "Painting")
        closed(ApplicationExitInfo.REASON_USER_REQUESTED)
        assertNull(Trouble(context).leftover())
    }
}
