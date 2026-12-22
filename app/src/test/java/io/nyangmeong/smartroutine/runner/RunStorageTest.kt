package io.nyangmeong.smartroutine.runner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Locale

class RunStorageTest {
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private val now = fmt.parse("20261222_180000")!!.time

    private fun dir() = Files.createTempDirectory("runs").toFile()
    private fun ts(minutesAgo: Long) = fmt.format(now - minutesAgo * 60_000)

    @Test
    fun oldRunsAreRemovedWithTheirScreenshots() {
        val d = dir()
        val old = ts(31L * 24 * 60)
        val fresh = ts(60)
        listOf("${old}_a.txt", "${old}_a.png", "${old}_a_step.png", "${fresh}_a.txt", "${fresh}_a.png", "notes.txt")
            .forEach { File(d, it).writeText("x") }
        assertEquals(3, RunStorage.pruneRuns(d, now))
        assertFalse(File(d, "${old}_a.txt").exists())
        assertTrue(File(d, "${fresh}_a.png").exists())
        assertTrue("이름 형식이 다른 파일은 그대로", File(d, "notes.txt").exists())
    }

    @Test
    fun keepsOnlyNewestRuns() {
        val d = dir()
        val n = RunStorage.RUNS_MAX + 5
        (0 until n).forEach { i ->
            File(d, "${ts(i.toLong())}_r.txt").writeText("x")
            File(d, "${ts(i.toLong())}_r.png").writeText("x")
        }
        assertEquals(10, RunStorage.pruneRuns(d, now))
        assertEquals(RunStorage.RUNS_MAX * 2, d.listFiles()!!.size)
        assertTrue("가장 새 기록은 남음", File(d, "${ts(0)}_r.txt").exists())
        assertFalse("가장 오래된 기록은 지움", File(d, "${ts(n - 1L)}_r.txt").exists())
    }
}
