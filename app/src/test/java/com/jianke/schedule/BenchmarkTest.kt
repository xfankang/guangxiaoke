package com.jianke.schedule

import com.jianke.schedule.data.ApiValidator
import com.jianke.schedule.data.Course
import com.jianke.schedule.data.CourseColors
import com.jianke.schedule.data.CourseSessions
import com.jianke.schedule.data.MobileDomParser
import com.jianke.schedule.data.Schedule
import com.jianke.schedule.data.ScheduleCodec
import com.jianke.schedule.data.ScheduleWeek
import com.jianke.schedule.data.SemesterInfo
import com.jianke.schedule.data.WidgetLayout
import com.jianke.schedule.data.ZfsoftParser
import com.jianke.schedule.data.layoutDay
import com.jianke.schedule.data.nextWidgetRefreshAt
import com.jianke.schedule.data.schoolPeriodTimes
import com.jianke.schedule.data.widgetDay
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * 微基准：给「能不能再快 100 倍」这个问题一个可测量的答案。
 *
 * 不做断言式的耗时要求（CI 机器性能会漂），只把每条路径的**每次调用耗时**打出来，
 * 并断言一个非常宽松的上限——一旦某个纯函数意外退化成毫秒级，
 * 说明引入了 O(n²) 或重复解析之类的问题，测试会红。
 *
 * 关键事实：本 App 的数据规模是「一个学期 46 条排课记录、一天最多 5 门课」，
 * 纯计算全部在微秒级。用户可感知的等待时间在**网络**（学校服务器 + WebView），
 * 不在这些函数里。
 */
class BenchmarkTest {

    private fun bench(label: String, iterations: Int = 20_000, body: () -> Unit): Double {
        // 预热，让 JIT 编译完
        repeat(maxOf(1000, iterations / 10)) { body() }
        val start = System.nanoTime()
        repeat(iterations) { body() }
        val perCallUs = (System.nanoTime() - start).toDouble() / iterations / 1000.0
        println(String.format("  %-46s %10.3f us/op  (%d ops)", label, perCallUs, iterations))
        return perCallUs
    }

    private fun schedule(courseCount: Int, weeksEach: Int = 16): Schedule {
        val courses = (0 until courseCount).map { i ->
            Course(
                name = "课程名称" + i,
                teacher = "老师" + i,
                room = "6-" + (100 + i),
                dayOfWeek = (i % 5) + 1,
                startPeriod = (i % 10) + 1,
                endPeriod = (i % 10) + 2,
                weeks = (1..weeksEach).toList(),
                weeksText = "1-" + weeksEach + "周",
                color = 0,
            )
        }
        return Schedule(
            semester = SemesterInfo("第 11 周", "2026-09-07", 18),
            periodTimes = schoolPeriodTimes,
            courses = courses,
            updatedAt = 1_700_000_000_000L,
        )
    }

