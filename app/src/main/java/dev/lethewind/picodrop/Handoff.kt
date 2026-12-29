package dev.lethewind.picodrop

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File

/** A short tray notice when the action needs feedback, and whether the content reached its destination. */
internal data class Handled(val notice: String?, val done: Boolean)

internal class Handoff(private val context: Context) {
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)

    fun copy(text: String) {
        checkNotNull(clipboard).setPrimaryClip(ClipData.newPlainText("PicoDrop", text))
    }

    fun readText(): String? {
        val item = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
        return item.text?.toString() ?: item.uri?.toString()
    }

    fun open(item: DropItem, file: File?): Handled {
        item.biliVideo?.let { return play(it) }
        return when (item.kind) {
            Kind.TEXT -> {
                copy(requireNotNull(item.text))
                Handled("已复制", true)
            }
            Kind.URL -> {
                val link = requireNotNull(item.text)
                require(webLink(link))
                if (openBrowser(link)) Handled(null, true) else Handled("无法打开链接，请检查浏览器", false)
            }
            else -> if (file == null) Handled("文件已失效，可以点“清理已完成”移除", false) else openDocument(item, file)
        }
    }

    private fun play(video: BiliVideo): Handled {
        val link = Uri.Builder().scheme("bilispace").authority("play")
        video.bvid?.let { link.appendQueryParameter("bvid", it) }
        val uri = link.appendQueryParameter("url", video.url).build()
        val app = Partner.BILISPACE
        if (launchPreferred(app, Intent(Intent.ACTION_VIEW, uri))) return Handled(null, true)
        val reason = if (installed(app)) "${app.label} 暂时打不开" else "未安装 ${app.label}"
        if (openBrowser(video.url)) return Handled("$reason，已用浏览器打开", true)
        copy(video.url)
        return Handled("$reason，浏览器也不可用，已复制链接", true)
    }

    private fun openBrowser(url: String) = launch(
        Intent(Intent.ACTION_VIEW, url.toUri().normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
    )

    private fun openDocument(item: DropItem, file: File): Handled {
        val format = item.readingFormat
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, item.name)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, format?.mime ?: item.videoType ?: item.mime)
            clipData = ClipData.newRawUri(item.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val app = item.partner
        val views = mutableListOf(view)
        if (format?.linkKind != null) {
            val link = Uri.Builder().scheme("omniread").authority("open")
                .appendQueryParameter("uri", uri.toString())
                .appendQueryParameter("title", item.name)
                .appendQueryParameter("kind", format.linkKind)
                .build()
            // setData clears the file MIME for scheme matching but keeps ClipData and its read grant.
            views.add(0, Intent(view).setData(link))
        }
        if (app != null && launchPreferred(app, *views.toTypedArray())) return Handled(null, true)
        if (!launch(Intent.createChooser(view, "打开方式"))) return Handled("没有可用的应用打开此文件", false)
        // The chooser can still be dismissed, so a recommended file is not counted as opened.
        return when {
            app == null -> Handled(null, true)
            installed(app) -> Handled("当前的 ${app.label} 不能接收此文件，请选择其他应用", false)
            else -> Handled("未安装 ${app.label}，请选择其他应用打开", false)
        }
    }

    private fun packages(app: Partner) = listOf(app.packageName, "${app.packageName}.compat3d")

    private fun installed(app: Partner) = packages(app).any {
        try {
            context.packageManager.getApplicationInfo(it, 0).enabled
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun launchPreferred(app: Partner, vararg views: Intent): Boolean {
        for (target in packages(app)) {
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
