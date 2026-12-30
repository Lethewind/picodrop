package dev.lethewind.picodrop.omnipack

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.Reader
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * `.omnipack` v1 reader (docs/OMNIPACK_CONTRACT.md). This file is identical in PicoDrop and
 * OmniRead except for the package line; change both together.
 *
 * Nothing is buffered beyond the bounded manifest: entries are streamed from the file.
 */
object OmniPack {
    const val CONTRACT = 1
    const val EXTENSION = "omnipack"
    const val EXTRA_CONTRACT = "dev.lethewind.omnipaper.CONTRACT"
    const val EXTRA_SHA256 = "dev.lethewind.omnipaper.SHA256"
    const val META_VERSION = "dev.lethewind.omniread.OMNIPACK_VERSION"

    const val PDF = "paper.pdf"
    const val LAYOUT = "layout-ast.json"
    const val BRIEF = "memory-brief.json"
    const val MANIFEST = "manifest.sha256"

    private const val MAX_PDF = 128L shl 20
    private const val MAX_LAYOUT = 32L shl 20
    private const val MAX_BRIEF = 1L shl 20
    private const val MAX_MANIFEST = 64L shl 10
    private const val MAX_TOTAL = 160L shl 20
    private val LIMITS = mapOf(PDF to MAX_PDF, LAYOUT to MAX_LAYOUT, BRIEF to MAX_BRIEF, MANIFEST to MAX_MANIFEST)
    private const val MAX_PAGES = 2_000
    private const val MAX_BLOCKS = 50_000
    private const val MAX_CHILDREN = 5_000
    private const val MAX_STRING = 65_536
    private const val MAX_LEAVES = 200_000 // lines and table cells of one document
    private const val MAX_DEPTH = 64
    private const val MAX_KEYS = 256
    private const val MAX_NUMBER = 64
    private val TYPES = setOf("header", "footer", "title", "abstract", "heading", "paragraph",
        "list", "equation", "table", "figure", "caption", "sidebar")
    private val BLOCK_ID = Regex("[A-Za-z0-9_:-]{1,24}")
    private val SHA = Regex("[0-9a-f]{64}")
    private val SLUG = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val REF = Regex("omniread://([0-9a-f]{64})/p(0|[1-9][0-9]{0,5})/([A-Za-z0-9_:-]{1,24})")

    data class Box(val x0: Float, val y0: Float, val x1: Float, val y1: Float)
    data class Line(val text: String, val box: Box, val column: Int)
    data class Cell(val row: Int, val col: Int, val rowSpan: Int, val colSpan: Int,
                    val header: Boolean, val text: String, val box: Box)
    data class Table(val rows: Int, val cols: Int, val cells: List<Cell>)
    data class Block(val id: String, val order: Int, val type: String, val column: Int,
                     val box: Box, val text: String, val lines: List<Line>, val table: Table?)
    data class Page(val index: Int, val width: Float, val height: Float, val columns: Int,
                    val blocks: List<Block>)
    data class Layout(val engine: String, val pages: List<Page>)
    data class Ref(val uri: String, val page: Int, val blockId: String)
    data class Analogy(val frameId: String, val title: String, val summary: String,
                       val mismatchRisk: String, val originSpace: String, val refs: List<Ref>)
    data class RelatedNote(val id: String, val excerpt: String, val updatedAt: String)
    data class Brief(val space: String, val topic: String, val refs: List<Ref>,
                     val analogies: List<Analogy>, val notes: List<RelatedNote>, val totalBytes: Int)

    /** A pack whose container and PDF verified. A null sidecar is explained in [problems]. */
    data class Pack(val docSha256: String, val pdfBytes: Long, val layout: Layout?,
                    val brief: Brief?, val problems: List<String>)

    /** The whole pack is unusable. [code] is stable; [message] is for logs. */
    class Rejected(val code: String, message: String) : IOException("$code: $message")

    private class Entry(val name: String, val offset: Long, val size: Long, val crc: Long = -1)

