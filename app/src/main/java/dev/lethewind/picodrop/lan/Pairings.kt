package dev.lethewind.picodrop.lan

import android.content.Context
import androidx.core.content.edit
import dev.lethewind.picodrop.Pairing
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Access serialized by LanRelay, including code consumption and the accompanying state change. */
internal class Pairings(context: Context, now: Long, private val notify: (Pairing) -> Unit) {
    private val preferences = context.getSharedPreferences("lan_pairing", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val failures = ArrayDeque<Long>()
    private val tokens = mutableMapOf<String, Long>()
    private var state = Pairing(autoExpire = preferences.getBoolean(AUTO_EXPIRE, true))

    init {
        for ((digest, expiry) in preferences.all) {
            if (expiry is Long && digest.matches(Regex("[0-9a-f]{64}"))) {
                tokens[digest] = expiry
            }
        }
        expire(now)
        publish(state)
    }

    fun newCode(now: Long) {
        var code: String
        do {
            code = random.nextInt(1_000_000).toString().padStart(6, '0')
        } while (code == state.code)
        failures.clear()
        publish(state.copy(code = code, expiresAt = now + 5 * 60_000))
    }

    fun autoExpire(enabled: Boolean) {
        preferences.edit { putBoolean(AUTO_EXPIRE, enabled) }
        publish(state.copy(autoExpire = enabled))
    }

    fun revokeAll() {
        tokens.clear()
        preferences.edit {
            clear()
            putBoolean(AUTO_EXPIRE, state.autoExpire)
        }
        publish(state.copy(code = "", expiresAt = 0))
    }

    fun expire(now: Long) {
        val expired = tokens.filterValues { it != 0L && it <= now }.keys
        if (expired.isNotEmpty()) {
            preferences.edit {
                for (digest in expired) {
                    tokens.remove(digest)
                    remove(digest)
                }
            }
        }
        if (state.code.isNotEmpty() && state.expiresAt <= now) {
            publish(state.copy(code = "", expiresAt = 0))
        } else if (expired.isNotEmpty()) {
            publish(state)
        }
    }

    fun pair(code: String, now: Long): JSONObject {
        while (failures.isNotEmpty() && now - failures.first() >= 60_000) failures.removeFirst()
        if (failures.size >= 5) fail(429, "Too many attempts")
        if (code.length != 6 || code.any { it !in '0'..'9' } || code != state.code) {
            failures.addLast(now)
            fail(401, "Invalid or expired code")
        }
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val digest = digest(token)
        val expiry = if (state.autoExpire) now + 24 * 60 * 60_000 else 0L
        tokens[digest] = expiry
        preferences.edit { putLong(digest, expiry) }
        publish(state.copy(code = "", expiresAt = 0))
        return JSONObject().put("token", token).put("expiresAt", expiry)
    }

    fun authenticate(header: String?): String {
        if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) {
            fail(401, "Authorization required")
        }
        val owner = digest(header.substring(7))
        if (!active(owner)) fail(401, "Unauthorized")
        return owner
    }

    fun active(owner: String) = owner in tokens

    private fun digest(token: String) =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).toHexString()

    private fun publish(pairing: Pairing) {
        state = pairing.copy(pairedCount = tokens.size)
        notify(state)
    }

    private companion object {
        const val AUTO_EXPIRE = "auto_expire"
    }
}
