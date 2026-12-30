package dev.lethewind.picodrop.lan

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One exchange per socket, with no queue of accepted sockets behind busy workers. */
internal class HttpServer(
    private val handle: (Request, Response) -> Unit,
    private val expire: () -> Unit
) {
    private val workers = ThreadPoolExecutor(0, 6, 30, TimeUnit.SECONDS, SynchronousQueue())
    private val connections = ConcurrentHashMap<Socket, Long>()
    private var listener: ServerSocket? = null

    fun start(address: InetAddress, port: Int): Int {
        check(listener == null)
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(address, port), 12)
            server.soTimeout = 1000
            listener = server
            thread(name = "PicoDrop LAN", isDaemon = true) { accept(server) }
            return server.localPort
        } catch (error: Exception) {
            server.close()
            throw error
        }
    }

    private fun accept(server: ServerSocket) {
        var lastSweep = System.nanoTime()
        while (!server.isClosed) {
            val now = System.nanoTime()
            if (now - lastSweep >= TimeUnit.SECONDS.toNanos(1)) {
                connections.forEach { (socket, deadline) ->
                    if (now - deadline > 0) socket.closeQuietly()
                }
                expire()
                lastSweep = now
            }
            val client = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                break
            }
            renew(client)
            try {
                workers.execute { serve(client) }
            } catch (_: RejectedExecutionException) {
                connections.remove(client)
                client.useQuietly { Response(it.getOutputStream()).error(503, "Server busy") }
            }
        }
    }

    private fun renew(socket: Socket, seconds: Long = 60) {
        connections[socket] = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    }

    private fun serve(socket: Socket) {
        try {
            socket.useQuietly {
                it.soTimeout = 15_000
                val response = Response(it.getOutputStream()) { renew(socket) }
                val input = it.getInputStream().buffered()
                try {
                    val request = readRequest(input)
                    // A large video is read back from disk for verification before the first response byte.
                    if (request.method == "POST" && request.target.endsWith("/complete")) renew(socket, 600)
                    handle(request, response)
                } catch (error: HttpError) {
                    response.error(error.status, error.reason, error.offset)
                    linger(it, input)
                } catch (_: SocketTimeoutException) {
                    response.error(408, "Request timeout")
                } catch (_: EOFException) {
                    response.error(400, "Incomplete request")
                } catch (_: Exception) {
                    response.error(500, "Request failed")
                }
            }
        } finally {
            connections.remove(socket)
        }
    }

    /**
     * Closing with unread bytes resets the connection, which can wipe out the answer before the
     * sender reads it. Swallow the refused body, within the bounds of one chunk and two seconds.
     */
    private fun linger(socket: Socket, input: InputStream) {
        socket.shutdownOutput()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        val buffer = ByteArray(64 * 1024)
        var left = LINGER_BYTES
        try {
            while (left > 0) {
                val wait = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (wait <= 0) return
                socket.soTimeout = wait.toInt()
                val count = input.read(buffer)
                if (count < 0) return
                left -= count
            }
        } catch (_: SocketTimeoutException) {
            // The sender had its chance.
        }
    }

    fun close() {
        try {
            listener?.close()
        } finally {
            workers.shutdownNow()
            connections.keys.forEach { it.closeQuietly() }
        }
    }

    private fun Socket.closeQuietly() = useQuietly {}

    private fun Socket.useQuietly(block: (Socket) -> Unit) {
        try {
            use(block)
        } catch (_: IOException) {
            // A peer can disconnect even while receiving an error response.
        }
    }

    private companion object { const val LINGER_BYTES = 4_194_304 + 64 * 1024 }
}
