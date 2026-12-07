package com.jianke.schedule

import com.jianke.schedule.data.MobileDomParser
import com.jianke.schedule.data.ZfsoftParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析边界夹取的定点回归。
 *
 * 这几条来自性质测试撞出来的真实反例（见 ParserStorageInvariantTest）：
 * 解析器能产出「超出可存储范围」的课程，落盘时 ScheduleCodec 按 1~20 校验、
 * 静默拒收，于是重启后课表少几门——正是 v4.3.7 修过的那类事故。
 * 这里把具体触发输入钉死，避免以后又把夹取删掉。
 */
class ParserClampRegressionTest {

    /** 大节编号加倍后不能越过 20 节（否则落盘后读不回来）。 */
    @Test
    fun bigPeriodModeNeverExceedsStorableRange() {
        val json = """[{"kcmc":"某课","xqj":"1","jcs":"1-12","zcd":"1-16周"}]"""
        val list = ZfsoftParser.parseCourses(json, bigPeriodMode = true)!!
        val c = list.single()
        assertTrue("startPeriod=${c.startPeriod} 越界", c.startPeriod in 1..20)
        assertTrue("endPeriod=${c.endPeriod} 越界", c.endPeriod in 1..20)
        assertTrue("endPeriod < startPeriod", c.endPeriod >= c.startPeriod)
        // 1-12 大节 = 1~24 小节，夹到 20
        assertEquals(1, c.startPeriod)
        assertEquals(20, c.endPeriod)
    }

    /** 正常的大节编号不受影响（不能因为夹取把正确数据改坏）。 */
    @Test
    fun normalBigPeriodValuesAreUnchanged() {
        val json = """[
          {"kcmc":"A","xqj":"1","jcs":"1-2","zcd":"1-16周"},
          {"kcmc":"B","xqj":"2","jcs":"3-4","zcd":"1-16周"},
          {"kcmc":"C","xqj":"3","jcs":"5","zcd":"1-16周"}
        ]"""
        val list = ZfsoftParser.parseCourses(json, bigPeriodMode = true)!!
        val a = list.first { it.name == "A" }
        assertEquals(1, a.startPeriod)
        assertEquals(4, a.endPeriod)
        val b = list.first { it.name == "B" }
        assertEquals(5, b.startPeriod)
        assertEquals(8, b.endPeriod)
        val c = list.first { it.name == "C" }
        assertEquals(9, c.startPeriod)
        assertEquals(10, c.endPeriod)
    }

    /** 缺 data-qsj 时按行号推起始节，推算结果也不能越界。 */
    @Test
    fun rowFallbackStartStaysInRange() {
        val cells = JSONArray()
        // 第 11 行、每行 2 小节 -> 推算 23 节，越界
        cells.put(JSONObject().put("t", "某课\n教室").put("p", 11).put("q", "").put("h", 100.0).put("d", 0))
        val list = MobileDomParser.parsePageCells(cells, 50.0)
        if (list.isNotEmpty()) {
            val c = list.single()
            assertTrue("start=${c.startPeriod}", c.startPeriod in 1..20)
            assertTrue("end=${c.endPeriod}", c.endPeriod in c.startPeriod..20)
        }
    }

    /** 脏的「第几天」必须夹进 1..7，两个解析器口径一致。 */
    @Test
    fun dirtyDayIsClampedConsistently() {
        val cells = JSONArray()
        for (d in listOf(-2, -1, 0, 6, 7, 9)) {
            cells.put(
                JSONObject().put("t", "课${d}\n教室").put("d", d).put("p", 0)
                    .put("q", "1").put("h", 100.0),
            )
        }
        val pageCells = MobileDomParser.parsePageCells(cells, 50.0)
        assertTrue("应当解析出课程", pageCells.isNotEmpty())
        assertTrue(
            "parsePageCells 产出了越界星期：" + pageCells.map { it.dayOfWeek },
            pageCells.all { it.dayOfWeek in 1..7 },
        )

        // parseFullScan 对同一份 d 也必须给出同样的星期
        val arr = JSONArray()
        for (d in listOf(-2, -1, 0, 6, 7, 9)) {
            arr.put(
                JSONObject().put("n", "课${d}").put("d", d).put("p", 1)
                    .put("h", 100.0).put("w", JSONArray().put(1)),
            )
        }
        val full = MobileDomParser.parseFullScan(
            JSONObject().put("courses", arr).put("unit", 50.0).put("perRow", 1).toString(),
        )
        assertTrue("应当解析出课程", full != null && full.isNotEmpty())
        assertTrue(
            "parseFullScan 产出了越界星期：" + full!!.map { it.dayOfWeek },
            full.all { it.dayOfWeek in 1..7 },
        )
    }

    /** 颜色解析对任意脏文本都返回合法值（0 = 用主题色）。 */
    @Test
    fun colorParsingIsTotal() {
        for (text in listOf("", "rgb(0,0,0)", "rgb(256,0,0)", "rgb(-1,0,0)", "abc", "rgb(1,2)", "#fff")) {
            val c = MobileDomParser.parseColor(text)
            assertTrue("'$text' -> %08X".format(c), c == 0 || (c ushr 24) == 0xFF)
        }
        assertEquals(0xFFE76C6C.toInt(), MobileDomParser.parseColor("rgb(231, 108, 108)"))
    }
}
