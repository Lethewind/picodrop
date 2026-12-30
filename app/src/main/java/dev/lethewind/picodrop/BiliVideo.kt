package dev.lethewind.picodrop

internal class BiliVideo private constructor(val bvid: String?, val url: String) {
    companion object {
        private const val CHARS = "A-Za-z0-9._~%+/?#@&=-"
        // Keep URL paths and queries together so a BV in somebody else's link isn't a standalone ID.
        // Titles are often glued to the link, so an address starts a new token unless it is a parameter.
        private val token = Regex("""(?i:https?://)[$CHARS]+|(?:(?!(?<![=/&?])(?i:https?://))[$CHARS])+""")
        private val video = Regex("""(?i:(?:https?://)?(?:(?:www|m)\.)?bilibili\.com/video/|(?:https?://)?b23\.tv/)?(BV[0-9A-Za-z]{10})""")
        private val short = Regex("""(?i:(?:https?://)?b23\.tv/)([0-9A-Za-z_-]+)""")

        fun parse(text: String): BiliVideo? {
            var shortCode: String? = null
            for (match in token.findAll(text)) {
                // Hashtags and file-name style separators may wrap a bare ID.
                val path = match.value.trimStart('#', '-', '_').substringBefore('?').substringBefore('#')
                    .trimEnd('.', '/', '-', '_')
                val bvid = video.matchEntire(path)?.groupValues?.get(1)
                if (bvid != null) return BiliVideo(bvid, "https://www.bilibili.com/video/$bvid")
                if (shortCode == null) shortCode = short.matchEntire(path)?.groupValues?.get(1)
            }
            return shortCode?.let { BiliVideo(null, "https://b23.tv/$it") }
        }
    }
}
