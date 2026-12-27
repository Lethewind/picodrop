package dev.lethewind.picodrop

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Spatial flavor launch contract. Reads only package-manager data from the
 * merged manifest; the real spatial activity and application are never started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SpatialContractTest {

    private val context: Application
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun installedPackageAndMinSdkMatchSpatialFlavor() {
        assertEquals(SPATIAL_PACKAGE, context.packageName)

        val packageInfo = context.packageManager.getPackageInfo(SPATIAL_PACKAGE, 0)
        val applicationInfo = checkNotNull(packageInfo.applicationInfo) {
            "PackageInfo.applicationInfo must be present"
        }
        assertEquals(SPATIAL_MIN_SDK, applicationInfo.minSdkVersion)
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
    fun applicationUsesSharedPicoDropTheme() {
        val themeResId = context.applicationInfo.theme
        assertTrue(themeResId != 0)

        val declaredThemeId = context.resources.getIdentifier(
            "Theme.PicoDrop",
            "style",
            SPATIAL_PACKAGE
        )
        assertTrue("Theme.PicoDrop style must be present", declaredThemeId != 0)
        assertEquals(declaredThemeId, themeResId)
    }

    @Test
    fun spatialWindowContainerAndExperimentalMetadataAreDeclared() {
        val activityInfo = context.packageManager.getActivityInfo(
            ComponentName(context, MAIN_ACTIVITY_CLASS),
            PackageManager.GET_META_DATA
        )
        val activityMetaData = activityInfo.metaData
        assertNotNull(activityMetaData)
        assertEquals(
            "drop_window",
            activityMetaData!!.getString("pico.spatial.windowcontainer.id")
        )

        val applicationMetaData = context.packageManager
            .getApplicationInfo(SPATIAL_PACKAGE, PackageManager.GET_META_DATA)
            .metaData
        assertNotNull(applicationMetaData)
        assertTrue(
            applicationMetaData!!.containsKey("pico.spatial.use_experimental_api")
        )
        assertEquals(
            1,
            applicationMetaData.getInt("pico.spatial.use_experimental_api")
        )
    }

    private companion object {
        const val SPATIAL_PACKAGE = "dev.lethewind.picodrop"
        const val MAIN_ACTIVITY_CLASS = "dev.lethewind.picodrop.MainActivity"
        const val SPATIAL_MIN_SDK = 35
    }
}
