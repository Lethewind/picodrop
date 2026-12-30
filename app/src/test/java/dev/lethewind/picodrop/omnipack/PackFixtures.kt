package dev.lethewind.picodrop.omnipack

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.robolectric.Shadows.shadowOf

internal const val READER = "dev.lethewind.omniread"

internal fun sha256(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 shl 10)
    input.use { while (true) { val n = it.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
    return hex(digest.digest())
}

internal fun sha256(file: File) = sha256(file.inputStream())
internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

/** Packs derived from the bundled sample. Nothing large is ever held in memory. */
internal object Packs {
    fun sample(target: File): File = target.apply {
        parentFile?.mkdirs()
        checkNotNull(Packs::class.java.getResourceAsStream("/omnipack/paper.omnipack")).use { input ->
            outputStream().use { input.copyTo(it) }
        }
    }

    fun entries(pack: File): LinkedHashMap<String, ByteArray> = ZipFile(pack).use { zip ->
        LinkedHashMap<String, ByteArray>().apply {
            zip.entries().asSequence().forEach { put(it.name, zip.getInputStream(it).readBytes()) }
        }
    }

    private class Part(val name: String, val write: (OutputStream) -> Unit)

    fun zip(target: File, entries: Map<String, ByteArray>): File =
        write(target, entries.map { (name, bytes) -> Part(name) { it.write(bytes) } })

    private fun write(target: File, parts: List<Part>): File {
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            for (part in parts) {
                val crc = CRC32()
                var size = 0L
                part.write(object : OutputStream() {
                    override fun write(b: Int) { crc.update(b); size++ }
                    override fun write(b: ByteArray, off: Int, len: Int) { crc.update(b, off, len); size += len }
                })
                zip.putNextEntry(ZipEntry(part.name).apply {
                    method = ZipEntry.STORED
                    this.size = size
                    compressedSize = size
                    this.crc = crc.value
                })
                part.write(zip)
                zip.closeEntry()
            }
        }
        return target
    }

    private fun manifest(entries: Map<String, Pair<String, Long>>) = entries.entries.joinToString(
        ",", """{"schema_version":"omnipaper.manifest.v1","entries":{""", "}}"
    ) { (name, value) -> """"$name":{"sha256":"${value.first}","bytes":${value.second}}""" }.toByteArray()

    /** The sample with some entries replaced and a manifest that matches the result. */
    fun resigned(target: File, change: (LinkedHashMap<String, ByteArray>) -> Unit): File {
        val entries = entries(sample(target))
        change(entries)
        entries[OmniPack.MANIFEST] = manifest(listOf(OmniPack.PDF, OmniPack.LAYOUT, OmniPack.BRIEF).associateWith {
            val bytes = entries.getValue(it)
            sha256(bytes.inputStream()) to bytes.size.toLong()
        })
        return zip(target, entries)
    }

    /** A valid pack whose PDF is padded with comment lines to at least [bytes]. */
    fun large(target: File, bytes: Long): File {
        val entries = entries(sample(target))
        val pdf = entries.getValue(OmniPack.PDF)
        val line = ("%" + "x".repeat(1022) + "\n").toByteArray()
        val lines = (bytes - pdf.size) / line.size + 1
        val body: (OutputStream) -> Unit = { out ->
            out.write(pdf)
            out.write('\n'.code)
            for (i in 0 until lines) out.write(line)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        body(object : OutputStream() {
            override fun write(b: Int) { digest.update(b.toByte()); size++ }
            override fun write(b: ByteArray, off: Int, len: Int) { digest.update(b, off, len); size += len }
        })
        val old = sha256(pdf.inputStream())
        val new = hex(digest.digest())
        for (name in listOf(OmniPack.LAYOUT, OmniPack.BRIEF)) {
            entries[name] = entries.getValue(name).decodeToString().replace(old, new).toByteArray()
        }
        fun described(name: String) = entries.getValue(name).let { sha256(it.inputStream()) to it.size.toLong() }
        val manifest = manifest(mapOf(OmniPack.PDF to (new to size), OmniPack.LAYOUT to described(OmniPack.LAYOUT),
            OmniPack.BRIEF to described(OmniPack.BRIEF)))
        return write(target, listOf(
            Part(OmniPack.PDF, body),
            Part(OmniPack.LAYOUT) { it.write(entries.getValue(OmniPack.LAYOUT)) },
            Part(OmniPack.BRIEF) { it.write(entries.getValue(OmniPack.BRIEF)) },
            Part(OmniPack.MANIFEST) { it.write(manifest) }
        ))
    }
}

/** Fake installations and the app's own FileProvider inside the Robolectric sandbox. */
internal class Device(private val app: Application) {
    val provider = FileProvider().apply {
        attachInfo(app, checkNotNull(app.packageManager.resolveContentProvider(
            "${app.packageName}.files", PackageManager.GET_META_DATA)))
    }

    /** [version] is the OMNIPACK_VERSION meta-data; null is a reader from before knowledge packs. */
    fun installReader(target: String = READER, version: Int? = 1, deepLink: Boolean = true, files: Boolean = true) {
        val pm = shadowOf(app.packageManager)
        pm.installPackage(PackageInfo().apply {
            packageName = target
            applicationInfo = ApplicationInfo().apply {
                packageName = target
                enabled = true
                metaData = version?.let { Bundle().apply { putInt(OmniPack.META_VERSION, it) } }
            }
        })
        val component = ComponentName(target, "$target.Viewer")
        pm.addActivityIfNotPresent(component).exported = true
        fun filter(build: IntentFilter.() -> Unit) = pm.addIntentFilterForActivity(component,
            IntentFilter(Intent.ACTION_VIEW).apply { addCategory(Intent.CATEGORY_DEFAULT); build() })
        if (deepLink) filter { addDataScheme("omniread"); addDataAuthority("open", null) }
        if (files) filter { addDataScheme("content"); addDataType("*/*") }
    }
}
