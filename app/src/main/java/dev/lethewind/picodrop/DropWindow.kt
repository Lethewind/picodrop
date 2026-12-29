package dev.lethewind.picodrop

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.DragEvent
import android.widget.FrameLayout
import dev.lethewind.picodrop.ui.DropTray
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

    init {
        addView(tray, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        station.attach()
        observation = CoroutineScope(Dispatchers.Main.immediate).launch {
            station.state.collect(tray::render)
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
        station.edit {
            val file = fileFor(item.id)
            post {
                try {
                    val result = handoff.open(item, file)
                    result.notice?.let(station::notice)
                    if (result.done) markDone(item)
                } catch (_: Exception) {
                    station.notice("无法打开此内容，请检查可用应用")
                }
            }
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

    override fun sendUri(uri: Uri) {
        val job = station.send(uri)
        dragCopies?.add(job)
    }
}
