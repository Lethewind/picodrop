package dev.lethewind.picodrop

import android.webkit.MimeTypeMap
import java.net.URI
import java.util.UUID

/** Formats without a [linkKind] are offered by MIME type only, so a reader that lacks them is skipped. */
internal enum class ReadingFormat(val mime: String, val linkKind: String? = null) {
    PDF("application/pdf", "pdf"),
    CBZ("application/vnd.comicbook+zip", "comic"),
    ZIP("application/zip", "comic"),
    EPUB("application/epub+zip"),
    CBR("application/vnd.comicbook-rar"),
    CB7("application/x-cb7");

    companion object {
        fun fromExtension(extension: String) = entries.firstOrNull { it.name.equals(extension, ignoreCase = true) }
    }
}

// Restored files may have a generic MIME type, especially ZIPs received by older versions.
internal val DropItem.readingFormat: ReadingFormat?
    get() = when (kind) {
        Kind.PDF -> ReadingFormat.PDF
        Kind.CBZ -> ReadingFormat.CBZ
        Kind.FILE -> ReadingFormat.fromExtension(name.substringAfterLast('.', ""))
        else -> null
    }

internal fun videoMime(extension: String): String? = when (extension.lowercase()) {
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    "mov" -> "video/quicktime"
    "webm" -> "video/webm"
    else -> null
}

// Older tray records can carry a generic MIME even for a named MP4.
internal val DropItem.videoType: String?
    get() = when (kind) {
        Kind.VIDEO, Kind.FILE -> videoMime(name.substringAfterLast('.', ""))
            ?: mime.takeIf { it.startsWith("video/") }
        else -> null
    }

private val photoTypes = setOf("image/jpeg", "image/png", "image/webp", "image/heif", "image/heic", "image/avif")

/** The companion app recommended on a card, whether or not it is installed. */
internal enum class Partner(val label: String, val packageName: String) {
    BILISPACE("BiliSpace", "dev.lethewind.bilispace"),
    OMNIREAD("OmniRead", "dev.lethewind.omniread"),
    VIBEWINDOW("VibeWindow", "dev.lethewind.vibewindow")
}

internal val DropItem.partner: Partner?
    get() = when {
        biliVideo != null -> Partner.BILISPACE
        readingFormat != null -> Partner.OMNIREAD
        videoType != null || (kind == Kind.IMAGE && mime in photoTypes) -> Partner.VIBEWINDOW
        else -> null
    }

internal fun webLink(text: String): Boolean {
    if (!text.startsWith("https://", true) && !text.startsWith("http://", true)) return false
    return runCatching {
        val uri = URI(text)
        val authority = uri.rawAuthority?.substringAfterLast('@').orEmpty()
        val port = authority.substringAfterLast(']').substringAfter(':', "")
        authority.isNotBlank() && !authority.startsWith(':') &&
            (port.isEmpty() || port.toIntOrNull() in 1..65535)
    }.getOrDefault(false)
}

internal fun message(kind: Kind, text: String, lane: Lane): DropItem {
    val size = text.toByteArray().size
    require(text.isNotBlank() && size <= 65536)
    require(kind == Kind.TEXT || (kind == Kind.URL && webLink(text)))
    return DropItem(
        id = UUID.randomUUID().toString(),
        kind = kind,
        name = if (kind == Kind.URL) "链接" else "文本",
        text = text,
        size = size.toLong(),
        lane = lane
    )
}

internal fun fileItem(name: String, mime: String, size: Long, sha256: String, lane: Lane): DropItem {
    require(name !in listOf(".", "..") && name.isNotBlank() && name.toByteArray().size <= 255)
    require(name.none { it.isISOControl() || it == '/' || it == '\\' })
    require(sha256.matches(Regex("[a-f0-9]{64}")))
    val ext = name.substringAfterLast('.', "").lowercase()
    val contentType = ReadingFormat.fromExtension(ext)?.mime ?: videoMime(ext) ?: when (ext) {
        "apk" -> "application/vnd.android.package-archive"
        "jpg", "jpeg" -> "image/jpeg"
        "heic" -> "image/heic"
        "png", "gif", "webp", "avif" -> "image/$ext"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: mime.lowercase().takeIf { it.matches(Regex("[a-z0-9.+-]+/[a-z0-9.+_-]{1,100}")) }
            ?: "application/octet-stream"
    }
    val kind = when {
        contentType == ReadingFormat.CBZ.mime || contentType == "application/x-cbz" -> Kind.CBZ
        contentType == ReadingFormat.PDF.mime -> Kind.PDF
        contentType == "application/vnd.android.package-archive" -> Kind.APK
        contentType.startsWith("image/") -> Kind.IMAGE
        contentType.startsWith("video/") -> Kind.VIDEO
        else -> Kind.FILE
    }
    return DropItem(
        id = UUID.randomUUID().toString(), kind = kind, name = name,
        size = size, mime = contentType, sha256 = sha256, lane = lane
    )
}
