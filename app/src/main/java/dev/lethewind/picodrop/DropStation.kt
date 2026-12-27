package dev.lethewind.picodrop

import android.app.Application
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.lethewind.picodrop.lan.LanRelay
import java.io.File
import java.net.BindException
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

open class DropApp : Application() {
    internal val station by lazy { DropStation(this) }
}

/** Windows share one queue and one LAN listener. Only a mounted tray accepts connections. */
internal class DropStation(private val app: Application) {
    private val mutable = MutableStateFlow(TrayState())
    val state = mutable.asStateFlow()
    private val main = Handler(Looper.getMainLooper())
    private val control = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val copying = Dispatchers.IO.limitedParallelism(2)
    private val queue = QueueStore(app) { items -> mutable.update { it.copy(items = items) } }
    private val importer = LocalImport(app.contentResolver, File(app.filesDir, "imports"), queue, ::progress)
    private val ready = control.async {
        queue.restore()
        importer.restore()
    }

    private var windows = 0
    private var watcher: Job? = null
    private var relay: Relay? = null
    private var address: InetAddress? = null

    fun attach() {
        windows++
        if (windows != 1) return
        watcher = control.launch {
            try {
                ready.await()
                val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
                manager.lanAddresses().collect { current ->
                    address = current
                    connect()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                mutable.update { it.copy(status = "无法启动，请检查网络与存储空间") }
            }
        }
    }

    fun detach() {
        windows--
        if (windows != 0) return
        watcher?.cancel()
        watcher = null
        control.launch {
            address = null
            disconnect()
        }
    }

    private fun disconnect() {
        val previous = relay
        relay = null
        previous?.close()
        mutable.update { it.copy(address = "", pairing = Pairing(), status = "请连接局域网") }
    }

    private fun connect() {
        disconnect()
        try {
            // A disconnected tray can still display saved authorizations and revoke them.
            val server = LanRelay(app, queue, { pairing ->
                mutable.update { it.copy(pairing = pairing) }
            }, ::progress)
            relay = server
            val local = address ?: return
            val port = try {
                server.start(local, 8765)
            } catch (_: BindException) {
                server.start(local, 0)
            }
            val url = "http://${local.hostAddress}:$port/"
            mutable.update { it.copy(address = url, status = "局域网已连接") }
        } catch (_: Exception) {
            disconnect()
            mutable.update { it.copy(status = "启动失败，请点击刷新配对码重试") }
        }
    }

    private fun progress(id: String, transfer: Transfer?) {
        mutable.update { current ->
            // Keep simultaneous transfers in place as their byte counters advance.
            val rows = current.transfers.toMutableList()
            val index = rows.indexOfFirst { it.id == id }
            when {
                transfer == null -> rows.removeAll { it.id == id }
                index == -1 -> rows.add(transfer)
                else -> rows[index] = transfer
            }
            current.copy(transfers = rows)
        }
    }

    fun pairing(requireNetwork: Boolean = false, action: Relay.() -> Unit) {
        control.launch {
            try {
                if (requireNetwork && address == null) {
                    notice("请连接局域网")
                    return@launch
                }
                if (relay == null) connect()
                relay?.action() ?: notice("无法更新配对设置")
            } catch (_: Exception) {
                notice("配对设置更新失败")
            }
        }
    }

    fun edit(success: String? = null, action: QueueStore.() -> Unit) {
        control.launch {
            try {
                ready.await()
                queue.action()
                if (success != null) notice(success)
            } catch (_: Exception) {
                notice("操作失败，请检查内容与剩余空间")
            }
        }
    }

    fun send(uri: Uri): Job = control.launch(copying) {
        try {
            ready.await()
            importer.send(uri)
            notice("已加入回传队列")
        } catch (_: Exception) {
            notice("文件读取失败，请检查访问权限与剩余空间")
        }
    }

    fun notice(text: String) {
        main.post { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
    }
}
