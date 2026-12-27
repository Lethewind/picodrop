package dev.lethewind.picodrop

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File

internal class Handoff(private val context: Context) {
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)

    fun copy(text: String) {
        checkNotNull(clipboard).setPrimaryClip(ClipData.newPlainText("PicoDrop", text))
    }

    fun readText(): String? {
        val item = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
        return item.text?.toString() ?: item.uri?.toString()
    }

    /** Returns a short tray notice when the action needs feedback. */
    fun open(item: DropItem, file: File?): String? {
        item.biliVideo?.let { return play(it) }
        return when (item.kind) {
            Kind.TEXT -> {
                copy(requireNotNull(item.text))
                "已复制"
            }
            Kind.URL -> {
                val link = requireNotNull(item.text)
                require(webLink(link))
                if (openBrowser(link)) null else "无法打开链接，请检查浏览器"
            }
            else -> openDocument(item, requireNotNull(file))
        }
    }

    private fun play(video: BiliVideo): String? {
        val link = Uri.Builder().scheme("bilispace").authority("play")
        video.bvid?.let { link.appendQueryParameter("bvid", it) }
        val uri = link.appendQueryParameter("url", video.url).build()
        if (launchPreferred("dev.lethewind.bilispace", Intent(Intent.ACTION_VIEW, uri))) return null
        if (openBrowser(video.url)) return "BiliSpace 暂不可用，已用浏览器打开"
        copy(video.url)
        return "BiliSpace 和浏览器暂不可用，已复制链接"
    }

    private fun openBrowser(url: String) = launch(
        Intent(Intent.ACTION_VIEW, url.toUri().normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
    )

    private fun openDocument(item: DropItem, file: File): String? {
        val format = item.readingFormat
        // Older tray records can carry a generic MIME even for a named MP4.
        val videoType = when (item.kind) {
            Kind.VIDEO, Kind.FILE -> videoMime(item.name.substringAfterLast('.', ""))
                ?: item.mime.takeIf { it.startsWith("video/") }
            else -> null
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, item.name)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, format?.mime ?: videoType ?: item.mime)
            clipData = ClipData.newRawUri(item.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (format != null) {
            val link = Uri.Builder().scheme("omniread").authority("open")
                .appendQueryParameter("uri", uri.toString())
                .appendQueryParameter("title", item.name)
                .appendQueryParameter("kind", format.linkKind)
                .build()
            // setData clears the file MIME for scheme matching but keeps ClipData and its read grant.
            if (launchPreferred("dev.lethewind.omniread", Intent(view).setData(link), view)) return null
        } else if (videoType != null && launchPreferred("dev.lethewind.vibewindow", view)) {
            return null
        }
        if (!launch(Intent.createChooser(view, "打开方式"))) return "没有可用的应用打开此文件"
        return if (format != null) "OmniRead 暂不可用，请选择其他应用打开" else null
    }

    private fun launchPreferred(preferred: String, vararg views: Intent): Boolean {
        for (target in listOf(preferred, "$preferred.compat3d")) {
            for (view in views) {
                val intent = Intent(view).setPackage(target)
                if (intent.resolveActivity(context.packageManager) != null && launch(intent)) return true
            }
        }
        return false
    }

    private fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        // A receiver may have disappeared between resolution and launch.
        false
    } catch (_: SecurityException) {
        false
    }
}