    /** Content sniffing that never claims an ordinary comic archive. */
    fun looksLike(file: File): Boolean = try {
        RandomAccessFile(file, "r").use { raf ->
            val names = HashMap<String, Entry>()
            directory(raf, strict = false).forEach { names[it.name] = it }
            val manifest = names[MANIFEST]
            (names.containsKey(PDF) && names.containsKey(LAYOUT)) || (manifest != null &&
                manifest.size <= MAX_MANIFEST && bytes(raf, manifest.offset, manifest.size.toInt())
                    .toString(Charsets.UTF_8).contains("omnipaper.manifest.v1"))
        }
    } catch (_: IOException) { false }

    /**
     * Verifies [file]. The PDF is copied to [pdfOut] while it is hashed; on any exception the
     * caller must discard what was written. Persist accepted sidecars with [copyEntry].
     */
    fun read(file: File, pdfOut: OutputStream? = null): Pack = RandomAccessFile(file, "r").use { raf ->
        if (raf.length() > MAX_TOTAL + (64 shl 10)) throw Rejected("too_large", "container")
        val entries = directory(raf, strict = true).associateBy { it.name }
        val manifestEntry = entries.getValue(MANIFEST)
        // CRC is a container property; checked outside the catch so it is reported as such.
        stream(raf, manifestEntry, null)
        val expected = try {
            json(raf, manifestEntry) { manifest(it) }
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) { throw Rejected("manifest", e.message.orEmpty()) }

        val pdf = entries.getValue(PDF)
        val (pdfHash, pdfSize) = expected.getValue(PDF)
        if (pdfSize != pdf.size) throw Rejected("pdf", "size mismatch")
        if (pdf.size < 5 || !bytes(raf, pdf.offset, 5).contentEquals("%PDF-".toByteArray()))
            throw Rejected("pdf", "not a PDF")
        if (stream(raf, pdf, pdfOut) != pdfHash) throw Rejected("pdf", "sha256 mismatch")

        val problems = ArrayList<String>()
        fun <T> sidecar(label: String, name: String, parse: (JsonReader) -> T): T? {
            val entry = entries.getValue(name)
            val (hash, size) = expected.getValue(name)
            // CRC is a container property: a bad one rejects the pack, so hash outside the catch.
            val actual = stream(raf, entry, null)
            return try {
                require(size == entry.size && actual == hash) { "sha256 mismatch" }
                json(raf, entry, parse)
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                problems += "$label: ${e.message ?: e.javaClass.simpleName}".take(200)
                null
            } catch (_: OutOfMemoryError) {
                // The partial document is unreachable by now; only this sidecar is given up.
                problems += "$label: out of memory"
                null
            }
        }
        val layout = sidecar("layout", LAYOUT) { layout(it, pdfHash) }
        val brief = sidecar("brief", BRIEF) { brief(it, pdfHash) }
        Pack(pdfHash, pdf.size, layout, brief, problems)
    }

    /** Copies one entry of an already verified container. [name] must be one of the constants. */
    fun copyEntry(file: File, name: String, out: OutputStream) = RandomAccessFile(file, "r").use { raf ->
        stream(raf, directory(raf, strict = true).first { it.name == name }, out)
        Unit
    }

    /** Re-reads a persisted sidecar. Throws when it no longer satisfies the contract. */
    fun readLayout(file: File, docSha256: String): Layout = sidecarFile(file, MAX_LAYOUT) { layout(it, docSha256) }
    fun readBrief(file: File, docSha256: String): Brief = sidecarFile(file, MAX_BRIEF) { brief(it, docSha256) }

    private fun <T> sidecarFile(file: File, limit: Long, parse: (JsonReader) -> T): T =
        RandomAccessFile(file, "r").use { raf ->
            require(raf.length() in 1..limit) { "size" }
            try {
                json(raf, Entry(file.name, 0, raf.length()), parse)
            } catch (_: OutOfMemoryError) {
                throw IOException("out of memory")
            }
        }

    // ---- container -------------------------------------------------------------------------

    private fun bytes(raf: RandomAccessFile, offset: Long, size: Int): ByteArray {
        if (offset < 0 || size < 0 || offset + size > raf.length()) throw Rejected("structure", "truncated")
        return ByteArray(size).also { raf.seek(offset); raf.readFully(it) }
    }

