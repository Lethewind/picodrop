package dev.lethewind.picodrop.omnipack

import android.content.Context
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Partner
import dev.lethewind.picodrop.partner
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Recognised by name only; the queue keeps the kind and MIME type it always stored. */
internal val DropItem.isOmniPack: Boolean
    get() = kind != Kind.TEXT && kind != Kind.URL &&
        name.substringAfterLast('.', "").equals(OmniPack.EXTENSION, ignoreCase = true)

/** [partner], plus OmniRead for knowledge packs while the switch is on. */
internal fun DropItem.recommended(omniPacks: Boolean): Partner? =
    if (omniPacks && isOmniPack) Partner.OMNIREAD else partner

internal class OmniSettings(context: Context) {
    private val preferences = context.getSharedPreferences("omnipack", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) = preferences.edit().putBoolean("enabled", value).apply()
}

/** [UNREADABLE] means the check itself failed, so it says nothing about the pack. */
enum class OmniStatus { OK, DEGRADED, REJECTED, UNREADABLE }

/** What the card and the handoff need to know. The parsed pack itself is not retained. */
data class OmniReport(
    val status: OmniStatus,
    val code: String? = null,
    val title: String? = null,
    val pages: Int? = null,
    val blocks: Int? = null,
    val tables: Int? = null,
    val refs: Int? = null,
    val problems: List<String> = emptyList()
) {
    /** Why the pack is degraded or rejected, for people. */
    val reason: String?
        get() = when (status) {
            OmniStatus.OK -> null
            OmniStatus.UNREADABLE -> "暂时无法校验"
            OmniStatus.DEGRADED -> listOfNotNull(
                "版面结构不可用".takeIf { problems.any { it.startsWith("layout:") } },
                "知识简报不可用".takeIf { problems.any { it.startsWith("brief:") } }
            ).joinToString("，")
            OmniStatus.REJECTED -> when (code) {
                "too_large" -> "超出大小上限"
                "manifest" -> "清单无效"
                "pdf" -> "PDF 校验不通过"
                else -> "文件结构不合格"
            }
        }

    companion object {
        fun of(pack: OmniPack.Pack): OmniReport {
            val blocks = pack.layout?.pages?.flatMap { it.blocks }
            // Pack text is untrusted: no control or bidi characters reach the card.
            val title = blocks?.firstOrNull { it.type == "title" }?.text
                ?.replace(Regex("\\s+"), " ")?.replace(Regex("[\\p{Cc}\\p{Cf}]"), "")
                ?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
            val refs = pack.brief?.let { brief ->
                (brief.refs + brief.analogies.flatMap { it.refs }).distinctBy { it.uri }.size
            }
            return OmniReport(
                status = if (pack.problems.isEmpty()) OmniStatus.OK else OmniStatus.DEGRADED,
                title = title, pages = pack.layout?.pages?.size, blocks = blocks?.size,
                tables = blocks?.count { it.table != null }, refs = refs, problems = pack.problems
            )
        }
    }
}

/**
 * Validates packs and caches the outcome by item SHA-256 for the life of the process. Background
 * checks queue on [scope]; a pack asked for by [request] also queues on [urgent], so it does not
 * wait behind them. It only ever reads the file. [onChange] is called in publication order.
 */
internal class OmniInspector(
    private val scope: CoroutineScope,
    private val read: (File) -> OmniPack.Pack = { OmniPack.read(it) },
    private val onChange: (Map<String, OmniReport>) -> Unit = {},
    private val urgent: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
) {
    private var reports = emptyMap<String, OmniReport>()
    private val running = HashMap<String, Check>()

    /** Queued on one or both lanes; whichever reaches it first does the work. */
    private class Check(val file: () -> File?) {
        val claimed = AtomicBoolean()
        val result = CompletableDeferred<OmniReport>()
        var hurried = false
    }

    /** Background check for cards; known and in-flight packs are left alone. */
    @Synchronized
    fun inspect(sha: String, file: () -> File?) {
        if (sha !in reports && sha !in running) queue(sha, Check(file), scope)
    }

    /** The report for a handoff. An earlier failure to read is tried again. */
    @Synchronized
    fun request(sha: String, file: () -> File?): Deferred<OmniReport> {
        reports[sha]?.takeIf { it.status != OmniStatus.UNREADABLE }?.let { return CompletableDeferred(it) }
        val check = running[sha] ?: Check(file)
        if (!check.hurried) {
            check.hurried = true
            queue(sha, check, urgent)
        }
        return check.result
    }

    private fun queue(sha: String, check: Check, lane: CoroutineScope) {
        running[sha] = check
        lane.launch { if (check.claimed.compareAndSet(false, true)) run(sha, check) }
    }

    private fun run(sha: String, check: Check) {
        var found = false
        val report = try {
            val source = check.file()
            if (source == null) UNREADABLE else {
                found = true
                OmniReport.of(read(source))
            }
        } catch (rejected: OmniPack.Rejected) {
            OmniReport(OmniStatus.REJECTED, code = rejected.code)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            UNREADABLE
        } catch (_: Error) {
            // Out of memory or stack: a waiting tap still needs an answer.
            UNREADABLE
        }
        finish(sha, report, found)
        check.result.complete(report)
    }

    // A vanished file is not remembered, so the same bytes can arrive again.
    @Synchronized
    private fun finish(sha: String, report: OmniReport, keep: Boolean) {
        running.remove(sha)
        if (!keep) return
        reports = reports + (sha to report)
        onChange(reports)
    }

    private companion object { val UNREADABLE = OmniReport(OmniStatus.UNREADABLE) }
}
