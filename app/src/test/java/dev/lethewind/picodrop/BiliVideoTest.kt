package dev.lethewind.picodrop

import org.junit.Assert.*
import org.junit.Test

class BiliVideoTest {
    private val bvid = "BV1aB2c3D4e5"

    @Test fun findsStandaloneBvidInMixedText() {
        listOf(bvid, "Watch 这个${bvid}视频。", "视频 ID ($bvid).").forEach { text ->
            val video = BiliVideo.parse(text)
            assertEquals(text, bvid, video?.bvid)
            assertEquals(text, "https://www.bilibili.com/video/$bvid", video?.url)
        }
    }

    @Test fun acceptsTenAsciiDigitsOrLettersAfterPrefix() {
        listOf("BV0123456789", "BVAbCdEfGhIj").forEach { id ->
            val video = BiliVideo.parse(id)
            assertEquals(id, id, video?.bvid)
            assertEquals(id, "https://www.bilibili.com/video/$id", video?.url)
        }
    }

    @Test fun normalizesVideoLinksAndDropsTrackingAndPunctuation() {
        listOf(
            "分享：https://www.bilibili.com/video/$bvid/?spm_id_from=333.1&share_source=copy#reply。",
            "https://m.bilibili.com/video/$bvid?share_source=weixin",
            "https://bilibili.com/video/$bvid",
            "推荐（bilibili.com/video/$bvid）！"
        ).forEach { text ->
            val video = BiliVideo.parse(text)
            assertEquals(text, bvid, video?.bvid)
            assertEquals(text, "https://www.bilibili.com/video/$bvid", video?.url)
        }
    }

    @Test fun normalizesShortLinksWithoutInferringBvid() {
        listOf(
            "分享 https://b23.tv/aB3dE9x?share_source=copy&ts=123。",
            "Watch (https://b23.tv/aB3dE9x).",
            "短链：b23.tv/aB3dE9x！"
        ).forEach { text ->
            val video = BiliVideo.parse(text)
            assertEquals(text, "https://b23.tv/aB3dE9x", video?.url)
            assertNull(text, video?.bvid)
        }
    }

    @Test fun findsTheLinkInsideRealShareTexts() {
        val short = "https://b23.tv/aB3dE9x"
        val video = "https://www.bilibili.com/video/$bvid"
        mapOf(
            "【山间晨雾 4K-哔哩哔哩】 $short" to short,
            "【标题】$short 复制后打开 App 观看\n第二行" to short,
            "Vlog 3$short" to short, "vlog$short" to short, "a-$short" to short,
            "https://b23.tv/$bvid" to video,
            "山间晨雾_${bvid}_哔哩哔哩" to video, "#$bvid# 推荐" to video,
            ("长文案。".repeat(2000) + "\n" + short) to short,
            "官网 https://example.test/a 视频 $short" to short
        ).forEach { (text, url) -> assertEquals(text.takeLast(80), url, BiliVideo.parse(text)?.url) }
    }

    @Test fun ignoresLinksCarriedAsParametersOfOtherSites() {
        listOf("https://example.test/go?url=https://b23.tv/aB3dE9x", "example.test/go?url=https://b23.tv/aB3dE9x",
            "https://example.test/https://www.bilibili.com/video/$bvid", "ftp://bilibili.com/video/$bvid"
        ).forEach { assertNull(it, BiliVideo.parse(it)) }
    }

    @Test fun rejectsWrongLengthCaseAndNonAsciiOrNonAlphanumericCharacters() {
        listOf(
            "BV123456789", "BV12345678901",
            "bv1234567890", "Bv1234567890", "bV1234567890",
            "BV123456789０", "BV123456789中", "BV12345_7890"
        ).forEach { id ->
            assertNull(id, BiliVideo.parse(id))
            assertNull(id, BiliVideo.parse("https://www.bilibili.com/video/$id"))
        }
    }

    @Test fun rejectsBvidJoinedToEnglishWords() {
        listOf("watch$bvid", "${bvid}now").forEach { text ->
            assertNull(text, BiliVideo.parse(text))
        }
    }

    @Test fun rejectsLookalikeVideoAndShortLinkDomains() {
        listOf(
            "https://fakebilibili.com/video/$bvid",
            "https://www.bilibili.com.example.test/video/$bvid",
            "https://fakeb23.tv/aB3dE9x",
            "https://b23.tv.example.test/aB3dE9x"
        ).forEach { text ->
            assertNull(text, BiliVideo.parse(text))
        }
    }

    @Test fun ignoresBvidEmbeddedInUnrelatedLinks() {
        listOf(
            "https://example.test/video/$bvid",
            "参考 https://example.test/watch?v=$bvid",
            "https://example.test/page#$bvid"
        ).forEach { text ->
            assertNull(text, BiliVideo.parse(text))
        }
    }
}