    private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8)
    private fun u32(b: ByteArray, at: Int) = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)

    /** Extra fields must be whole records, none of them ZIP64. */
    private fun extras(b: ByteArray) {
        var at = 0
        while (at < b.size) {
            if (at + 4 > b.size || at + 4 + u16(b, at + 2) > b.size) throw Rejected("structure", "extra field")
            if (u16(b, at) == 0x0001) throw Rejected("structure", "ZIP64")
            at += 4 + u16(b, at + 2)
        }
    }

    /** strict=false only locates entries for [looksLike]; it accepts nothing. */
    private fun directory(raf: RandomAccessFile, strict: Boolean): List<Entry> {
        fun check(ok: Boolean, what: String) { if (!ok) throw Rejected("structure", what) }
        val length = raf.length()
        check(length >= 22, "too short")
        val tail = bytes(raf, maxOf(0, length - 65_557), minOf(length, 65_557).toInt())
        var at = tail.size - 22
        while (at >= 0 && u32(tail, at) != 0x06054b50L) at--
        check(at >= 0, "no end record")
        val end = length - tail.size + at
        val count = u16(tail, at + 10)
        val cdSize = u32(tail, at + 12)
        val cdOffset = u32(tail, at + 16)
        check(cdOffset + cdSize <= end && cdSize <= 1L shl 20, "central directory bounds")
        if (strict) {
            check(end == length - 22 && u16(tail, at + 20) == 0, "comment or trailing data")
            check(u16(tail, at + 4) == 0 && u16(tail, at + 6) == 0 && u16(tail, at + 8) == count, "multi-disk")
            check(count == 4, "entry count $count")
            check(cdOffset + cdSize == end, "gap before end record")
        }
        val cd = bytes(raf, cdOffset, cdSize.toInt())
        val found = ArrayList<Entry>()
        val spans = ArrayList<LongRange>()
        var p = 0
        var total = 0L
        while (p < cd.size && found.size < 4_096) {
            check(p + 46 <= cd.size && u32(cd, p) == 0x02014b50L, "central header")
            val flags = u16(cd, p + 8)
            val method = u16(cd, p + 10)
            val crc = u32(cd, p + 16)
            val packed = u32(cd, p + 20)
            val size = u32(cd, p + 24)
            val nameLength = u16(cd, p + 28)
            val extraLength = u16(cd, p + 30)
            val commentLength = u16(cd, p + 32)
            val local = u32(cd, p + 42)
            check(p + 46 + nameLength + extraLength + commentLength <= cd.size, "central header bounds")
            val rawName = cd.copyOfRange(p + 46, p + 46 + nameLength)
            if (strict) {
                check(u16(cd, p + 34) == 0, "multi-disk")
                extras(cd.copyOfRange(p + 46 + nameLength, p + 46 + nameLength + extraLength))
            }
            val name = rawName.toString(Charsets.UTF_8)
            p += 46 + nameLength + extraLength + commentLength
            val header = bytes(raf, local, 30)
            check(u32(header, 0) == 0x04034b50L, "local header")
            val data = local + 30 + u16(header, 26) + u16(header, 28)
            check(data + size <= cdOffset, "entry bounds")
            if (strict) {
                val limit = LIMITS[name] ?: throw Rejected("structure", "unexpected entry name")
                check(found.none { it.name == name }, "duplicate entry")
                check(flags and 0x0808.inv() == 0, "unsupported flags")
                check(method == 0 && packed == size, "not STORED")
                check(commentLength == 0, "entry comment")
                // An empty sidecar is a bad sidecar (degrade), not a bad container.
                if (size > limit || (size == 0L && (name == PDF || name == MANIFEST)))
                    throw Rejected("too_large", "$name size $size")
                total += size
                if (total > MAX_TOTAL) throw Rejected("too_large", "total")
                check(u16(header, 6) == flags && u16(header, 8) == method, "local/central mismatch")
                check(u16(header, 26) == nameLength &&
                    bytes(raf, local + 30, nameLength).contentEquals(rawName), "local name mismatch")
                extras(bytes(raf, local + 30 + nameLength, u16(header, 28)))
                var next = data + size
                val localValues = longArrayOf(u32(header, 14), u32(header, 18), u32(header, 22))
                if (flags and 8 == 0) {
                    check(localValues.contentEquals(longArrayOf(crc, size, size)), "local size mismatch")
                } else {
                    check(localValues[0] in setOf(0L, crc) && localValues[1] in setOf(0L, size) &&
                        localValues[2] in setOf(0L, size), "local size mismatch")
                    var d = bytes(raf, next, 12)
                    if (u32(d, 0) == 0x08074b50L) { next += 4; d = bytes(raf, next, 12) }
                    check(u32(d, 0) == crc && u32(d, 4) == size && u32(d, 8) == size, "data descriptor")
                    next += 12
                }
                spans.add(local until next)
            }
            found.add(Entry(name, data, size, crc))
        }
        if (strict) {
            check(found.size == 4 && p == cd.size, "entry count")
            var expected = 0L
            spans.sortedBy { it.first }.forEach {
                check(it.first == expected, "hidden or overlapping data")
                expected = it.last + 1
            }
            check(expected == cdOffset, "hidden data before directory")
        }
        return found
    }

    private fun stream(raf: RandomAccessFile, entry: Entry, out: OutputStream?): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        slice(raf, entry).use { input ->
            val buffer = ByteArray(64 shl 10)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
                crc.update(buffer, 0, n)
                out?.write(buffer, 0, n)
            }
        }
        if (crc.value != entry.crc) throw Rejected("structure", "crc ${entry.name}")
        return hex(sha.digest())
    }

    private fun slice(raf: RandomAccessFile, entry: Entry) = object : InputStream() {
        private var position = entry.offset
        private val end = entry.offset + entry.size
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            if (position >= end) return -1
            raf.seek(position)
            val n = raf.read(b, off, minOf(len.toLong(), end - position).toInt())
            if (n < 0) throw Rejected("structure", "truncated")
            position += n
            return n
        }
    }

    // ---- JSON ------------------------------------------------------------------------------

    private fun text(raf: RandomAccessFile, entry: Entry) = InputStreamReader(slice(raf, entry),
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))

    /** JsonReader is lenient about much of RFC 8259, so the grammar is checked by a first pass. */
    private fun <T> json(raf: RandomAccessFile, entry: Entry, parse: (JsonReader) -> T): T {
        text(raf, entry).use { StrictJson(it).document() }
        return JsonReader(text(raf, entry)).use { reader ->
            val value = parse(reader)
            require(reader.peek() == JsonToken.END_DOCUMENT) { "trailing JSON" }
            value
        }
    }

    /**
     * Strict RFC 8259 validation with the limits of contract section 9. Streaming: it holds one
     * fixed buffer and the keys of the objects that are still open.
     */
    private class StrictJson(private val input: Reader) {
        private val buffer = CharArray(16 shl 10)
        private var at = 0
        private var end = 0

        fun document() {
            space()
            value(0)
            space()
            require(peek() < 0) { "trailing JSON" }
        }

        private fun peek(): Int {
            if (at == end) {
                at = 0
                end = maxOf(0, input.read(buffer))
                if (end == 0) return -1
            }
            return buffer[at].code
        }
        private fun take(): Int = peek().also { if (it >= 0) at++ }
        private fun eat(c: Char): Boolean = (peek() == c.code).also { if (it) at++ }
        private fun expect(c: Char) = require(eat(c)) { "JSON syntax: expected $c" }
        private fun space() {
            while (true) {
                val c = peek()
                if (c != ' '.code && c != '\t'.code && c != '\n'.code && c != '\r'.code) return
                at++
            }
        }

        /** [depth] counts the containers already open. */
        private fun value(depth: Int) {
            when (val c = peek()) {
                '{'.code -> obj(depth + 1)
                '['.code -> array(depth + 1)
                '"'.code -> string(null)
                't'.code -> "true".forEach(::expect)
                'f'.code -> "false".forEach(::expect)
                'n'.code -> "null".forEach(::expect)
                else -> {
                    require(c == '-'.code || isDigit(c)) { "JSON syntax: value" }
                    number()
                }
            }
        }

        private fun obj(depth: Int) {
            require(depth <= MAX_DEPTH) { "JSON too deep" }
            at++
            space()
            if (eat('}')) return
            val keys = HashSet<String>()
            val key = StringBuilder()
            do {
                space()
                key.setLength(0)
                string(key)
                require(keys.add(key.toString())) { "duplicate key" }
                require(keys.size <= MAX_KEYS) { "too many keys" }
                space()
                expect(':')
                space()
                value(depth)
                space()
            } while (eat(','))
            expect('}')
        }

        private fun array(depth: Int) {
            require(depth <= MAX_DEPTH) { "JSON too deep" }
            at++
            space()
            if (eat(']')) return
            do {
                space()
                value(depth)
                space()
            } while (eat(','))
            expect(']')
        }

        /** Unescaped text goes to [out] when given. Raw surrogates are paired by the UTF-8 decoder. */
        private fun string(out: StringBuilder?) {
            expect('"')
            while (true) {
                val c = take()
                if (c == '"'.code) return
                require(c >= 0x20) { "JSON string: control character or end of input" }
                if (c != '\\'.code) {
                    out?.append(c.toChar())
                    continue
                }
                val decoded = when (val e = take()) {
                    '"'.code, '\\'.code, '/'.code -> e.toChar()
                    'b'.code -> '\b'
                    'f'.code -> '\u000c'
                    'n'.code -> '\n'
                    'r'.code -> '\r'
                    't'.code -> '\t'
                    'u'.code -> hex4()
                    else -> throw IllegalArgumentException("JSON string: escape")
                }
                require(!decoded.isLowSurrogate()) { "JSON string: unpaired surrogate" }
                out?.append(decoded)
                if (decoded.isHighSurrogate()) {
                    require(eat('\\') && eat('u')) { "JSON string: unpaired surrogate" }
                    val low = hex4()
                    require(low.isLowSurrogate()) { "JSON string: unpaired surrogate" }
                    out?.append(low)
                }
            }
        }

        private fun hex4(): Char {
            var value = 0
            repeat(4) {
                val digit = when (val c = take()) {
                    in '0'.code..'9'.code -> c - '0'.code
                    in 'a'.code..'f'.code -> c - 'a'.code + 10
                    in 'A'.code..'F'.code -> c - 'A'.code + 10
                    else -> throw IllegalArgumentException("JSON string: escape")
                }
                value = value * 16 + digit
            }
            return value.toChar()
        }

        private fun isDigit(c: Int) = c >= '0'.code && c <= '9'.code

        private fun number() {
            var length = 0
            fun step() {
                at++
                require(++length <= MAX_NUMBER) { "number too long" }
            }
            fun digits() {
                require(isDigit(peek())) { "JSON number" }
                while (isDigit(peek())) step()
            }
            if (peek() == '-'.code) step()
            if (peek() == '0'.code) step() else digits()
            if (peek() == '.'.code) {
                step()
                digits()
            }
            if (peek() == 'e'.code || peek() == 'E'.code) {
                step()
                if (peek() == '+'.code || peek() == '-'.code) step()
                digits()
            }
        }
    }

    private fun JsonReader.obj(field: (String) -> Unit): Set<String> {
        val seen = HashSet<String>()
        beginObject()
        while (hasNext()) {
            val key = nextName()
            require(seen.add(key)) { "duplicate key $key" }
            field(key)
        }
        endObject()
        return seen
    }
    private fun Set<String>.need(vararg keys: String) =
        keys.forEach { require(it in this) { "missing $it" } }

    private fun <T> JsonReader.list(max: Int, item: (Int) -> T): List<T> {
        val out = ArrayList<T>()
        beginArray()
        while (hasNext()) {
            require(out.size < max) { "array too long" }
            out.add(item(out.size))
        }
        endArray()
        return out
    }
    private fun JsonReader.string(): String {
        require(peek() == JsonToken.STRING) { "expected string" }
        return nextString().also { require(it.length <= MAX_STRING) { "string too long" } }
    }
    private fun JsonReader.number(): String {
        require(peek() == JsonToken.NUMBER) { "expected number" }
        return nextString()
    }
    private fun JsonReader.int(min: Int = 0): Int =
        requireNotNull(number().toIntOrNull()) { "expected integer" }.also { require(it >= min) { "integer range" } }
    private fun JsonReader.float(): Float = number().toFloat().also { require(!it.isNaN() && !it.isInfinite()) { "non-finite" } }
    private fun JsonReader.bool(): Boolean {
        require(peek() == JsonToken.BOOLEAN) { "expected boolean" }
        return nextBoolean()
    }
    private fun JsonReader.box(): Box {
        val v = list(4) { float() }
        require(v.size == 4) { "bbox arity" }
        require(v.all { it >= 0f && it <= 1f } && v[2] > v[0] && v[3] > v[1]) { "bbox range" }
        return Box(v[0], v[1], v[2], v[3])
    }

    private fun manifest(r: JsonReader): Map<String, Pair<String, Long>> {
        var schema = ""
        val entries = HashMap<String, Pair<String, Long>>()
        r.obj { key ->
            when (key) {
                "schema_version" -> schema = r.string()
                "entries" -> r.obj { name ->
                    var hash = ""
                    var size = -1L
                    r.obj { when (it) {
                        "sha256" -> hash = r.string()
                        "bytes" -> size = r.int().toLong()
                        else -> r.skipValue()
                    } }.need("sha256", "bytes")
                    require(SHA.matches(hash)) { "manifest hash" }
                    entries[name] = hash to size
                }
                else -> r.skipValue()
            }
        }
        require(schema == "omnipaper.manifest.v1") { "manifest schema" }
        require(entries.keys == setOf(PDF, LAYOUT, BRIEF)) { "manifest entry set" }
        return entries
    }

    private fun layout(r: JsonReader, docSha256: String): Layout {
        var schema = ""; var doc = ""; var engine = ""; var count = -1; var blocks = 0
        var pages = emptyList<Page>()
        val leaves = Leaves()
        r.obj { key ->
            when (key) {
                "schema_version" -> schema = r.string()
                "doc_sha256" -> doc = r.string()
                "engine" -> engine = r.string()
                "page_count" -> count = r.int()
                "pages" -> pages = r.list(MAX_PAGES) { n ->
                    page(r, n, leaves).also {
                        blocks += it.blocks.size
                        require(blocks <= MAX_BLOCKS) { "too many blocks" }
                    }
                }
                else -> r.skipValue()
            }
        }.need("schema_version", "doc_sha256", "engine", "page_count", "pages")
        require(schema == "omnipaper.layout-ast.v1") { "layout schema" }
        require(doc == docSha256) { "layout doc_sha256" }
        require(pages.isNotEmpty() && count == pages.size) { "page_count" }
        return Layout(engine, pages)
    }

    /** Counted while parsing, so an oversized document stops before it is materialised. */
    private class Leaves {
        private var count = 0
        fun add() = require(++count <= MAX_LEAVES) { "too many lines and cells" }
    }

    private fun page(r: JsonReader, n: Int, leaves: Leaves): Page {
        var index = -1; var width = 0f; var height = 0f; var columns = 0
        var blocks = emptyList<Block>()
        var hashes = emptyList<String>()
        r.obj { key ->
            when (key) {
                "page_index" -> index = r.int()
                "width_pt" -> width = r.float()
                "height_pt" -> height = r.float()
                "column_count" -> columns = r.int()
                "blocks" -> {
                    val found = ArrayList<String>()
                    blocks = r.list(MAX_CHILDREN) { block(r, found, leaves) }
                    hashes = found
                }
                else -> r.skipValue()
            }
        }.need("page_index", "width_pt", "height_pt", "column_count", "blocks")
        require(index == n) { "page_index" }
        require(width > 0 && height > 0) { "page size" }
        val ids = HashSet<String>()
        blocks.forEachIndexed { i, b ->
            require(b.order == i) { "reading_order" }
            require(ids.add(b.id)) { "duplicate block_id" }
            val source = "$index|${b.type}|${f6(b.box.x0)},${f6(b.box.y0)},${f6(b.box.x1)},${f6(b.box.y1)}|${b.text}"
            require(hex(MessageDigest.getInstance("SHA-256").digest(source.toByteArray())) == hashes[i]) { "block sha256" }
        }
        return Page(index, width, height, columns, blocks)
    }

    private fun block(r: JsonReader, hashes: MutableList<String>, leaves: Leaves): Block {
        var id = ""; var order = -1; var type = ""; var column = 0; var text = ""; var sha = ""
        var box: Box? = null
        var lines = emptyList<Line>()
        var table: Table? = null
        r.obj { key ->
            when (key) {
                "block_id" -> id = r.string()
                "reading_order" -> order = r.int()
                "block_type" -> type = r.string()
                "column_id" -> column = r.int(-1)
                "bbox_norm" -> box = r.box()
                "text" -> text = r.string()
                "sha256" -> sha = r.string()
                "lines" -> lines = r.list(MAX_CHILDREN) { leaves.add(); line(r) }
                "table" -> table = if (r.peek() == JsonToken.NULL) { r.nextNull(); null } else table(r, leaves)
                else -> r.skipValue()
            }
        }.need("block_id", "reading_order", "block_type", "column_id", "bbox_norm", "text", "lines", "sha256")
        require(BLOCK_ID.matches(id)) { "block_id" }
        require(type in TYPES) { "block_type" }
        require((type == "table") == (table != null)) { "table grid" }
        hashes.add(sha)
        return Block(id, order, type, column, box!!, text, lines, table)
    }

    private fun line(r: JsonReader): Line {
        var text = ""; var column = 0
        var box: Box? = null
        r.obj { when (it) {
            "text" -> text = r.string()
            "bbox_norm" -> box = r.box()
            "column_id" -> column = r.int(-1)
            else -> r.skipValue()
        } }.need("text", "bbox_norm", "column_id")
        return Line(text, box!!, column)
    }

    private fun table(r: JsonReader, leaves: Leaves): Table {
        var rows = 0; var cols = 0
        var cells = emptyList<Cell>()
        r.obj { when (it) {
            "rows" -> rows = r.int(1)
            "cols" -> cols = r.int(1)
            "cells" -> cells = r.list(MAX_CHILDREN) { leaves.add(); cell(r) }
            else -> r.skipValue()
        } }.need("rows", "cols", "cells")
        require(rows in 1..MAX_CHILDREN && cols in 1..MAX_CHILDREN && cells.isNotEmpty()) { "table size" }
        cells.forEach {
            require(it.row < rows && it.col < cols && it.rowSpan <= rows - it.row && it.colSpan <= cols - it.col) { "cell outside grid" }
        }
        return Table(rows, cols, cells)
    }

    private fun cell(r: JsonReader): Cell {
        var row = 0; var col = 0; var rowSpan = 1; var colSpan = 1; var header = false; var text = ""
        var box: Box? = null
        r.obj { when (it) {
            "row" -> row = r.int()
            "col" -> col = r.int()
            "rowspan" -> rowSpan = r.int(1)
            "colspan" -> colSpan = r.int(1)
            "is_header" -> header = r.bool()
            "text" -> text = r.string()
            "bbox_norm" -> box = r.box()
            else -> r.skipValue()
        } }.need("row", "col", "rowspan", "colspan", "is_header", "text", "bbox_norm")
        return Cell(row, col, rowSpan, colSpan, header, text, box!!)
    }

    private fun refs(r: JsonReader, docSha256: String): List<Ref> = r.list(3) {
        val uri = r.string()
        val match = requireNotNull(REF.matchEntire(uri)) { "source ref syntax" }
        require(uri.length <= 128 && match.groupValues[1] == docSha256) { "source ref document" }
        Ref(uri, match.groupValues[2].toInt(), match.groupValues[3])
    }

    /** The whitespace set of contract section 9; unlike [Char.isWhitespace] it includes U+0085. */
    private fun isSpace(c: Char) = when (c.code) {
        in 0x09..0x0D, in 0x1C..0x1F, 0x20, 0x85, 0xA0, 0x1680, in 0x2000..0x200A,
        0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> false
    }

    private fun space(value: String) = value.also {
        val core = value.trim { isSpace(it) }
        val health = core.length == 6 &&
            core.indices.all { (core[it].code or 0x20) == "health"[it].code }
        require(core.isNotEmpty() && !health) { "space not allowed" }
    }

    private fun brief(r: JsonReader, docSha256: String): Brief {
        var schema = ""; var doc = ""; var space = ""; var topic = ""; var total = -1
        var refs = emptyList<Ref>()
        var analogies = emptyList<Analogy>()
        var notes = emptyList<RelatedNote>()
        r.obj { key ->
            when (key) {
                "schema_version" -> schema = r.string()
                "doc_sha256" -> doc = r.string()
                "space" -> space = r.string()
                "topic_slug" -> topic = r.string()
                "source_refs" -> refs = refs(r, docSha256)
                "analogies" -> analogies = r.list(64) {
                    var id = ""; var title = ""; var summary = ""; var risk = ""; var origin = ""
                    var own = emptyList<Ref>()
                    r.obj { when (it) {
                        "frame_id" -> id = r.string()
                        "title" -> title = r.string()
                        "summary" -> summary = r.string()
                        "mismatch_risk" -> risk = r.string()
                        "origin_space" -> origin = r.string()
                        "source_refs" -> own = refs(r, docSha256)
                        else -> r.skipValue()
                    } }.need("frame_id", "title", "summary", "mismatch_risk", "origin_space", "source_refs")
                    Analogy(id, title, summary, risk, space(origin), own)
                }
                "related_notes" -> notes = r.list(64) {
                    var id = ""; var excerpt = ""; var updated = ""
                    r.obj { when (it) {
                        "note_id" -> id = r.string()
                        "excerpt" -> excerpt = r.string()
                        "updated_at" -> updated = r.string()
                        else -> r.skipValue()
                    } }.need("note_id", "excerpt", "updated_at")
                    RelatedNote(id, excerpt, updated)
                }
                "total_bytes" -> total = r.int()
                else -> r.skipValue()
            }
        }.need("schema_version", "doc_sha256", "space", "topic_slug", "source_refs", "analogies",
            "related_notes", "total_bytes")
        require(schema == "omnipaper.memory-brief.v1") { "brief schema" }
        require(doc == docSha256) { "brief doc_sha256" }
        require(SLUG.matches(topic)) { "topic_slug" }
        require(refs.isNotEmpty()) { "source_refs" }
        require(total in 0..4096) { "total_bytes" }
        return Brief(space(space), topic, refs, analogies, notes, total)
    }

    // ---- canonical form --------------------------------------------------------------------

    /** Rust's `{:.6}`: BigDecimal loses the sign of negative values that round to zero. */
    private fun f6(v: Float): String {
        val text = BigDecimal(v.toDouble()).setScale(6, RoundingMode.HALF_EVEN).toPlainString()
        return if (v.toRawBits() < 0 && !text.startsWith('-')) "-$text" else text
    }
    private fun hex(b: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(b.size * 2) { b.forEach { append(digits[(it.toInt() ushr 4) and 15]); append(digits[it.toInt() and 15]) } }
    }

    /** Deterministic text of everything parsed; equal strings mean zero read deviation. */
    fun canonical(pack: Pack): String = buildString {
        fun s(v: String) = "${v.toByteArray().size}:$v"
        fun b(v: Box) = "${f6(v.x0)},${f6(v.y0)},${f6(v.x1)},${f6(v.y1)}"
        fun row(vararg v: Any) { append(v.joinToString("|")); append('\n') }
        row("doc", pack.docSha256, pack.pdfBytes)
        pack.layout?.let { layout ->
            row("layout", s(layout.engine), layout.pages.size)
            for (p in layout.pages) {
                row("P", p.index, f6(p.width), f6(p.height), p.columns)
                for (k in p.blocks) {
                    row("B", k.id, k.order, k.type, k.column, b(k.box), s(k.text))
                    k.lines.forEach { row("L", it.column, b(it.box), s(it.text)) }
                    k.table?.let { t ->
                        row("T", t.rows, t.cols)
                        t.cells.forEach { row("C", it.row, it.col, it.rowSpan, it.colSpan, if (it.header) 1 else 0, b(it.box), s(it.text)) }
                    }
                }
            }
        }
        pack.brief?.let { brief ->
            row("brief", s(brief.space), s(brief.topic), brief.totalBytes)
            brief.refs.forEach { row("R", it.uri) }
            brief.analogies.forEach { a ->
                row("A", s(a.frameId), s(a.title), s(a.summary), s(a.mismatchRisk), s(a.originSpace))
                a.refs.forEach { row("R", it.uri) }
            }
            brief.notes.forEach { row("N", s(it.id), s(it.excerpt), s(it.updatedAt)) }
        }
    }
}
