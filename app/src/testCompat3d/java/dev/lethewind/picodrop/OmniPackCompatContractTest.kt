package dev.lethewind.picodrop

import android.app.Application
import dev.lethewind.picodrop.omnipack.Device
import dev.lethewind.picodrop.omnipack.OmniPack
import dev.lethewind.picodrop.omnipack.OmniReport
import dev.lethewind.picodrop.omnipack.Packs
import dev.lethewind.picodrop.omnipack.READER
import dev.lethewind.picodrop.omnipack.sha256
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [32])
class OmniPackCompatContractTest {
    @Test fun compatFlavorChecksAndHandsOverAPackOnItsMinimumSdk() {
        val app = RuntimeEnvironment.getApplication()
        Device(app).installReader("$READER.compat3d")
        val file = Packs.sample(File(app.filesDir, "items/paper.omnipack"))
        val item = fileItem("paper.omnipack", "", file.length(), sha256(file), Lane.INBOX)
        val report = OmniReport.of(OmniPack.read(file))
        assertEquals(Handled(null, true), Handoff(app).open(item, file, report))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("$READER.compat3d", intent.`package`)
        assertEquals("${app.packageName}.files", intent.clipData!!.getItemAt(0).uri.authority)
        assertEquals(item.sha256, intent.getStringExtra(OmniPack.EXTRA_SHA256))
        assertNull(shadowOf(app).nextStartedActivity)
    }
}
