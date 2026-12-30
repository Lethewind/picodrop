package dev.lethewind.picodrop.lan

import android.content.Context
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.DropQueue
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Pairing
import dev.lethewind.picodrop.QUEUE_CAPACITY
import dev.lethewind.picodrop.Relay
import dev.lethewind.picodrop.Transfer
import dev.lethewind.picodrop.webLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class LanRelay internal constructor(
    context: Context,
    private val queue: DropQueue,
    onPairing: (Pairing) -> Unit,
    private val onProgress: (String, Transfer?) -> Unit,
    private val now: () -> Long,
    private val onRepeat: (DropItem) -> Unit = {}
) : Relay {
    constructor(
        context: Context,
        queue: DropQueue,
        onPairing: (Pairing) -> Unit,
        onProgress: (String, Transfer?) -> Unit
    ) : this(context, queue, onPairing, onProgress, System::currentTimeMillis)

    private val assets = context.assets
    private val pairings = Pairings(context, now(), onPairing)
    private val uploads = Uploads(File(context.filesDir, "staging"), queue, now, onProgress, ::received)
    private val downloads = ConcurrentHashMap.newKeySet<String>()
    /** What each paired device delivered lately. Kept in memory, and dropped with its access. */
    private val receipts = mutableMapOf<String, ArrayDeque<Receipt>>()
    private val server = HttpServer(::handle, ::expire)
    private var started = false
    private var closed = false

    @Synchronized
    override fun start(address: InetAddress, port: Int): Int {
        check(!started && !closed)
        val bound = server.start(address, port)
        started = true
        try {
            uploads.prepare()
            newCode()
            return bound
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    @Synchronized
    override fun newCode() {
        if (!started || closed) return
        expire()
        pairings.newCode(now())
    }

    @Synchronized
    override fun revokeAll() {
        if (closed) return
        uploads.expire(now()) { false }
        pairings.revokeAll()
        receipts.clear()
    }

    @Synchronized
    override fun autoExpire(enabled: Boolean) {
        if (!closed) pairings.autoExpire(enabled)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            uploads.expire(now()) { false }
        } finally {
            server.close()
        }
    }

    @Synchronized
    private fun expire() {
        if (closed) return
        val time = now()
        pairings.expire(time)
        receipts.keys.retainAll(pairings::active)
        uploads.expire(time, pairings::active)
    }

    private fun received(owner: String, item: DropItem, repeated: Boolean) {
        remember(owner, item)
        if (repeated) onRepeat(item)
    }

    @Synchronized
    private fun remember(owner: String, item: DropItem) {
        if (closed || !pairings.active(owner)) return
        val list = receipts.getOrPut(owner) { ArrayDeque() }
        list.removeAll { it.id == item.id }
        list.addFirst(Receipt(item.id, item.kind, item.name, item.size, now()))
        while (list.size > RECEIPTS) list.removeLast()
    }

    /** Tray room, and the fate of this device's own deliveries. Nothing about anybody else's. */
    private fun status(owner: String): JSONObject {
        val recent = synchronized(this) {
            checkAccess(owner)
            receipts[owner].orEmpty().toList()
        }
        val list = JSONArray()
        for (receipt in recent) {
            val item = queue.find(receipt.id)
            val state = when {
                item == null -> "removed"
                item.missing -> "missing"
                item.done -> "done"
                else -> "waiting"
            }
            list.put(JSONObject().put("id", receipt.id).put("kind", receipt.kind.name.lowercase())
                .put("name", receipt.name).put("size", receipt.size).put("receivedAt", receipt.at).put("state", state))
        }
        return JSONObject().put("capacity", QUEUE_CAPACITY).put("remaining", queue.remaining().coerceIn(0, QUEUE_CAPACITY))
            .put("receipts", list)
    }

    /** Lets a sender skip a large file the tray already holds. A size alone only earns a hint. */
    private fun lookUp(owner: String, metadata: JSONObject): JSONObject {
        val size = metadata.opt("size")
        if ((size !is Int && size !is Long) || (size as Number).toLong() <= 0) fail(400, "Invalid file size")
        val digest = if (metadata.isNull("sha256")) null else metadata.string("sha256")
        if (digest != null && !DIGEST.matches(digest)) fail(400, "Invalid digest")
        checkAccess(owner)
        val item = queue.findFile(size.toLong(), digest)
        val reply = JSONObject().put("found", item != null)
        if (item == null || digest == null) return reply
        received(owner, item, true)
        return reply.put("id", item.id).put("name", item.name)
    }

    @Synchronized
    private fun pair(code: String): JSONObject {
        if (closed) fail(503, "Relay closed")
        expire()
        return pairings.pair(code, now())
    }

    @Synchronized
    private fun authenticate(request: Request): String {
        if (closed) fail(503, "Relay closed")
        expire()
        return pairings.authenticate(request.authorization)
    }

    @Synchronized
    private fun checkAccess(owner: String) {
        if (closed || !pairings.active(owner)) fail(401, "Unauthorized")
    }

    private fun handle(request: Request, response: Response) {
        val target = request.target
        if (request.method == "GET") {
            when (target) {
                "/" -> return asset(response, "index.html", "text/html")
                "/app.js" -> return asset(response, "app.js", "application/javascript")
                "/style.css" -> return asset(response, "style.css", "text/css")
                "/v1/info" -> return response.json(JSONObject().put("mode", "headset"))
            }
        }
        if (target == "/v1/pair" && request.method == "POST") {
            if (request.expectContinue) response.sendContinue()
            return response.json(pair(request.json().string("code")))
        }
        if (!target.startsWith("/v1/")) fail(404, "Unknown path")
        val owner = authenticate(request)
        if (request.expectContinue) response.sendContinue()
        when {
            target == "/v1/messages" && request.method == "POST" ->
                response.json(receiveMessage(owner, request.json()))
            target == "/v1/uploads" && request.method == "POST" -> {
                val metadata = request.json()
                val result = synchronized(this) {
                    checkAccess(owner)
                    uploads.create(owner, metadata)
                }
                try {
                    response.json(result)
                } catch (error: IOException) {
                    uploads.abandon(result.getString("id"))
                    throw error
                }
            }
            target == "/v1/duplicates" && request.method == "POST" -> response.json(lookUp(owner, request.json()))
            target == "/v1/status" && request.method == "GET" -> response.json(status(owner))
            target.startsWith("/v1/uploads/") -> response.json(uploads.handle(owner, request))
            target == "/v1/outbox" && request.method == "GET" -> {
                val items = JSONArray()
                for (item in queue.outbox()) if (!item.missing) items.put(item.metadata())
                response.json(JSONObject().put("items", items))
            }
            target.startsWith("/v1/outbox/") -> outbox(owner, request, response)
            else -> fail(404, "Unknown path")
        }
    }

    private fun asset(response: Response, name: String, type: String) {
        val asset = try {
            assets.open(name)
        } catch (_: FileNotFoundException) {
            fail(404, "Asset missing")
        }
        asset.use { response.stream(it, "$type; charset=utf-8", it.available().toLong()) {} }
    }

    private fun receiveMessage(owner: String, metadata: JSONObject): JSONObject {
        val text = metadata.string("text")
        if (text.isBlank() || text.toByteArray().size > 65_536) fail(400, "Invalid text")
        val kind = when (metadata.string("kind")) {
            "text" -> Kind.TEXT
            "url" -> {
                if (!webLink(text)) fail(400, "Invalid URL")
                Kind.URL
            }
            else -> fail(400, "Invalid message kind")
        }
        checkAccess(owner)
        if (queue.remaining() <= 0) fail(507, "Tray full")
        val item = queue.receiveText(kind, text)
        remember(owner, item)
        return JSONObject().put("id", item.id)
    }

    private fun DropItem.metadata() = JSONObject()
        .put("id", id).put("kind", kind.name.lowercase()).put("name", name)
        .put("text", if (sha256 == null) text else null)
        .put("size", size).put("mime", mime).put("sha256", sha256).put("createdAt", createdAt)

    private fun outbox(owner: String, request: Request, response: Response) {
        val id = request.target.removePrefix("/v1/outbox/")
        if (id == "." || id == ".." || !ID.matches(id)) fail(404, "Unknown item")
        if (request.method == "DELETE") {
            if (!queue.acknowledge(id)) fail(404, "Item missing")
            return response.json(JSONObject().put("ok", true))
        }
        if (request.method != "GET") fail(405, "Method not allowed")
        val item = queue.outbox().firstOrNull { it.id == id && it.sha256 != null }
            ?: fail(404, "File missing")
        if (!downloads.add(id)) fail(409, "Download busy")
        try {
            val input = queue.openOutbox(id) ?: fail(404, "File missing")
            input.use {
                val transfer = Transfer(id, item.name, 0, item.size, Lane.OUTBOX)
                onProgress(id, transfer)
                response.stream(it, BINARY, item.size, item.name) { bytes ->
                    checkAccess(owner)
                    onProgress(id, transfer.copy(bytes = bytes))
                }
            }
            queue.delivered(id)
        } finally {
            onProgress(id, null)
            downloads.remove(id)
        }
    }

    private class Receipt(val id: String, val kind: Kind, val name: String, val size: Long, val at: Long)

    private companion object {
        const val RECEIPTS = 6
        val DIGEST = Regex("[0-9a-f]{64}")
        val ID = Regex("[a-zA-Z0-9._~-]+")
    }
}
