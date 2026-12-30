package dev.lethewind.picodrop

import android.net.Uri
import dev.lethewind.picodrop.omnipack.OmniReport
import java.io.File
import java.io.InputStream
import java.net.InetAddress

enum class Kind { TEXT, URL, CBZ, PDF, VIDEO, IMAGE, APK, FILE }
enum class Lane { INBOX, OUTBOX }

data class DropItem(
    val id: String,
    val kind: Kind,
    val name: String,
    val text: String? = null,
    val size: Long = 0,
    val mime: String = "text/plain",
    val sha256: String? = null,
    val lane: Lane = Lane.INBOX,
    val pinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** Opened, copied or sent back in the inbox; fully downloaded at least once in the outbox. */
    val done: Boolean = false,
    /** The stored bytes are gone, so the entry can only be removed. */
    val missing: Boolean = false
) {
    internal val finished get() = !pinned && (done || missing)
    internal val biliVideo by lazy {
        if (kind == Kind.TEXT || kind == Kind.URL) text?.let(BiliVideo::parse) else null
    }
}

data class Transfer(val id: String, val name: String, val bytes: Long, val total: Long, val lane: Lane)
data class Pairing(
    val code: String = "",
    val expiresAt: Long = 0,
    val pairedCount: Int = 0,
    val autoExpire: Boolean = true
)

/** Content that arrived again, and the entry that already holds it. */
data class Repeat(val id: String, val name: String, val lane: Lane, val at: Long = System.currentTimeMillis())

data class TrayState(
    val address: String = "",
    val pairing: Pairing = Pairing(),
    val items: List<DropItem> = emptyList(),
    val transfers: List<Transfer> = emptyList(),
    val status: String = "正在连接局域网",
    /** The knowledge pack switch, and finished checks keyed by item SHA-256. */
    val omniPack: Boolean = true,
    val packs: Map<String, OmniReport> = emptyMap(),
    val repeat: Repeat? = null
)

/** Main-thread callbacks. A new code must be requested after successful use. */
interface TrayActions {
    fun newCode()
    fun revokeAll()
    fun autoExpire(enabled: Boolean)
    fun open(item: DropItem)
    fun copy(item: DropItem)
    fun pin(item: DropItem)
    fun clear()
    fun clearFinished(lane: Lane)
    fun sendBack(item: DropItem)
    fun sendText(text: String)
    fun sendClipboard()
    fun pickFile()
    fun sendUri(uri: Uri)
    fun omniPack(enabled: Boolean) = Unit
}

/** Synchronous, invoked on an I/O thread. File ownership moves only on success. */
interface DropQueue {
    fun receiveText(kind: Kind, text: String): DropItem
    fun receiveFile(file: File, name: String, mime: String, sha256: String): DropItem
    fun outbox(): List<DropItem>
    fun openOutbox(id: String): InputStream?
    fun acknowledge(id: String): Boolean
    /** Every byte went out. The entry stays until it is acknowledged or cleared. */
    fun delivered(id: String) = Unit
    fun remaining(): Int = Int.MAX_VALUE
    /** A received file of this size, and with exactly this content when a digest is given. */
    fun findFile(size: Long, sha256: String? = null): DropItem? = null
    /** Any entry that is still in the tray. */
    fun find(id: String): DropItem? = null
}

interface Relay : AutoCloseable {
    fun start(address: InetAddress, port: Int): Int
    fun newCode()
    fun revokeAll()
    fun autoExpire(enabled: Boolean)
}
