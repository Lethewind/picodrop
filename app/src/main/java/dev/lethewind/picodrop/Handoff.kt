package dev.lethewind.picodrop

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import dev.lethewind.picodrop.omnipack.OmniPack
import dev.lethewind.picodrop.omnipack.OmniReport
import dev.lethewind.picodrop.omnipack.OmniSettings
import dev.lethewind.picodrop.omnipack.OmniStatus
import dev.lethewind.picodrop.omnipack.isOmniPack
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

    /** [pack] is the finished check of a knowledge pack; packs are never handed over without one. */
    fun open(item: DropItem, file: File?, pack: OmniReport? = null): Handled {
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
            else -> when {
                file == null -> Handled("文件已失效，可以点“清理已完成”移除", false)
                item.isOmniPack && OmniSettings(context).enabled -> openPack(item, file, pack)
                else -> openDocument(item, file)
            }
        }
    }

    private fun play(video: BiliVideo): Handled {
        val link = Uri.Builder().scheme("bilispace").authority("play")
        video.bvid?.let { link.appendQueryParameter("bvid", it) }
        val uri = link.appendQueryParameter("url", video.url).build()
        val app = Partner.BILISPACE
        if (launchPreferred(packages(app), Intent(Intent.ACTION_VIEW, uri))) return Handled(null, true)
        val reason = if (installed(app)) "${app.label} 暂时打不开" else "未安装 ${app.label}"
        if (openBrowser(video.url)) return Handled("$reason，已用浏览器打开", true)
        copy(video.url)
        return Handled("$reason，浏览器也不可用，已复制链接", true)
    }

    private fun openBrowser(url: String) = launch(
        Intent(Intent.ACTION_VIEW, url.toUri().normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
    )

    private fun share(item: DropItem, file: File, mime: String): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, item.name)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            clipData = ClipData.newRawUri(item.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    // setData clears the file MIME for scheme matching but keeps ClipData, its read grant and extras.
    private fun readerLink(view: Intent, title: String, kind: String) = Intent(view).setData(
        Uri.Builder().scheme("omniread").authority("open")
            .appendQueryParameter("uri", view.data.toString())
            .appendQueryParameter("title", title)
            .appendQueryParameter("kind", kind)
            .build()
    )

    private fun openPack(item: DropItem, file: File, pack: OmniReport?): Handled {
        if (pack == null || pack.status == OmniStatus.UNREADABLE) return Handled("暂时无法校验知识包，请重试", false)
        val app = Partner.OMNIREAD
        if (pack.status == OmniStatus.REJECTED) {
            // Still the user's file: offer it as it arrived, to anything but OmniRead.
            return if (choose(share(item, file, item.mime), packages(app))) {
                Handled("知识包校验未通过（${pack.reason}），未交给 ${app.label}，可按普通文件打开", false)
            } else Handled("知识包校验未通过（${pack.reason}），没有可用的应用打开此文件", false)
        }
        val view = share(item, file, "application/zip")
            .putExtra(OmniPack.EXTRA_CONTRACT, OmniPack.CONTRACT)
            .putExtra(OmniPack.EXTRA_SHA256, item.sha256)
        val (capable, others) = packages(app).partition(::readsPacks)
        if (launchPreferred(capable, readerLink(view, item.name, "pdf"), view)) {
            return Handled(pack.reason?.let { "知识包部分降级：$it" }, true)
        }
        if (capable.isEmpty() && installed(app)) return Handled("请升级 ${app.label} 后再打开知识包", false)
        if (!choose(view, others)) return Handled("没有可用的应用打开此文件", false)
        return if (installed(app)) Handled("当前的 ${app.label} 不能接收此文件，请选择其他应用", false)
        else Handled("未安装 ${app.label}，请选择其他应用打开", false)
    }

    private fun readsPacks(target: String) = try {
        val info = context.packageManager.getApplicationInfo(target, PackageManager.GET_META_DATA)
        info.enabled && (info.metaData?.getInt(OmniPack.META_VERSION) ?: 0) >= OmniPack.CONTRACT
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** The system chooser, minus every activity of the [excluded] packages. */
    private fun choose(view: Intent, excluded: List<String>): Boolean {
        val hidden = excluded.flatMap { target ->
            context.packageManager.queryIntentActivities(Intent(view).setPackage(target), 0)
                .map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
        }
        val chooser = Intent.createChooser(view, "打开方式")
        if (hidden.isNotEmpty()) chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, hidden.toTypedArray())
        return launch(chooser)
    }

    private fun openDocument(item: DropItem, file: File): Handled {
        val format = item.readingFormat
        val view = share(item, file, format?.mime ?: item.videoType ?: item.mime)
        val app = item.partner
        val views = mutableListOf(view)
        if (format?.linkKind != null) views.add(0, readerLink(view, item.name, format.linkKind))
        if (app != null && launchPreferred(packages(app), *views.toTypedArray())) return Handled(null, true)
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

    private fun launchPreferred(targets: List<String>, vararg views: Intent): Boolean {
        for (target in targets) {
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
