package dev.lethewind.picodrop

internal class BiliVideo private constructor(val bvid: String?, val url: String) {
    companion object {
        // Keep URL paths and queries together so a BV in somebody else's link isn't a standalone ID.
        private val token = Regex("""(?:[A-Za-z]+://)?[A-Za-z0-9._~%+/?#@&=-]+""")
        private val video = Regex("""(?i:(?:https?://)?(?:(?:www|m)\.)?bilibili\.com/video/)?(BV[0-9A-Za-z]{10})""")
        private val short = Regex("""(?i:(?:https?://)?b23\.tv/)([0-9A-Za-z_-]+)""")

        fun parse(text: String): BiliVideo? {
            var shortCode: String? = null
            for (match in token.findAll(text)) {
                val path = match.value.substringBefore('?').substringBefore('#').trimEnd('.', '/')
                val bvid = video.matchEntire(path)?.groupValues?.get(1)
                if (bvid != null) return BiliVideo(bvid, "https://www.bilibili.com/video/$bvid")
                if (shortCode == null) shortCode = short.matchEntire(path)?.groupValues?.get(1)
            }
            return shortCode?.let { BiliVideo(null, "https://b23.tv/$it") }
        }
    }
}
