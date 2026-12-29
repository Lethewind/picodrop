package dev.lethewind.picodrop

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class HandoffTest {
    private val app = RuntimeEnvironment.getApplication()
    private val handoff = Handoff(app)
    private val provider = FileProvider()

    @Before fun attachProvider() {
        // Each Robolectric sandbox has its own filesDir under the same package authority.
        val info = app.packageManager.resolveContentProvider(
            "${app.packageName}.files", PackageManager.GET_META_DATA
        )
        provider.attachInfo(app, checkNotNull(info))
    }

    private fun register(target: String, scheme: String, host: String? = null, mime: String? = null) {
        val pm = shadowOf(app.packageManager)
        val component = ComponentName(target, "$target.Viewer")
        pm.addActivityIfNotPresent(component).exported = true
        pm.addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme(scheme)
            if (host != null) addDataAuthority(host, null)
            if (mime != null) addDataType(mime)
        })
    }

    private fun document(name: String): Pair<DropItem, File> {
        val file = File(app.filesDir, "items/$name")
        file.parentFile!!.mkdirs()
        file.writeText("document")
        return fileItem(name, "application/octet-stream", file.length(), "0".repeat(64), Lane.INBOX) to file
    }

    private fun assertReadGrant(intent: Intent, uri: Uri, name: String) {
        assertEquals("content", uri.scheme)
        assertEquals("${app.packageName}.files", uri.authority)
        assertEquals(name, uri.getQueryParameter("displayName"))
        assertEquals(1, intent.clipData!!.itemCount)
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val extraGrants = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        assertEquals(0, intent.flags and extraGrants)
        val descriptor = provider.openFile(uri, "r")
        assertEquals("document", ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() })
    }

    @Test fun copyAndPastePreserveUnicode() {
        val text = "接力\n第 2 页 🌊"
        handoff.open(message(Kind.TEXT, text, Lane.INBOX), null)
        assertEquals(text, handoff.readText())
    }

    @Test fun webAddressOpensInBrowser() {
        val link = "https://example.test/story?part=2"
        handoff.open(message(Kind.URL, link, Lane.INBOX), null)
        val launched = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(link, launched.dataString)
        assertTrue(launched.hasCategory(Intent.CATEGORY_BROWSABLE))
    }

    @Test fun providerIsPrivateAndOnlySharesTrayFiles() {
        val authority = "${app.packageName}.files"
        val providerInfo = checkNotNull(app.packageManager.resolveContentProvider(authority, 0))
        assertFalse(providerInfo.exported)
        assertTrue(providerInfo.grantUriPermissions)
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(app, authority, File(app.filesDir, "imports/book.pdf"))
        }
    }

    @Test fun readerDeepLinkRoundTripsNestedUriTitleAndKindWithOneReadGrant() {
        register(READER, "omniread", "open")
        register(READER, "content", mime = "*/*")
        register("$READER.compat3d", "omniread", "open")
        val names = mapOf("笔记 A+B & #1%.PDF" to "pdf", "上卷.cbz" to "comic", "下卷.Zip" to "comic")
        for ((name, kind) in names) {
            val (item, file) = document(name)
            assertNull(handoff.open(item, file).notice)
            val intent = shadowOf(app).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(READER, intent.`package`)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(intent.type)
            val link = intent.data!!
            assertEquals("omniread", link.scheme)
            assertEquals("open", link.host)
            assertEquals(kind, link.getQueryParameter("kind"))
            assertEquals(name, link.getQueryParameter("title"))
            assertReadGrant(intent, Uri.parse(link.getQueryParameter("uri")!!), name)
        }
    }

    @Test fun spatialMimeHandlerPrecedesCompatDeepLinkAndUsesCanonicalMime() {
        register(READER, "content", mime = "*/*")
        register("$READER.compat3d", "omniread", "open")
        val types = mapOf(
            "book.cbz" to "application/vnd.comicbook+zip",
            "paper.pdf" to "application/pdf",
            "old.zip" to "application/zip"
        )
        for ((name, mime) in types) {
            val (item, file) = document(name)
            assertNull(handoff.open(item.copy(mime = "application/octet-stream"), file).notice)
            val intent = shadowOf(app).nextStartedActivity
            assertEquals(READER, intent.`package`)
            assertEquals(mime, intent.type)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertReadGrant(intent, intent.data!!, name)
        }
    }

    @Test fun fallsThroughToCompatibleReader() {
        register(READER, "content", mime = "image/*")
        register("$READER.compat3d", "omniread", "open")
        val (book, pages) = document("pages.cbz")
        assertNull(handoff.open(book, pages).notice)
        assertEquals("$READER.compat3d", shadowOf(app).nextStartedActivity.`package`)
    }

    @Test fun namedMp4PrefersSpatialEvenWithGenericStoredMime() {
        register(WINDOW, "content", mime = "video/*")
        register("$WINDOW.compat3d", "content", mime = "video/*")
        val (video, clip) = document("窗景 A+B.MP4")
        assertNull(handoff.open(video.copy(mime = "application/octet-stream"), clip).notice)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(WINDOW, intent.`package`)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("video/mp4", intent.type)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertReadGrant(intent, intent.data!!, video.name)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun videoSkipsIncompatibleSpatialAndGrantsOnlyToCompat() {
        register(WINDOW, "content", mime = "image/*")
        register("$WINDOW.compat3d", "content", mime = "video/*")
        val (video, clip) = document("clip.mp4")
        assertNull(handoff.open(video, clip).notice)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("$WINDOW.compat3d", intent.`package`)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("video/mp4", intent.type)
        assertReadGrant(intent, intent.data!!, video.name)
    }

    @Test fun deniedSpatialVideoStillOpensCompatWithTheSameGrant() {
        register(WINDOW, "content", mime = "video/*")
        register("$WINDOW.compat3d", "content", mime = "video/*")
        val attempts = mutableListOf<Intent>()
        val restricted = Handoff(object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                attempts += intent
                if (intent.`package` == WINDOW) throw SecurityException()
            }
        })
        val (video, clip) = document("clip.webm")
        assertNull(restricted.open(video, clip).notice)
        assertEquals(listOf(WINDOW, "$WINDOW.compat3d"), attempts.map { it.`package` })
        for (intent in attempts) {
            assertEquals("video/webm", intent.type)
            assertReadGrant(intent, intent.data!!, video.name)
        }
    }

    @Test fun missingVideoReceiverUsesUnscopedReadOnlyChooser() {
        register("example.other", "content", mime = "video/*")
        val (video, clip) = document("clip.mp4")
        assertEquals(Handled("未安装 VibeWindow，请选择其他应用打开", false), handoff.open(video, clip))
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val view = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertNull(view.`package`)
        assertNull(view.component)
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals("video/mp4", view.type)
        assertReadGrant(view, view.data!!, video.name)
    }

    @Test fun chooserUsesReadOnlyContentUriAndOriginalName() {
        register("example.other", "omniread", "open")
        val (item, file) = document("课本.pdf")
        assertTrue(handoff.open(item, file).notice!!.contains("OmniRead"))
        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertTrue(chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        val intent = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/pdf", intent.type)
        assertNull(intent.`package`)
        assertReadGrant(intent, intent.data!!, item.name)
    }

    @Test fun sendsOnlyTheCanonicalBvidAndUrlToSpatialPlayer() {
        register(PLAYER, "bilispace", "play")
        register("$PLAYER.compat3d", "bilispace", "play")
        val text = "分享 b23.tv/abc123 也可以看 $BVID。"
        assertNull(handoff.open(message(Kind.TEXT, text, Lane.INBOX), null).notice)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(PLAYER, intent.`package`)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("bilispace://play?bvid=$BVID&url=https%3A%2F%2Fwww.bilibili.com%2Fvideo%2F$BVID", intent.dataString)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(intent.clipData)
    }

    @Test fun shortLinkUsesUrlAloneWhenOnlyCompatCanHandleIt() {
        register(PLAYER, "bilispace", "other")
        register("$PLAYER.compat3d", "bilispace", "play")
        val message = message(Kind.URL, "https://b23.tv/Ab3Yu?share=copy", Lane.INBOX)
        assertNull(handoff.open(message, null).notice)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("$PLAYER.compat3d", intent.`package`)
        assertEquals("bilispace://play?url=https%3A%2F%2Fb23.tv%2FAb3Yu", intent.dataString)
    }

    @Test fun missingPlayerOpensCanonicalBrowserUrlWithNotice() {
        register("example.other", "bilispace", "play")
        val url = "https://m.bilibili.com/video/$BVID?p=2"
        val notice = handoff.open(message(Kind.URL, url, Lane.INBOX), null).notice
        assertTrue(notice!!.contains("浏览器"))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://www.bilibili.com/video/$BVID", intent.dataString)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertNull(intent.`package`)
    }

    @Test fun deniedPlayerAndMissingBrowserCopyOnlyTheCanonicalLink() {
        register(PLAYER, "bilispace", "play")
        val attempts = mutableListOf<String?>()
        val restricted = Handoff(object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                attempts += intent.`package`
                if (intent.`package` == PLAYER) throw SecurityException()
                throw ActivityNotFoundException()
            }
        })
        val notice = restricted.open(message(Kind.TEXT, "分享 b23.tv/abc123！", Lane.INBOX), null).notice
        assertEquals(listOf(PLAYER, null), attempts)
        assertTrue(notice!!.contains("已复制"))
        assertEquals("https://b23.tv/abc123", handoff.readText())
    }

    @Test fun everyRecommendationFollowsTheContent() {
        fun named(name: String) = document(name).first.partner
        for (name in listOf("a.PDF", "a.cbz", "a.zip", "a.epub", "a.cbr", "a.CB7")) assertEquals(name, Partner.OMNIREAD, named(name))
        for (name in listOf("a.mp4", "a.MKV", "a.webm", "a.jpg", "a.png", "a.heic")) assertEquals(name, Partner.VIBEWINDOW, named(name))
        for (name in listOf("a.gif", "a.apk", "a.bin", "BV1aB2c3D4e5.txt")) assertNull(name, named(name))
        fun said(text: String) = message(if (webLink(text)) Kind.URL else Kind.TEXT, text, Lane.INBOX).partner
        for (text in listOf(BVID, "看 https://b23.tv/Ab3Yu", "https://www.bilibili.com/video/$BVID?p=2")) {
            assertEquals(text, Partner.BILISPACE, said(text))
        }
        // BiliSpace only plays videos, so other pages of the site stay with the browser.
        for (text in listOf("https://www.bilibili.com/", "https://example.test/video/$BVID", "普通文字")) assertNull(text, said(text))
    }

    @Test fun bookFormatsWithoutADeepLinkNeedAReaderThatAcceptsTheirMime() {
        register(READER, "omniread", "open")
        val (book, pages) = document("小说.epub")
        assertEquals("application/epub+zip", book.mime)
        assertEquals(Handled("当前的 OmniRead 不能接收此文件，请选择其他应用", false), handoff.open(book, pages))
        assertEquals(Intent.ACTION_CHOOSER, shadowOf(app).nextStartedActivity.action)
        register(READER, "content", mime = "application/epub+zip")
        assertEquals(Handled(null, true), handoff.open(book, pages))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(READER, intent.`package`)
        assertEquals("application/epub+zip", intent.type)
        assertReadGrant(intent, intent.data!!, book.name)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun photosReachVibeWindowOnlyWhenItAcceptsThem() {
        register(WINDOW, "content", mime = "video/*")
        val (photo, pixels) = document("湖面.png")
        assertEquals(Handled("当前的 VibeWindow 不能接收此文件，请选择其他应用", false), handoff.open(photo, pixels))
        assertEquals(Intent.ACTION_CHOOSER, shadowOf(app).nextStartedActivity.action)
        register("$WINDOW.compat3d", "content", mime = "image/*")
        assertEquals(Handled(null, true), handoff.open(photo, pixels))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("$WINDOW.compat3d", intent.`package`)
        assertEquals("image/png", intent.type)
        assertReadGrant(intent, intent.data!!, photo.name)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun aLostFileExplainsItselfWithoutLaunchingAnything() {
        val result = handoff.open(document("gone.pdf").first, null)
        assertTrue(result.notice!!.contains("已失效"))
        assertFalse(result.done)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private companion object {
        const val READER = "dev.lethewind.omniread"
        const val WINDOW = "dev.lethewind.vibewindow"
        const val PLAYER = "dev.lethewind.bilispace"
        const val BVID = "BV1aB2c3D4e5"
    }
}
