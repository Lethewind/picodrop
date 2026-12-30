package dev.lethewind.picodrop

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.DragEvent
import android.widget.FrameLayout
import dev.lethewind.picodrop.omnipack.OmniReport
import dev.lethewind.picodrop.omnipack.isOmniPack
import dev.lethewind.picodrop.ui.DropTray
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

internal class DropWindow(context: Context) : FrameLayout(context), TrayActions {
    private val station = (context.applicationContext as DropApp).station
    private val handoff = Handoff(context)
    private val tray = DropTray(context, this)
    private var observation: Job? = null
    private var dragCopies: MutableList<Job>? = null
    /** Packs waiting for their check, so repeated taps launch once. */
    private val opening = ConcurrentHashMap.newKeySet<String>()

    init {
        addView(tray, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        station.attach()
        observation = CoroutineScope(Dispatchers.Main.immediate).launch {
            station.state.collect {
                tray.render(it)
                station.inspect(it.items)
            }
        }
    }

    override fun onDetachedFromWindow() {
        observation?.cancel()
        station.detach()
        super.onDetachedFromWindow()
    }

    override fun dispatchDragEvent(event: DragEvent): Boolean {
        if (event.action != DragEvent.ACTION_DROP) return super.dispatchDragEvent(event)
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
        val grant = activity?.requestDragAndDropPermissions(event)
        val pending = mutableListOf<Job>()
        dragCopies = pending
        try {
            return super.dispatchDragEvent(event)
        } finally {
            dragCopies = null
            if (grant != null) CoroutineScope(Dispatchers.Main).launch {
                pending.joinAll()
                grant.release()
            }
        }
    }

    override fun newCode() = station.pairing(requireNetwork = true) { newCode() }
    override fun revokeAll() = station.pairing { revokeAll() }
    override fun autoExpire(enabled: Boolean) = station.pairing { autoExpire(enabled) }

    override fun open(item: DropItem) {
        val pack = item.isOmniPack && station.state.value.omniPack
        if (pack && !opening.add(item.id)) return
        station.edit {
            val file = try {
                fileFor(item.id)
            } catch (failure: Exception) {
                opening.remove(item.id)
                throw failure
            }
            val sha = item.sha256
            if (!pack || file == null || sha == null) {
                post { handOver(item, file, null) }
                return@edit
            }
            val report = station.inspector.request(sha) { file }
            if (!report.isCompleted) station.notice("正在校验知识包…")
            // Waiting here would hold up every other tray action.
            CoroutineScope(Dispatchers.Main).launch {
                val result = report.await()
                // The card may have been cleared during the check, so look the file up again.
                station.edit {
                    val current = try {
                        fileFor(item.id)
                    } catch (failure: Exception) {
                        opening.remove(item.id)
                        throw failure
                    }
                    post { handOver(item, current, result) }
                }
            }
        }
    }

    private fun handOver(item: DropItem, file: File?, pack: OmniReport?) {
        opening.remove(item.id)
        try {
            val result = handoff.open(item, file, pack)
            result.notice?.let(station::notice)
            if (result.done) markDone(item)
        } catch (_: Exception) {
            station.notice("无法打开此内容，请检查可用应用")
        }
    }

    override fun copy(item: DropItem) {
        try {
            handoff.copy(item.text ?: item.name)
            station.notice("已复制")
            // Copying a file card only takes its name.
            if (item.text != null) markDone(item)
        } catch (_: RuntimeException) {
            station.notice("无法写入剪贴板")
        }
    }

    private fun markDone(item: DropItem) {
        if (item.lane == Lane.INBOX && !item.done) station.edit { markDone(item.id) }
    }

    override fun pin(item: DropItem) = station.edit { pin(item.id) }
    override fun clear() = station.edit("已清空未置顶内容") { clear() }
    override fun clearFinished(lane: Lane) = station.edit("已清理") { clearFinished(lane) }
    override fun sendBack(item: DropItem) = station.edit("已加入回传队列") { sendBack(item.id) }

    override fun sendText(text: String) {
        if (text.isBlank() || text.toByteArray().size > 65536) {
            station.notice("请输入 64 KiB 以内的文字")
            return
        }
        station.edit("已加入回传队列") { sendText(text) }
    }

    override fun sendClipboard() {
        val text = runCatching { handoff.readText() }.getOrNull()
        if (text.isNullOrBlank()) station.notice("剪贴板中没有文字") else sendText(text)
    }

    override fun pickFile() {
        context.startActivity(Intent(context, PickActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun omniPack(enabled: Boolean) = station.omniPack(enabled)

    override fun sendUri(uri: Uri) {
        val job = station.send(uri)
        dragCopies?.add(job)
    }
}