    /** 真实规模：46 条记录（同学真实课表就是这个量级）。 */
    @Test
    fun hotPathsAtRealDataScale() {
        val s = schedule(46)
        val json = ScheduleCodec.encode(s)
        val today = LocalDate.of(2026, 11, 24)
        val now = LocalTime.of(9, 30)
        val zone = ZoneId.of("Asia/Shanghai")
        val dayCourses = s.courses.filter { it.dayOfWeek == 2 }

        println("\n=== 真实规模基准（46 条记录，JSON " + json.length + " 字节）===")
        val results = linkedMapOf<String, Double>()
        results["ScheduleCodec.decode(String)"] = bench("ScheduleCodec.decode(46 条, 流式)") {
            ScheduleCodec.decode(json)
        }
        results["ScheduleCodec.decode(JSONObject)"] = bench("ScheduleCodec.decode(46 条, DOM)") {
            ScheduleCodec.decode(JSONObject(json))
        }
        results["ScheduleCodec.encode"] = bench("ScheduleCodec.encode(46 条)") {
            ScheduleCodec.encode(s)
        }
        results["widgetDay"] = bench("widgetDay(46 条 → 今天 5 行)") {
            widgetDay(s, today, now)
        }
        results["chooseLayout"] = bench("WidgetLayout.chooseLayout") {
            WidgetLayout.chooseLayout(201, 5)
        }
        results["layoutDay"] = bench("layoutDay(一天 5 门课)") {
            layoutDay(dayCourses)
        }
        results["currentWeekOf"] = bench("ScheduleWeek.currentWeekOf") {
            ScheduleWeek.currentWeekOf(s, today)
        }
        results["nextWidgetRefreshAt"] = bench("nextWidgetRefreshAt") {
            nextWidgetRefreshAt(s, today, now, zone)
        }
        results["CourseColors.of"] = bench("CourseColors.of") {
            CourseColors.of("机械CAD/CAM-Solidworks")
        }
        results["ZfsoftParser.parsePeriods"] = bench("ZfsoftParser.parsePeriods") {
            ZfsoftParser.parsePeriods("1-2节")
        }
        results["ZfsoftParser.parseWeeks"] = bench("ZfsoftParser.parseWeeks") {
            ZfsoftParser.parseWeeks("4-5周,7-9周(单),10-16周")
        }
        results["formatWeeks"] = bench("CourseSessions.formatWeeks") {
            CourseSessions.formatWeeks((1..16).filter { it % 2 == 1 })
        }
        results["normName"] = bench("ApiValidator.normName") {
            ApiValidator.normName("高等数学Ⅰ（上）")
        }

        val totalUs = results.values.sum()
        println(String.format("  %-46s %10.3f us", "—— 合计（一次完整刷新链路）", totalUs))
        println()

        // 宽松上限：真实规模下每个纯函数都应是微秒级；掉到毫秒级说明退化了
        results.forEach { (name, us) ->
            assertTrue("纯函数 $name 单次耗时 ${us}us 异常（应远低于 1ms）", us < 1000.0)
        }
    }

    /** 极端规模：把数据放大 100 倍，看复杂度是不是线性的（找 O(n²)）。 */
    @Test
    fun scalingIsLinear() {
        println("\n=== 规模放大：验证复杂度 ===")
        val small = schedule(46)
        val big = schedule(46 * 100)
        val smallJson = ScheduleCodec.encode(small)
        val bigJson = ScheduleCodec.encode(big)

        val decodeSmall = bench("decode 46 条(流式)", 3000) { ScheduleCodec.decode(smallJson) }
        val decodeBig = bench("decode 4600 条(流式)", 300) { ScheduleCodec.decode(bigJson) }
        val ratio = decodeBig / decodeSmall
        println(String.format("  decode 规模 x100 -> 耗时 x%.1f（线性应 ≈100）", ratio))
        assertTrue("decode 疑似超线性：规模 x100 耗时 x${ratio}", ratio < 400.0)

        val layoutSmall = bench("layoutDay 5 门", 20_000) {
            layoutDay(small.courses.filter { it.dayOfWeek == 2 })
        }
        val layoutBig = bench("layoutDay 50 门（同一天）", 2000) {
            layoutDay(big.courses.filter { it.dayOfWeek == 2 })
        }
        val layoutHuge = bench("layoutDay 500 门（同一天）", 500) {
            layoutDay(big.courses.take(500))
        }
        println(String.format("  layoutDay 行数 x10 -> 耗时 x%.1f，x100 -> x%.1f（线性 ≈10/100）", layoutBig / layoutSmall, layoutHuge / layoutSmall))
    }

    /** 小组件渲染链路的组合耗时：真机上每次刷新就这一串。 */
    @Test
    fun widgetRefreshChainBudget() {
        val s = schedule(46)
        val today = LocalDate.of(2026, 11, 24)
        val now = LocalTime.of(9, 30)
        val zone = ZoneId.of("Asia/Shanghai")
        val us = bench("完整小组件刷新链路", 5000) {
            val day = widgetDay(s, today, now)
            WidgetLayout.chooseLayout(201, day.rows.size)
            nextWidgetRefreshAt(s, today, now, zone)
        }
        println(String.format("\n  小组件每秒可刷新 %.0f 次；一次刷新占一帧(16.7ms)的 %.4f%%", 1_000_000 / us, us / 16_700 * 100))
        assertTrue("小组件刷新链路单次 ${us}us 过慢", us < 5000.0)
    }
}
