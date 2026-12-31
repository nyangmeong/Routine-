package io.nyangmeong.smartroutine.recipe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenSamplesTest {
    @Test
    fun nodesRoundTrip() {
        val nodes = listOf(
            ScreenSamples.Node("Button", "shuffle", "t:셔플", clickable = true, inList = false, l = 0, t = 100, r = 200, b = 180),
            ScreenSamples.Node("TextView", "song", "h:0123456789", clickable = false, inList = true, l = 0, t = 300, r = 1080, b = 360),
            ScreenSamples.Node("ImageView", "", "", clickable = false, inList = false, l = 5, t = 6, r = 7, b = 8),
        )
        val o = JSONObject(ScreenSamples.toJson(nodes, "20261231_120000", 1080, 2340, "20261231_120000.jpg", ".Player", popup = false).toString())
        assertEquals(nodes, ScreenSamples.parseNodes(o))
        assertEquals("20261231_120000.jpg", o.getString("photo"))
        assertEquals(false, o.has("popup"))
    }

    @Test
    fun dirNameFlattensPath() {
        assertEquals("스토어__혜택", ScreenSamples.dirName("스토어/혜택"))
        assertEquals("@rec_1__완료", ScreenSamples.dirName("@rec_1/완료"))
    }
}
