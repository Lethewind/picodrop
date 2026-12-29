package dev.lethewind.picodrop.lan

import android.content.Context
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.DropQueue
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Pairing
import dev.lethewind.picodrop.Relay
import dev.lethewind.picodrop.Transfer
import dev.lethewind.picodrop.webLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class LanRelay internal constructor(
    context: Context,
    private val queue: DropQueue,
    onPairing: (Pairing) -> Unit,
    private val onProgress: (String, Transfer?) -> Unit,
    private val now: () -> Long
) : Relay {
    constructor(
        context: Context,
        queue: DropQueue,
        onPairing: (Pairing) -> Unit,
        onProgress: (String, Transfer?) -> Unit
    ) : this(context, queue, onPairing, onProgress, System::currentTimeMillis)

    private val assets = context.assets
    private val pairings = Pairings(context, now(), onPairing)
    private val uploads = Uploads(File(context.filesDir, "staging"), queue, now, onProgress)
    private val downloads = ConcurrentHashMap.newKeySet<String>()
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
        uploads.expire(time, pairings::active)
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
                response.json(result)
            }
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
        return JSONObject().put("id", queue.receiveText(kind, text).id)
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

    private companion object {
        val ID = Regex("[a-zA-Z0-9._~-]+")
    }
}
