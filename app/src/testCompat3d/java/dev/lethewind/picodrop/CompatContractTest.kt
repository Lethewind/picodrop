package dev.lethewind.picodrop

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import dev.lethewind.picodrop.ui.DropTray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class CompatContractTest {

    private val context: Application
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun installedPackageAndMinSdkMatchCompatFlavor() {
        assertEquals(COMPAT_PACKAGE, context.packageName)

        val packageInfo = context.packageManager.getPackageInfo(COMPAT_PACKAGE, 0)
        val applicationInfo = checkNotNull(packageInfo.applicationInfo) {
            "PackageInfo.applicationInfo must be present"
        }
        assertEquals(COMPAT_MIN_SDK, applicationInfo.minSdkVersion)
    }

    @Test
    fun mainActivityIsExportedLauncherEntry() {
        val component = ComponentName(context, MAIN_ACTIVITY_CLASS)
        val activityInfo = context.packageManager
            .getActivityInfo(component, PackageManager.GET_META_DATA)

        assertTrue(activityInfo.exported)

        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = context.packageManager.queryIntentActivities(launcherIntent, 0)
        assertTrue(resolved.any { it.activityInfo.name == MAIN_ACTIVITY_CLASS })
    }

    @Test
    fun mainActivityExtendsComponentActivityWithoutStartingUi() {
        val activityClass = Class.forName(MAIN_ACTIVITY_CLASS)
        assertTrue(ComponentActivity::class.java.isAssignableFrom(activityClass))
    }

    @Test
    fun launcherMountsTheSharedTrayOnTheMinimumSdk() {
        assertTrue(context is DropApp)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val content = controller.get().findViewById<ViewGroup>(android.R.id.content)
            val window = checkNotNull(content).getChildAt(0) as DropWindow
            assertTrue(window.isAttachedToWindow)
            assertTrue(window.getChildAt(0) is DropTray)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private companion object {
        const val COMPAT_PACKAGE = "dev.lethewind.picodrop.compat3d"
        const val MAIN_ACTIVITY_CLASS = "dev.lethewind.picodrop.MainActivity"
        const val COMPAT_MIN_SDK = 32
    }
}
