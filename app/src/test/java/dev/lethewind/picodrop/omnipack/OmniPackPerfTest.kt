package dev.lethewind.picodrop.omnipack

import android.app.Application
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class OmniPackPerfTest {
    @get:Rule val temporary = TemporaryFolder()

    // android.jar has no java.lang.management, so the host JVM's beans are reached by name.
    private val factory = Class.forName("java.lang.management.ManagementFactory")
    private val pool = Class.forName("java.lang.management.MemoryPoolMXBean")

    private fun heapPools() = (factory.getMethod("getMemoryPoolMXBeans").invoke(null) as List<*>)
        .filter { pool.getMethod("getType").invoke(it).toString() == "Heap memory" }

    private fun usage(bean: Any?, method: String): Long {
        val usage = pool.getMethod(method).invoke(bean)!!
        return Class.forName("java.lang.management.MemoryUsage").getMethod("getUsed").invoke(usage) as Long
    }

    private fun allocated(): Long {
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        @Suppress("DEPRECATION")
        return Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            .invoke(bean, Thread.currentThread().id) as Long
    }

    private fun measure(file: File): JSONObject {
        repeat(2) { OmniPack.read(file) }
        val millis = List(7) {
            val start = System.nanoTime()
            assertTrue(OmniPack.read(file).problems.isEmpty())
            (System.nanoTime() - start) / 1e6
        }.sorted()
        System.gc()
        val pools = heapPools()
        pools.forEach { pool.getMethod("resetPeakUsage").invoke(it) }
        val used = pools.sumOf { usage(it, "getUsage") }
        val before = allocated()
        OmniPack.read(file)
        val bytes = allocated() - before
        val peak = (pools.sumOf { usage(it, "getPeakUsage") } - used).coerceAtLeast(0)
        return JSONObject()
            .put("fileBytes", file.length())
            .put("validateMillisMedian", millis[millis.size / 2])
            .put("validateMillisMax", millis.last())
            .put("peakHeapDeltaBytes", peak)
            .put("threadAllocatedBytes", bytes)
    }

    @Test fun validationStreamsTheLargestPayloads() {
        val paper = Packs.sample(temporary.newFile("paper.omnipack"))
        val large = Packs.large(temporary.newFile("large.omnipack"), 101L shl 20)
        val cases = JSONObject().put("paper", measure(paper)).put("large", measure(large))
        val exchange = System.getProperty("omnipack.exchange").orEmpty().ifEmpty { "build/omnipack-exchange" }
        File(exchange, "metrics").apply { mkdirs() }.resolve("pico-drop.json").writeText(
            JSONObject().put("app", "pico-drop").put("jvm", System.getProperty("java.version"))
                .put("runs", 7).put("warmups", 2).put("cases", cases).toString(2))
        for (name in listOf("paper", "large")) {
            val delta = cases.getJSONObject(name).getLong("peakHeapDeltaBytes")
            assertTrue("$name peak heap $delta", delta < 50L shl 20)
            assertTrue(cases.getJSONObject(name).getLong("threadAllocatedBytes") < 50L shl 20)
        }
    }
}
