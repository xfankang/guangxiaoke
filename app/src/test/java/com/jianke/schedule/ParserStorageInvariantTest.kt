package com.jianke.schedule

import com.jianke.schedule.data.Course
import com.jianke.schedule.data.MobileDomParser
import com.jianke.schedule.data.Schedule
import com.jianke.schedule.data.ScheduleCodec
import com.jianke.schedule.data.SemesterInfo
import com.jianke.schedule.data.ZfsoftParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 「解析出来的课必须存得住」不变量。
 *
 * 这是 v4.3.7 真实事故的推广：格子高度换算最坏能算出 38 节，
 * 落盘时 ScheduleCodec 按 1~20 校验、把越界记录**静默拒收**，
 * 于是重启后课程就消失了 —— 用户看到的是「课表少了几门」。
 *
 * 所以不变量是：**解析器产出的任何课程，编码再解码后必须仍然存在**
 * （或解析器根本不产出这类课程）。这里用随机脏输入去撞它。
 */
class ParserStorageInvariantTest {

    /** 把课程塞进课表跑一遍 encode→decode，看它还活着吗。 */
    private fun survivesStorage(course: Course): Boolean {
        val schedule = Schedule(
            semester = SemesterInfo("第 1 周", "2026-09-07", 18),
            periodTimes = emptyList(),
            courses = listOf(course),
            updatedAt = 0L,
        )
        val back = ScheduleCodec.decode(JSONObject(ScheduleCodec.encode(schedule))) ?: return false
        return back.courses.any { it.name == course.name && it.dayOfWeek == course.dayOfWeek }
    }

    private fun assertAllSurvive(label: String, produced: List<Course>) {
        val lost = produced.filterNot { survivesStorage(it) }
        assertTrue(
            label + " 产出了 " + lost.size + " 条存不住的课程（重启后静默消失）：\n" +
                lost.take(10).joinToString("\n") { c ->
                    "  名称=" + c.name + " 星期=" + c.dayOfWeek +
                        " 节次=" + c.startPeriod + "-" + c.endPeriod
                },
            lost.isEmpty(),
        )
    }

    /**
     * 不变量：MobileDomParser.parsePageCells 的输出必须可存。
     *
     * 注意它与 parseFullScan 的不对称：后者对星期做了 coerceIn(1, 7)、
     * 起始节次做了 takeIf { it in 1..15 } : continue，而 parsePageCells
     * 用 dayOfWeek = d + 1 却**没有夹取**。这里就是去撞这个缝。
     */
    @Test
    fun pageCellsAreAlwaysStorable() {
        val rnd = Random(202_609_07)
        val produced = ArrayList<Course>()
        repeat(3000) {
            val n = rnd.nextInt(1, 5)
            val arr = JSONArray()
            for (i in 0 until n) {
                val o = JSONObject()
                    .put("t", "课程名字" + rnd.nextInt(0, 20) + "\n教室" + rnd.nextInt(0, 99))
                    // d 是页面给的「第几天」，真实取值 0..6；这里故意放宽到 -2..9 撞边界
                    .put("d", rnd.nextInt(-2, 10))
                    .put("p", rnd.nextInt(0, 12))
                    .put("q", if (rnd.nextBoolean()) (rnd.nextInt(-1, 22)).toString() else "")
                    .put("h", rnd.nextInt(0, 400).toDouble())
                    .put("col", "rgb(" + rnd.nextInt(0, 256) + ",100,100)")
                arr.put(o)
            }
            produced.addAll(MobileDomParser.parsePageCells(arr, rnd.nextInt(0, 100).toDouble()))
        }
        assertAllSurvive("parsePageCells", produced)
    }

    /** 不变量：先解析再全量保存，课程数不能变少（v4.3.7 事故的端到端形态）。 */
    @Test
    fun parsedWeekSurvivesSaveAndReload() {
        val rnd = Random(4_307_14)
        repeat(500) {
            val grid = JSONObject()
            val head = JSONArray()
            repeat(7) { head.put("周" + it) }
            grid.put("head", head)
            grid.put("contentH", 400.0)
            val stages = JSONArray()
            repeat(rnd.nextInt(3, 8)) { k ->
                val stage = JSONObject()
                val cells = JSONArray()
                repeat(7) { j ->
                    if (rnd.nextInt(3) != 0) {
                        cells.put(
                            JSONObject()
                                .put("t", "课程" + rnd.nextInt(0, 9))
                                .put("q", rnd.nextInt(-1, 22).toString())
                                .put("h", rnd.nextInt(0, 300).toDouble())
                                .put("col", ""),
                        )
                    }
                }
                stage.put("cells", cells)
                stages.put(stage)
            }
            grid.put("stages", stages)
            val raw = JSONObject().put("grid", grid).toString()

            val week = MobileDomParser.parse(raw) ?: return@repeat
            val schedule = Schedule(
                semester = SemesterInfo("第 1 周", "2026-09-07", 18),
                periodTimes = emptyList(),
                courses = week,
                updatedAt = 0L,
            )
            val reloaded = ScheduleCodec.decode(JSONObject(ScheduleCodec.encode(schedule))) ?: return@repeat
            assertTrue(
                "解析出 " + week.size + " 条，落盘再读回只剩 " + reloaded.courses.size + " 条（静默丢课）：\n" +
                    week.filterNot { w -> reloaded.courses.any { it.name == w.name && it.dayOfWeek == w.dayOfWeek } }
                        .take(8)
                        .joinToString("\n") { c ->
                            "  丢失：" + c.name + " 星期=" + c.dayOfWeek + " 节次=" + c.startPeriod + "-" + c.endPeriod
                        },
                reloaded.courses.size == week.size,
            )
        }
    }

    /**
     * 不变量：接口解析器产出的课同样必须可存。
     * ZfsoftParser 的星期用 firstInt 限定了 1..7，节次用 parsePeriods 限定 1..20，
     * 理论上安全——这里验证这个「理论上」。
     */
    @Test
    fun apiParsedCoursesAreAlwaysStorable() {
        val rnd = Random(8_888)
        val produced = ArrayList<Course>()
        repeat(2000) {
            val arr = JSONArray()
            repeat(rnd.nextInt(1, 5)) {
                arr.put(
                    JSONObject()
                        .put("kcmc", "课程" + rnd.nextInt(0, 9))
                        .put("xqj", rnd.nextInt(-1, 9).toString())
                        .put("jcs", listOf("1-2", "3", "1-12", "5-2", "0", "99", "1-99").random(rnd))
                        .put("zcd", listOf("1-16周", "1-16周(单)", "", "4-5周,7-9周(单)").random(rnd))
                        .put("cdmc", "6-101")
                        .put("xm", "老师"),
                )
            }
            val parsed = ZfsoftParser.parseCourses(arr.toString(), rnd.nextBoolean()) ?: return@repeat
            produced.addAll(parsed)
        }
        assertAllSurvive("ZfsoftParser", produced)
    }
}
