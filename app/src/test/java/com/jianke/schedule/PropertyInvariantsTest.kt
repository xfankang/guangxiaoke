package com.jianke.schedule

import com.jianke.schedule.data.ApiValidator
import com.jianke.schedule.data.ClassNow
import com.jianke.schedule.data.Course
import com.jianke.schedule.data.CourseColors
import com.jianke.schedule.data.CourseSessions
import com.jianke.schedule.data.MobileDomParser
import com.jianke.schedule.data.PeriodTime
import com.jianke.schedule.data.Schedule
import com.jianke.schedule.data.ScheduleBuilder
import com.jianke.schedule.data.ScheduleCodec
import com.jianke.schedule.data.ScheduleMerger
import com.jianke.schedule.data.ScheduleWeek
import com.jianke.schedule.data.SemesterInfo
import com.jianke.schedule.data.UpdateChecker
import com.jianke.schedule.data.WeekParser
import com.jianke.schedule.data.WidgetLayout
import com.jianke.schedule.data.WidgetRowStatus
import com.jianke.schedule.data.ZfsoftParser
import com.jianke.schedule.data.currentClassState
import com.jianke.schedule.data.layoutDay
import com.jianke.schedule.data.nextWidgetRefreshAt
import com.jianke.schedule.data.ongoingCourseOf
import com.jianke.schedule.data.rowIndexOf
import com.jianke.schedule.data.rowStatusOf
import com.jianke.schedule.data.schoolBigPeriods
import com.jianke.schedule.data.schoolLessonTimes
import com.jianke.schedule.data.schoolPeriodTimes
import com.jianke.schedule.data.widgetDay
import com.jianke.schedule.ui.wallpaperPanLimit
import com.jianke.schedule.web.SchoolEndpoints
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.random.Random

/**
 * 不变量性质测试（property-based）。
 *
 * 与既有「举例式」单测的区别：这里不挑一个输入断言一个输出，而是**在一个域里穷举或
 * 随机采样，试图找出反例**。每个测试都收集全部反例再统一断言，失败时能直接看到
 * 「哪一类输入违反了哪条不变量」。
 *
 * 覆盖的是历史上真出过 bug 的那几条不变量：
 *  - 周次文本 ↔ 周次列表往返（v4.3.6：单双周静默丢课）
 *  - 课表 JSON 编解码往返（v4.3.7：落盘再回读丢课）
 *  - 重叠课程分车道（两门课叠在一起糊成一团）
 *  - 小组件排版必须容纳全部行（v4.5.12：4 门课只显示 3 门）
 *  - 节次 → 大节行映射单调（脏数据不能落回第 0 行压住早课）
 *  - 课程取色安全（v4.3.7：hashCode = Int.MIN_VALUE 时 abs 溢出崩溃）
 *  - 版本号比较的序关系
 *  - 小组件下次刷新时刻的边界
 */
class PropertyInvariantsTest {

    /** 收集反例；空 = 这条性质在采样域内成立。 */
    private class Prop(val name: String) {
        val failures = ArrayList<String>()
        fun holds(desc: String, ok: Boolean) {
            if (!ok && failures.size < 20) failures.add(desc)
        }
    }

    private fun assertNoViolations(p: Prop) {
        assertTrue(
            "不变量「" + p.name + "」被违反，反例 " + p.failures.size + " 个（最多列 20）：\n" +
                p.failures.joinToString("\n"),
            p.failures.isEmpty(),
        )
    }

    // ---------------------------------------------------------------- 周次

    /**
     * 不变量：weeks -> 文本 -> weeks 必须还原。
     *
     * v4.3.6 的 bug 就是这条不成立：文本里「(单双)」两标并存时只按单周解析，
     * 偶数周的课被静默丢掉半个学期。formatWeeks 与 parseWeeks 互为逆运算，
     * 任何一圈课「落盘再读出来少几周」都会在这里暴露。
     */
    @Test
    fun weeksTextRoundTrip() {
        val p = Prop("parseWeeks(formatWeeks(w)) == w")

        // 1~10 周的全部 1023 个非空子集，穷举
        for (mask in 1 until (1 shl 10)) {
            val weeks = (1..10).filter { mask and (1 shl (it - 1)) != 0 }
            val text = CourseSessions.formatWeeks(weeks)
            val back = ZfsoftParser.parseWeeks(text)
            p.holds("weeks=$weeks text='$text' back=$back", back == weeks)
        }

        // 1~30 周随机采样 3000 组（含全选、空集、单周、连续段、奇偶交替）
        val rnd = Random(20_261_207)
        repeat(3000) {
            val weeks = (1..30).filter { rnd.nextInt(3) == 0 }
            val text = CourseSessions.formatWeeks(weeks)
            val back = ZfsoftParser.parseWeeks(text)
            p.holds("weeks=$weeks text='$text' back=$back", back == weeks)
        }
        assertNoViolations(p)
    }

    /** 空周次列表 = 「每周都有」，格式化文本再解析回来仍必须等价。 */
    @Test
    fun emptyWeeksMeansEveryWeek() {
        val p = Prop("空周次 round-trip")
        val text = CourseSessions.formatWeeks(emptyList())
        p.holds("formatWeeks([])='$text' 应表示每周", ZfsoftParser.parseWeeks(text).isEmpty())
        assertNoViolations(p)
    }

    /**
     * 不变量：解析出的周次必须落在 1..30、已去重、已排序。
     * 落盘层（ScheduleCodec）只接受这个形态，不一致会导致重启后课程消失。
     */
    @Test
    fun parsedWeeksAreNormalized() {
        val p = Prop("parseWeeks 输出已规范化")
        val samples = listOf(
            "1-16周", "1-16周(单)", "1-16周(双)", "3-5,7-9周", "1,2,3周",
            "4-5周,7-9周(单),10-16周", "1-16周(单双)", "第1-8周", "9-16周(奇)",
            "2-8周(偶)", "1-30周", "0-40周", "1，2，3周", "1、2、3周", "1-16周,",
            "", "  ", "周", "abc", "-3周", "99周", "1-2-3周",
        )
        for (s in samples) {
            val w = ZfsoftParser.parseWeeks(s)
            p.holds("'$s' -> $w 越界", w.all { it in 1..30 })
            p.holds("'$s' -> $w 未去重", w.size == w.distinct().size)
            p.holds("'$s' -> $w 未排序", w == w.sorted())
        }
        assertNoViolations(p)
    }

    /**
     * 不变量（v4.3.6 回归）：同一段里「单双」两标并存 = 整段全收，不能只算单周。
     * 这是历史上真实丢课的那条。
     */
    @Test
    fun oddEvenBothMarkersKeepEveryWeek() {
        val p = Prop("单双并存 -> 整段")
        for (range in listOf("1-10", "2-8", "1-16")) {
            val both = ZfsoftParser.parseWeeks(range + "周(单双)")
            val lo = range.substringBefore('-').toInt()
            val hi = range.substringAfter('-').toInt()
            p.holds("'$range' 单双 -> $both 应含 $lo..$hi", (lo..hi).all { it in both })
        }
        assertNoViolations(p)
    }

    // ---------------------------------------------------------------- 编解码

    /**
     * 不变量：decode(encode(s)) == s。
     *
     * v4.3.7 的坑：内存态与落盘态不一致（周次没去重排序、节次越界），
     * 进程重启后课程被存储层静默拒收，课表「少了几门」。
     */
    @Test
    fun scheduleCodecRoundTrip() {
        val p = Prop("decode(encode(s)) == s")
        val rnd = Random(9_150_117)
        repeat(400) {
            val n = rnd.nextInt(0, 8)
            val courses = (0 until n).map { i ->
                val start = rnd.nextInt(1, 20)
                val end = rnd.nextInt(start, 21)
                Course(
                    name = "课" + rnd.nextInt(1, 60) + "_" + i,
                    teacher = if (rnd.nextBoolean()) "老师" + rnd.nextInt(1, 9) else "",
                    room = if (rnd.nextBoolean()) "6-" + rnd.nextInt(100, 999) else "",
                    dayOfWeek = rnd.nextInt(1, 8),
                    startPeriod = start,
                    endPeriod = end,
                    weeks = (1..30).filter { rnd.nextInt(4) == 0 }.sorted(),
                    weeksText = if (rnd.nextBoolean()) "" else "1-16周",
                    color = if (rnd.nextBoolean()) 0 else 0xFF000000.toInt() or rnd.nextInt(1, 0xFFFFFF),
                )
            }
            val schedule = Schedule(
                semester = SemesterInfo(
                    label = if (rnd.nextBoolean()) "第 " + rnd.nextInt(1, 20) + " 周" else "",
                    startDate = if (rnd.nextBoolean()) "2026-09-07" else "",
                    totalWeeks = rnd.nextInt(1, 31),
                    manualStartDate = if (rnd.nextBoolean()) "2026-09-14" else "",
                    manualTotalWeeks = rnd.nextInt(0, 31),
                ),
                periodTimes = schoolPeriodTimes,
                courses = courses,
                updatedAt = rnd.nextLong(0, 2_000_000_000_000L),
            )
            val encoded = ScheduleCodec.encode(schedule)
            val decodedDom = ScheduleCodec.decode(JSONObject(encoded))
            val decodedStream = ScheduleCodec.decode(encoded)
            p.holds("n=$n 往返不等：\n  原=" + schedule + "\n  回=" + decodedDom, decodedDom == schedule)
            p.holds("n=$n 流式解码与 DOM 不等", decodedStream == decodedDom)
        }
        assertNoViolations(p)
    }

    /**
     * 不变量：编解码是幂等收敛的 —— 任意（哪怕越界/脏的）输入，
     * 反复 encode/decode 两次之后必须稳定，不能每次读都掉一点内容。
     */
    @Test
    fun codecIsIdempotentOnDirtyInput() {
        val p = Prop("codec 二次往返收敛")
        val rnd = Random(31_337)
        repeat(300) {
            val n = rnd.nextInt(0, 6)
            val courses = (0 until n).map {
                val start = rnd.nextInt(-2, 26)
                val end = rnd.nextInt(start, 27)
                Course(
                    name = "k" + rnd.nextInt(0, 40),
                    teacher = "",
                    room = "",
                    dayOfWeek = rnd.nextInt(-1, 9),
                    startPeriod = start,
                    endPeriod = end,
                    weeks = (0..35).filter { w -> rnd.nextInt(5) == 0 }.sorted(),
                    weeksText = "",
                    color = 0,
                )
            }
            val schedule = Schedule(
                semester = SemesterInfo("", "", rnd.nextInt(-5, 40), "", rnd.nextInt(-5, 40)),
                periodTimes = listOf(PeriodTime(rnd.nextInt(0, 25), "08:20", "09:10")),
                courses = courses,
                updatedAt = 0L,
            )
            val encoded = ScheduleCodec.encode(schedule)
            val once = ScheduleCodec.decode(encoded)
                ?: return@repeat
            val onceDom = ScheduleCodec.decode(JSONObject(encoded))
            p.holds("一次流式与 DOM 不等", once == onceDom)
            val twice = ScheduleCodec.decode(ScheduleCodec.encode(once))
            p.holds("一次=$once\n二次=$twice", once == twice)
        }
        assertNoViolations(p)
    }

    // ---------------------------------------------------------------- 布局

    /**
     * 不变量：同一天里，落在同一车道的两门课在行上绝不重叠。
     *
     * 重叠课（选课冲突/重修撞课）必须并排显示，否则两门课画在同一个格子里、
     * 文字糊成一团。同时验证：每门课都在结果里恰好出现一次，
     * 最大车道数 == 当天的最大并发数（车道用满、不浪费列宽，也不锁死成一列）。
     */
    @Test
    fun layoutDayLanesNeverOverlap() {
        val p = Prop("layoutDay 车道不重叠 + 车道数等于最大并发")
        val rnd = Random(4_242)
        repeat(3000) {
            val n = rnd.nextInt(0, 8)
            val courses = (0 until n).map { i ->
                val start = rnd.nextInt(1, 21)
                val end = rnd.nextInt(start, 21)
                Course(
                    // 刻意制造同名同属性重复课程，检验不会因 data class 值相等在 Map 里发生碰撞覆盖
                    name = "c" + rnd.nextInt(0, 3),
                    teacher = "",
                    room = "",
                    dayOfWeek = 1,
                    startPeriod = start,
                    endPeriod = end,
                    weeks = emptyList(),
                    weeksText = "",
                )
            }
            val placed = layoutDay(courses)

            p.holds("课程数 $n 返回 ${placed.size}", placed.size == courses.size)
            p.holds(
                "课程重复/丢失",
                placed.map { it.course }.sortedWith(compareBy({ it.name }, { it.startPeriod }, { it.endPeriod })) ==
                    courses.sortedWith(compareBy({ it.name }, { it.startPeriod }, { it.endPeriod })),
            )

            for (a in placed) {
                p.holds("lanes<1 on ${a.course.name}", a.lanes >= 1)
                p.holds("lane 越界 on ${a.course.name}: ${a.lane}/${a.lanes}", a.lane in 0 until a.lanes)
                p.holds("endRow<startRow on ${a.course.name}", a.endRow >= a.startRow)
            }

            // 同车道不得重叠
            for (a in placed) {
                for (b in placed) {
                    if (a === b || a.lane != b.lane) continue
                    val overlap = a.startRow <= b.endRow && b.startRow <= a.endRow
                    p.holds(
                        "同车道重叠 ${a.course.name}[${a.startRow}-${a.endRow}] lane ${a.lane} " +
                            "vs ${b.course.name}[${b.startRow}-${b.endRow}]",
                        !overlap,
                    )
                }
            }

            // 车道数 == 最大并发（每个大节行上同时有几门课）
            if (placed.isNotEmpty()) {
                val rows = placed.minOf { it.startRow }..placed.maxOf { it.endRow }
                val maxConc = rows.maxOf { r ->
                    placed.count { r in it.startRow..it.endRow }
                }
                val usedLanes = placed.maxOf { it.lanes }
                p.holds(
                    "最大并发 $maxConc 但只给了 $usedLanes 车道（课程=" +
                        courses.joinToString { "${it.startPeriod}-${it.endPeriod}" } + "）",
                    usedLanes == maxConc,
                )
            }
        }
        assertNoViolations(p)
    }

    /**
     * 不变量：小节 → 大节行 单调不减，且永远落在 0..4。
     * 越界的脏节次不能落回第 0 行——那会压在早上 1-2 节的课上。
     */
    @Test
    fun rowIndexOfIsMonotoneAndBounded() {
        val p = Prop("rowIndexOf 单调且有界")
        val lastRow = 4
        for (a in -3..30) {
            p.holds("rowIndexOf($a)=${rowIndexOf(a)} 越界", rowIndexOf(a) in 0..lastRow)
            for (b in a..30) {
                p.holds(
                    "rowIndexOf 非单调：$a->${rowIndexOf(a)} > $b->${rowIndexOf(b)}",
                    rowIndexOf(a) <= rowIndexOf(b),
                )
            }
        }
        assertNoViolations(p)
    }

    /**
     * 不变量：小组件只要还显示日期头部，就必须真的放得下全部课程行
     * （v4.5.12：4 门课只显示 3 门，就是因为窗口截断 + 固定行高）。
     * 另外验证：组件越高，选中的行样式只会变大不会变小（不会忽大忽小）。
     */
    @Test
    fun widgetLayoutAlwaysFitsAllRows() {
        val p = Prop("chooseLayout 放得下全部行")
        for (h in 0..420) {
            for (rows in 0..12) {
                val l = WidgetLayout.chooseLayout(h, rows)
                if (rows == 0) {
                    p.holds("rows=0 应显示头部", l.showHeader)
                    continue
                }
                if (l.showHeader) {
                    val needed = WidgetLayout.PADDING_DP + WidgetLayout.HEADER_DP +
                        rows * WidgetLayout.rowHeightDp(l.style)
                    p.holds("h=$h rows=$rows style=${l.style} 需要 ${needed}dp", needed <= h)
                }
            }
        }
        for (rows in 1..10) {
            var prev = WidgetLayout.rowHeightDp(WidgetLayout.chooseLayout(0, rows).style)
            for (h in 1..420) {
                val cur = WidgetLayout.rowHeightDp(WidgetLayout.chooseLayout(h, rows).style)
                p.holds("行高随高度变小：rows=$rows h=$h $prev -> $cur", cur >= prev)
                prev = cur
            }
        }
        assertNoViolations(p)
    }

    /**
     * 不变量：小组件返回的行数恒等于当天课程数（不截断、不跳过）。
     * 这是 v4.5.12 修的核心 bug 的反向钉子。
     */
    @Test
    fun widgetDayNeverDropsACourse() {
        val p = Prop("widgetDay 行数 == 当天课程数")
        val rnd = Random(5_120_512)
        val saturday = LocalDate.of(2026, 11, 21)
        repeat(500) {
            val n = rnd.nextInt(0, 11)
            val courses = (0 until n).map { i ->
                Course(
                    name = "课$i", teacher = "", room = "6-1$i", dayOfWeek = 6,
                    startPeriod = rnd.nextInt(1, 11), endPeriod = 0, weeks = emptyList(),
                    weeksText = "",
                )
            }.map { c -> c.copy(endPeriod = rnd.nextInt(c.startPeriod, 13)) }
            val schedule = Schedule(
                semester = SemesterInfo("第 1 周", "2026-11-16", 18),
                periodTimes = emptyList(),
                courses = courses,
                updatedAt = 0L,
            )
            val now = LocalTime.of(rnd.nextInt(0, 24), rnd.nextInt(0, 60))
            val day = widgetDay(schedule, saturday, now)
            p.holds("n=$n 但返回 ${day.rows.size} 行", day.rows.size == n)
            p.holds("行时间为空", day.rows.all { it.timeRange.isNotBlank() })
            p.holds("行状态越界", day.rows.all { it.status.name.isNotBlank() })
        }
        assertNoViolations(p)
    }

    // ---------------------------------------------------------------- 杂项

    /** 不变量：任何字符串都能安全取色（v4.3.7：hashCode=Int.MIN_VALUE 时崩溃）。 */
    @Test
    fun courseColorIsAlwaysSafe() {
        val p = Prop("CourseColors.of 安全且确定")
        p.holds("空串应返回 0", CourseColors.of("") == 0)
        val rnd = Random(1_000)
        // "polygenelubricants" 是著名的 hashCode == Int.MIN_VALUE 的字符串
        val samples = mutableListOf("polygenelubricants", "高等数学", "A", "机械CAD/CAM-Solidworks")
        repeat(2000) {
            val len = rnd.nextInt(1, 12)
            samples.add(String(CharArray(len) { (rnd.nextInt(32, 0x4E00)).toChar() }))
        }
        for (s in samples) {
            // 调色板色是 ARGB，高位为 1，所以 Java Int 里是负数——不能拿 >= 0 判合法，
            // 要判「不透明通道被置位」且「与调色板里某一个色相等」。
            val a = runCatching { CourseColors.of(s) }.getOrElse { Int.MIN_VALUE }
            p.holds("'%s' 取色异常（未返回合法 ARGB）".format(s.take(12)), a != Int.MIN_VALUE)
            p.holds("'%s' 取色不确定".format(s.take(12)), a == CourseColors.of(s))
            if (s.isBlank()) {
                p.holds("空串应返回 0，实际 %d".format(a), a == 0)
            } else {
                p.holds("'%s' 非空却取到 0".format(s.take(12)), a != 0)
                p.holds("'%s' alpha 未置位：%08X".format(s.take(12), a), (a ushr 24) == 0xFF)
            }
        }
        p.holds(
            "同名不同次取色不一致",
            samples.filter { it.isNotBlank() }
                .all { CourseColors.of(it) == CourseColors.of(String(it.toCharArray())) },
        )
        assertNoViolations(p)
    }

    /** 不变量：版本号比较是严格弱序（反对称 + 传递），否则「检查更新」会反复提示。 */
    @Test
    fun versionCompareIsAStrictWeakOrder() {
        val p = Prop("compare 反对称 + 传递")
        val pool = listOf(
            "4.5.13", "4.5.12", "4.5.9", "v4.5.13", "4.6", "4.5", "5.0.0",
            "4.5.13-beta", "4.5.13+1", "0.0.1", "10.0.0", "4.5.13.0", "",
        )
        for (a in pool) {
            p.holds("compare(x,x)!=0: $a", UpdateChecker.compare(a, a) == 0)
            for (b in pool) {
                val ab = UpdateChecker.compare(a, b).coerceIn(-1, 1)
                val ba = UpdateChecker.compare(b, a).coerceIn(-1, 1)
                p.holds("反对称失败：$a vs $b = $ab / $ba", ab == -ba)
                for (c in pool) {
                    val bc = UpdateChecker.compare(b, c).coerceIn(-1, 1)
                    val ac = UpdateChecker.compare(a, c).coerceIn(-1, 1)
                    if (ab <= 0 && bc <= 0) p.holds("传递失败：$a<=$b<=$c 但 compare(a,c)=$ac", ac <= 0)
                }
            }
        }
        assertNoViolations(p)
    }

    /**
     * 不变量：小组件下次刷新时刻必须严格晚于现在，且不晚于次日 00:00:05。
     * 否则会出现「排了一个永远不会触发的闹钟」或「每一秒都在刷新」。
     */
    @Test
    fun widgetRefreshFallsInFutureAndBeforeMidnight() {
        val p = Prop("nextWidgetRefreshAt 边界")
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 11, 24)
        val schedule = Schedule(
            semester = SemesterInfo("第 1 周", "2026-11-16", 18),
            periodTimes = emptyList(),
            courses = listOf(
                Course("a", "", "", 2, 1, 2, emptyList(), ""),
                Course("b", "", "", 2, 5, 6, emptyList(), ""),
                Course("c", "", "", 2, 9, 10, emptyList(), ""),
            ),
            updatedAt = 0L,
        )
        val midnight = today.plusDays(1).atTime(0, 0, 5).atZone(zone).toInstant().toEpochMilli()
        for (minute in 0 until 24 * 60) {
            val now = LocalTime.of(minute / 60, minute % 60)
            val at = nextWidgetRefreshAt(schedule, today, now, zone)
            val nowMs = today.atTime(now).atZone(zone).toInstant().toEpochMilli()
            p.holds("now=$now 排到了过去：at=$at now=$nowMs", at > nowMs)
            p.holds("now=$now 超过次日 00:00:05：at=$at", at <= midnight)
        }
        assertNoViolations(p)
    }

    /** 不变量：课程名归一化幂等（接口校验靠它做双向比对）。 */
    @Test
    fun normNameIsIdempotent() {
        val p = Prop("normName(normName(x)) == normName(x)")
        val rnd = Random(777)
        val samples = mutableListOf(
            "高等数学Ⅰ（上）", "机械CAD/CAM-Solidworks", "体育Ⅰ（羽毛球）",
            "  C语言程序设计  ", "大学英语(一)", "【实验】物理", "a·b、c，d。e_/f\\g",
        )
        repeat(800) {
            val len = rnd.nextInt(0, 14)
            samples.add(String(CharArray(len) { " abc（）()[]【】·、,，.。-_/\\ⅠⅡ12".random(rnd) }))
        }
        for (s in samples) {
            val once = ApiValidator.normName(s)
            val twice = ApiValidator.normName(once)
            p.holds("'%s' -> '%s' -> '%s'".format(s, once, twice), once == twice)
        }
        assertNoViolations(p)
    }

    /** 不变量：格子高度换算出的跨度恒在 1..24，且随高度单调不减。 */
    @Test
    fun periodSpanIsBoundedAndMonotone() {
        val p = Prop("periodSpanOf 有界 + 单调")
        for (perRow in 1..2) {
            var prev = 0
            for (h in 0..2000 step 10) {
                val span = MobileDomParser.periodSpanOf(h.toDouble(), 50.0, perRow)
                p.holds("h=$h perRow=$perRow span=$span 越界", span in 1..24)
                p.holds("h=$h perRow=$perRow span 变小 $prev -> $span", span >= prev)
                prev = span
            }
        }
        assertNoViolations(p)
    }

    /** 不变量：当前周恒落在 1..总周数；每过 7 天周次不减。 */
    @Test
    fun currentWeekStaysInRangeAndAdvances() {
        val p = Prop("currentWeekOf 范围 + 单调前进")
        val start = LocalDate.of(2026, 9, 7)
        val schedule = Schedule(
            semester = SemesterInfo("", "2026-09-07", 18),
            periodTimes = emptyList(), courses = emptyList(), updatedAt = 0L,
        )
        var prevWeek = 0
        for (d in 0..200) {
            val today = start.plusDays(d.toLong())
            val w = ScheduleWeek.currentWeekOf(schedule, today)
            p.holds("d=$d 周次 $w 越界", w in 1..18)
            p.holds("d=$d 周次倒退 $prevWeek -> $w", w >= prevWeek)
            prevWeek = w
        }
        assertNoViolations(p)
    }

    /** 不变量：合并后 weexs 必须去重排序；单周导入退化成「每周」。 */
    @Test
    fun mergerNormalizesWeeks() {
        val p = Prop("ScheduleMerger 周次规范化")
        val rnd = Random(8_675_309)
        repeat(600) {
            val weekCount = rnd.nextInt(0, 4)
            val map = LinkedHashMap<Int, List<Course>>()
            val weekNumbers = (1..20).shuffled(rnd).take(weekCount)
            for (w in weekNumbers) {
                val k = rnd.nextInt(0, 4)
                map[w] = (0 until k).map { i ->
                    Course(
                        name = "课$i", teacher = "", room = "6-1$i",
                        dayOfWeek = rnd.nextInt(1, 8),
                        startPeriod = rnd.nextInt(1, 11), endPeriod = 0,
                        weeks = emptyList(), weeksText = "",
                    ).let { c -> c.copy(endPeriod = rnd.nextInt(c.startPeriod, 13)) }
                }
            }
            val merged = ScheduleMerger.merge(map)
            for (c in merged) {
                p.holds("周次未排序 $c", c.weeks == c.weeks.sorted())
                p.holds("周次未去重 $c", c.weeks.size == c.weeks.distinct().size)
                if (map.size <= 1) p.holds("单周应退化为每周：$c", c.weeks.isEmpty())
            }
            p.holds("空输入应返回空", weekCount != 0 || merged.isEmpty())
        }
        assertNoViolations(p)
    }

    // ---------------------------------------------------------------- 历史 Bug 全覆盖 + 隐式不变量

    /**
     * 历史 bug（v2.x / v3.7.0）：多段周次每段独立奇偶性、空段跳过、非空不可解析串绝不退化成每周都有。
     * 形式化规范：parseWeeks(text) == ∪ evalSeg(seg_i) ∩ [1, 30]；任何非空无数字段 => ∅。
     */
    @Test
    fun multiSegmentWeeksFollowPerSegmentParitySpec() {
        val p = Prop("多段周次文本形式化规范")
        val rnd = Random(20_261_213)
        val seps = listOf(",", "，", "、", ", ,", ",,")
        repeat(1500) {
            val segCount = rnd.nextInt(1, 5)
            val expected = sortedSetOf<Int>()
            val parts = ArrayList<String>(segCount)
            for (k in 0 until segCount) {
                val a = rnd.nextInt(1, 26)
                val b = rnd.nextInt(a, 29)
                val mode = rnd.nextInt(7) // 0=全 1=单 2=双 3=单双 4=奇 5=偶 6=全角(单)
                val suffix = when (mode) {
                    1 -> "周(单)"
                    2 -> "周(双)"
                    3 -> "周(单双)"
                    4 -> "周(奇)"
                    5 -> "周(偶)"
                    6 -> "周（单）"
                    else -> "周"
                }
                val prefix = if (rnd.nextBoolean()) "第" else ""
                val seg = if (a == b && rnd.nextBoolean()) "$prefix$a$suffix" else "$prefix$a-$b$suffix"
                parts.add(seg)
                val hi = if (a == b && seg.indexOf('-') < 0) a else b
                for (w in a..hi) {
                    if (w !in 1..30) continue
                    when (mode) {
                        1, 4, 6 -> if (w % 2 == 1) expected.add(w)
                        2, 5 -> if (w % 2 == 0) expected.add(w)
                        else -> expected.add(w)
                    }
                }
            }
            val text = parts.joinToString(seps.random(rnd)) + if (rnd.nextBoolean()) "," else ""
            val actual = ZfsoftParser.parseWeeks(text)
            p.holds("text='$text' actual=$actual expected=${expected.toList()}", actual == expected.toList())
        }

        // v3.7.0：任何非空但无正整数的段，绝不能静默当成「每周都有」
        for (bad in listOf("每周", "未知", "单双", "0周", "第周", "1-3周,abc", "0-0周")) {
            val parsed = ZfsoftParser.parseWeeks(bad)
            p.holds("坏周次 '$bad' 居然解析出了 $parsed", parsed.isEmpty())
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v2.x / v3.8.0）：非 kbList 数组（sjkList/自定义列表）、qsjsz 周次别名、跨数组去重、坐标域 1..7 / 1..20。
     */
    @Test
    fun zfsoftParserAliasesAndMultiArrayInvariants() {
        val p = Prop("ZfsoftParser 多数组别名与域边界")
        val rnd = Random(380_380)
        val arrayKeys = listOf("kbList", "sjkList", "customList", "otherCourses")
        val nameKeys = listOf("kcmc", "courseName", "kcname", "kcmcBz")
        val dayKeys = listOf("xqj", "xingqi", "dayOfWeek", "xq")
        val periodKeys = listOf("jcs", "jcsText", "jc", "periods")
        val weekKeys = listOf("zcd", "zcmc", "qsjsz", "zc", "zcdText", "zcstr", "weeks")

        repeat(600) {
            val root = JSONObject()
            val expectedKeys = HashSet<String>()
            repeat(rnd.nextInt(1, 4)) {
                val arrName = arrayKeys.random(rnd)
                val arr = root.optJSONArray(arrName) ?: JSONArray().also { root.put(arrName, it) }
                repeat(rnd.nextInt(1, 4)) { idx ->
                    val name = "课程" + rnd.nextInt(0, 4)
                    val day = rnd.nextInt(1, 8)
                    val sp = rnd.nextInt(1, 10)
                    val ep = rnd.nextInt(sp, 11)
                    val wLo = rnd.nextInt(1, 10)
                    val wHi = rnd.nextInt(wLo, 17)
                    val o = JSONObject()
                        .put(nameKeys.random(rnd), " $name ")
                        .put(dayKeys.random(rnd), day.toString())
                        .put(periodKeys.random(rnd), "$sp-$ep")
                        .put(weekKeys.random(rnd), "$wLo-${wHi}周")
                    arr.put(o)
                    expectedKeys.add("$name|$day|$sp|$ep|$wLo-$wHi")
                }
            }
            val parsed = ZfsoftParser.parseCourses(root.toString(), bigPeriodMode = false)
            p.holds("非空课表解析为 null", parsed != null)
            if (parsed != null) {
                p.holds("跨数组未去重", parsed.size == expectedKeys.size)
                p.holds("坐标越界", parsed.all { it.dayOfWeek in 1..7 && it.startPeriod in 1..20 && it.endPeriod in it.startPeriod..20 })
            }
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v3.7.0）：域名白名单必须精确匹配主机名，绝不能被子域后缀/userinfo/非 HTTP 协议绕过。
     */
    @Test
    fun schoolEndpointsHostAndSchemeInvariant() {
        val p = Prop("SchoolEndpoints 域与协议边界")
        val paths = listOf("", "/", "/jwglxt/kbcx", "/lyuapServer/login?service=http://jw.gzist.edu.cn")
        for (scheme in listOf("http", "https", "HTTP", "HTTPS")) {
            for (path in paths) {
                p.holds("应放行 jw", SchoolEndpoints.isTrustedUrl("$scheme://jw.gzist.edu.cn$path"))
                p.holds("应放行 jw courseSystem", SchoolEndpoints.isCourseSystemUrl("$scheme://jw.gzist.edu.cn$path"))
                p.holds("应放行 ids", SchoolEndpoints.isTrustedUrl("$scheme://ids.gzist.edu.cn$path"))
                p.holds("ids 不能调导入桥", !SchoolEndpoints.isCourseSystemUrl("$scheme://ids.gzist.edu.cn$path"))
            }
        }
        val evilUrls = listOf(
            "", "   ", "//jw.gzist.edu.cn/path", "javascript:alert(1)", "file:///etc/passwd",
            "ftp://jw.gzist.edu.cn/a", "https://jw.gzist.edu.cn.evil.com/a",
            "https://eviljw.gzist.edu.cn/a", "https://jw.gzist.edu.cn@evil.com/a",
            "https://evil.com/jw.gzist.edu.cn", "https://evil.com?next=http://jw.gzist.edu.cn",
        )
        for (u in evilUrls) {
            p.holds("应拦截危险 URL: $u", !SchoolEndpoints.isTrustedUrl(u))
            p.holds("应拦截桥接 URL: $u", !SchoolEndpoints.isCourseSystemUrl(u))
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v3.7.4 / v3.7.5）：任何第 1..5 行的非空子集都能精确反推出 perRow ∈ {1, 2}。
     */
    @Test
    fun periodsPerRowRecoversExactModeExhaustively() {
        val p = Prop("periodsPerRowOf 穷举反推精确性")
        for (perRow in 1..2) {
            for (mask in 1 until (1 shl 5)) {
                val pairs = ArrayList<Pair<Int, Int>>()
                // 刻意加入没有区分度的第 0 行噪音
                pairs.add(0 to 1)
                for (row in 1..5) {
                    if (mask and (1 shl (row - 1)) != 0) {
                        pairs.add(row to (row * perRow + 1))
                    }
                }
                val detected = MobileDomParser.periodsPerRowOf(pairs, stages = 5)
                p.holds("perRow=$perRow mask=$mask 误判为 $detected", detected == perRow)
            }
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v3.7.5 / v3.7.7 / v3.8.0）：下拉框排在表头前后、非补零日期、第99周脏值、连续列表校验。
     */
    @Test
    fun weekParserHeaderPriorityAndSemesterCountInvariants() {
        val p = Prop("WeekParser 日期优先与连续周次")
        val rnd = Random(375_380)
        val semStart = LocalDate.of(2026, 9, 1) // 故意用 9-1 非补零月日
        repeat(400) {
            val total = rnd.nextInt(8, 22)
            val targetWeek = rnd.nextInt(1, total + 1)
            val lines = (1..total).map { w ->
                val ws = semStart.plusWeeks((w - 1).toLong())
                val we = ws.plusDays(6)
                val fmt = { d: LocalDate ->
                    if (rnd.nextBoolean()) d.toString()
                    else "${d.year}-${d.monthValue}-${d.dayOfMonth}"
                }
                "第${w}周 ${fmt(ws)}/${fmt(we)}"
            }
            val dirtyNoise = "第99周 跳号 第0周"
            // 下拉框全排列在正文前 or 后，加上第99周脏值
            val body = if (rnd.nextBoolean()) {
                dirtyNoise + "\n" + lines.joinToString("\n")
            } else {
                lines.reversed().joinToString("\n") + "\n" + dirtyNoise
            }
            val dayInTarget = semStart.plusWeeks((targetWeek - 1).toLong()).plusDays(rnd.nextInt(0, 7).toLong())
            val parsed = WeekParser.currentWeekOf(body, dayInTarget)
            p.holds("target=$targetWeek day=$dayInTarget parsed=$parsed", parsed == targetWeek)
            p.holds("完整列表 1..$total semesterWeekCount=${WeekParser.semesterWeekCount(body)}", WeekParser.semesterWeekCount(body) == total)

            // 删掉中间某一周：semesterWeekCount 必须返回 null，避免误杀合法课程
            if (total >= 10) {
                val dropped = lines.filterIndexed { idx, _ -> idx != 3 }.joinToString("\n")
                p.holds("缺第4周应返回 null", WeekParser.semesterWeekCount(dropped) == null)
            }
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v3.8.0 / v4.3.6 / v4.3.12）：ApiValidator 双向校验的完备性与可靠性。
     * 在土耳其语 Locale 下（i -> İ）依然必须与 JS 口径一致。
     */
    @Test
    fun apiValidatorBidirectionalSoundnessAndCompleteness() {
        val p = Prop("ApiValidator 双向校验完备性与可靠性")
        val savedLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val rnd = Random(4_312)
            val semStart = LocalDate.of(2026, 9, 7)
            val bodyBuilder = StringBuilder()
            for (w in 1..18) {
                val ws = semStart.plusWeeks((w - 1).toLong())
                bodyBuilder.append("第").append(w).append("周 ")
                    .append(ws).append('/').append(ws.plusDays(6)).append('\n')
            }
            val body18 = bodyBuilder.toString()

            repeat(200) {
                val currentWeek = rnd.nextInt(1, 19)
                val bigMode = rnd.nextBoolean()
                val unit = listOf(50.0, 80.0, 100.0).random(rnd)
                val n = rnd.nextInt(2, 6)
                val apiArr = JSONArray()
                val pageCells = JSONArray()
                for (i in 0 until n) {
                    val day = rnd.nextInt(1, 8)
                    val bigP = rnd.nextInt(1, 6)
                    val startP = if (bigMode) bigP * 2 - 1 else (i * 2 + 1).coerceAtMost(9)
                    val endP = startP + 1
                    val jcs = if (bigMode) "$bigP" else "$startP-$endP"
                    val activeThisWeek = (i == 0) || rnd.nextBoolean()
                    val weeksText = if (activeThisWeek) "1-18周" else {
                        val other = if (currentWeek == 1) 2 else 1
                        "${other}周"
                    }
                    val baseName = "高等数学i_$i"
                    val noisyName = if (rnd.nextBoolean()) "高等数学 I（_$i）" else baseName
                    apiArr.put(
                        JSONObject()
                            .put("kcmc", baseName)
                            .put("xqj", day.toString())
                            .put("jcs", jcs)
                            .put("zcd", weeksText),
                    )
                    if (activeThisWeek) {
                        pageCells.put(
                            JSONObject()
                                .put("t", "$noisyName\n6-101")
                                .put("d", day - 1)
                                .put("p", (startP - 1) / 2)
                                .put("q", startP.toString())
                                .put("h", unit)
                                .put("col", ""),
                        )
                    }
                }
                val today = semStart.plusWeeks((currentWeek - 1).toLong())
                // 只保留当前周的那一行日期，精确控制 WeekParser.currentWeekOf
                val headerBody = "第${currentWeek}周 ${today}/${today.plusDays(6)}\n" + body18
                // 注意：ApiValidator.validate 内部用 LocalDate.now()，把当前系统周对应的那周设成 currentWeek
                val realNow = LocalDate.now()
                val realWeekBody = "第${currentWeek}周 ${realNow}/${realNow.plusDays(6)}"
                val okRes = ApiValidator.validate(pageCells, realWeekBody, JSONObject().put("kbList", apiArr).toString(), bigMode, unit, pagePerRow = 2)
                p.holds("匹配数据应通过：${okRes.verdict}", okRes.courses != null)

                // 破坏方向 1：接口里多塞一条本周课 -> 必须拒绝
                val extraArr = JSONArray(apiArr.toString()).put(
                    JSONObject().put("kcmc", "幽灵课").put("xqj", "7").put("jcs", "1-2").put("zcd", "1-18周"),
                )
                val extraRes = ApiValidator.validate(pageCells, realWeekBody, JSONObject().put("kbList", extraArr).toString(), bigMode, unit)
                p.holds("接口多课应拒绝", extraRes.courses == null)

                // 破坏方向 2：接口有不可解析周次 -> 必须拒绝
                val badWeekArr = JSONArray(apiArr.toString()).put(
                    JSONObject().put("kcmc", "坏周次").put("xqj", "6").put("jcs", "1-2").put("zcd", "每周未知"),
                )
                val badWeekRes = ApiValidator.validate(pageCells, realWeekBody, JSONObject().put("kbList", badWeekArr).toString(), bigMode, unit)
                p.holds("坏周次应拒绝", badWeekRes.courses == null)

                // 破坏方向 3：1..18 周下拉框完整时出现第 22 周的课 -> 必须拒绝
                val beyondBody = (1..18).joinToString("\n") { w ->
                    val d = realNow.plusWeeks((w - currentWeek).toLong())
                    "第${w}周 ${d}/${d.plusDays(6)}"
                }
                val beyondArr = JSONArray(apiArr.toString()).put(
                    JSONObject().put("kcmc", "高数").put("xqj", "1").put("jcs", "1-2").put("zcd", "22周"),
                )
                val beyondRes = ApiValidator.validate(pageCells, beyondBody, JSONObject().put("kbList", beyondArr).toString(), bigMode, unit)
                p.holds("超学期周数应拒绝", beyondRes.courses == null)
            }
        } finally {
            Locale.setDefault(savedLocale)
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v4.3.6 / v4.3.7 / v4.4.0）：
     * 周一强制对齐、ScheduleBuilder 建表后当周一致、手动校正精确逆运算、换学期自动丢弃旧校正、无日期退回标签。
     */
    @Test
    fun scheduleBuilderAndCalibrationInvariants() {
        val p = Prop("ScheduleBuilder 与学期校正不变量")
        val rnd = Random(440_436)
        repeat(400) {
            val week = rnd.nextInt(1, 25)
            // 故意让表头起点落在周二..周日，验证强制对齐到周一
            val realMonday = LocalDate.of(2026, 9, 7).plusWeeks((week - 1).toLong())
            val headerStart = realMonday.plusDays(rnd.nextInt(0, 7).toLong())
            val today = realMonday.plusDays(rnd.nextInt(0, 7).toLong())
            val body = "第${week}周 ${headerStart}/${realMonday.plusDays(6)}"

            val built = ScheduleBuilder.build(bodyText = body, courses = emptyList(), today = today)
            p.holds(
                "建表后 currentWeek=$week 但算出 ${ScheduleWeek.currentWeekOf(built, today)}",
                ScheduleWeek.currentWeekOf(built, today) == week,
            )

            // weekDatesOf 永远返回周一..周日连续 7 天
            val dates = ScheduleWeek.weekDatesOf(built.semester.effectiveStartDate, week)
            p.holds("dates 数量非 7", dates.size == 7 && dates.none { it == null })
            if (dates.none { it == null }) {
                for (i in 0..6) {
                    p.holds("第 $i 天不是周${i + 1}", dates[i]!!.dayOfWeek.value == i + 1)
                    if (i > 0) p.holds("日期不连续", dates[i] == dates[i - 1]!!.plusDays(1))
                }
                p.holds("today 不在本周渲染范围", today in dates)
            }

            // 手动校正精确逆运算：选第 targetW 周（共 totalW 周），在当前周任意一天算出来都必须等于 targetW
            val totalW = rnd.nextInt(1, 31)
            val targetW = rnd.nextInt(1, totalW + 1)
            val manualStart = today.with(DayOfWeek.MONDAY).minusWeeks((targetW - 1).toLong()).toString()
            val calibrated = built.copy(
                semester = built.semester.copy(manualStartDate = manualStart, manualTotalWeeks = totalW),
            )
            p.holds(
                "校正逆运算失败：target=$targetW actual=${ScheduleWeek.currentWeekOf(calibrated, today)}",
                ScheduleWeek.currentWeekOf(calibrated, today) == targetW,
            )

            // 同学期重导保留校正；换学期（startDate 变化）必须丢弃校正
            val sameSem = ScheduleBuilder.build(body, emptyList(), today = today, previous = calibrated)
            p.holds("同学期重导丢了手动校正", sameSem.semester.hasManual)
            val nextSemBody = "第1周 2027-03-01/2027-03-07"
            val nextSem = ScheduleBuilder.build(nextSemBody, emptyList(), today = LocalDate.of(2027, 3, 2), previous = calibrated)
            p.holds("换学期未丢弃旧校正", !nextSem.semester.hasManual)

            // 缺失开学日期时退回标签里的周次快照，而非永远第 1 周
            val noDate = Schedule(
                semester = SemesterInfo("第 $week 周", "", 25),
                periodTimes = emptyList(),
                courses = emptyList(),
                updatedAt = 0L,
            )
            p.holds("无日期退回标签失败", ScheduleWeek.currentWeekOf(noDate, today) == week)
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v4.5.4 / v4.5.5 / v4.5.12）：
     * currentClassState / ongoingCourseOf / widgetDay / rowStatusOf 的联合不变量。
     */
    @Test
    fun nextClassAndWidgetJointInvariants() {
        val p = Prop("NextClass 与 WidgetDay 联合不变量")
        val rnd = Random(455_4512)
        val monday = LocalDate.of(2026, 11, 23)
        repeat(800) {
            val n = rnd.nextInt(0, 7)
            val courses = (0 until n).map { i ->
                val s = rnd.nextInt(1, 12)
                val e = rnd.nextInt(s, 13)
                Course("课$i", "师$i", "6-10$i", 1, s, e, listOf(1), "1周")
            }
            val schedule = Schedule(
                semester = SemesterInfo("第 1 周", monday.toString(), 18),
                periodTimes = schoolPeriodTimes,
                courses = courses,
                updatedAt = 0L,
            )
            val now = LocalTime.of(rnd.nextInt(0, 24), rnd.nextInt(0, 60))
            val state = currentClassState(courses, now)
            val day = widgetDay(schedule, monday, now)
            val ongoingThisWeek = ongoingCourseOf(courses, week = 1, currentWeek = 1, today = monday, now = now)
            val ongoingOtherWeek = ongoingCourseOf(courses, week = 2, currentWeek = 1, today = monday, now = now)

            p.holds("非本周绝不能高亮正在上课", ongoingOtherWeek == null)
            p.holds("empty <=> NoClass", (n == 0) == (state is ClassNow.NoClass))
            when (state) {
                is ClassNow.Ongoing -> {
                    p.holds("Ongoing minutesLeft < 1", state.minutesLeft >= 1L)
                    p.holds("ongoingCourseOf 不一致", ongoingThisWeek == state.course)
                    p.holds("widgetDay 缺少 ONGOING 行", day.rows.any { it.status == WidgetRowStatus.ONGOING })
                }
                is ClassNow.Upcoming -> {
                    p.holds("Upcoming minutesLeft < 1", state.minutesLeft >= 1L)
                    p.holds("Upcoming 时不应有 Ongoing", ongoingThisWeek == null)
                    p.holds("Upcoming 时 widgetDay 不应有 ONGOING", day.rows.none { it.status == WidgetRowStatus.ONGOING })
                }
                ClassNow.Finished -> {
                    p.holds("Finished 时不应有 Ongoing", ongoingThisWeek == null)
                    p.holds("Finished 时应全部 DONE", day.rows.all { it.status == WidgetRowStatus.DONE })
                }
                ClassNow.NoClass -> {
                    p.holds("NoClass 时不应有行", day.rows.isEmpty())
                }
            }

            // rowStatusOf 随时间单调不减（UPCOMING <= ONGOING <= DONE），且脏倒挂节次绝不会提前变成 DONE
            val dirtyInverted = Course("脏", "", "", 1, 8, 2, listOf(1), "1周")
            p.holds("倒挂节次不应显示 DONE", rowStatusOf(dirtyInverted, LocalTime.of(12, 0)) != WidgetRowStatus.DONE)
            for (c in courses) {
                val s1 = rowStatusOf(c, now)
                val s2 = rowStatusOf(c, LocalTime.of(23, 59))
                val order = { st: WidgetRowStatus ->
                    when (st) {
                        WidgetRowStatus.UPCOMING -> 0
                        WidgetRowStatus.ONGOING -> 1
                        WidgetRowStatus.DONE -> 2
                    }
                }
                p.holds("rowStatusOf 非单调", order(s1) <= order(s2))
            }
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v4.5.9）：CourseSessions.sessionsOf 必须按 (课名, 教师) 精确分组，
     * 教师为空绝不能把不同班的同名课合并。
     */
    @Test
    fun courseSessionsGroupingInvariants() {
        val p = Prop("CourseSessions 分组不变量")
        val rnd = Random(459)
        repeat(300) {
            val courses = (0 until rnd.nextInt(1, 10)).map { i ->
                Course(
                    name = listOf("大学英语", "高数").random(rnd),
                    teacher = listOf("", "张老师", "李老师").random(rnd),
                    room = "6-10$i",
                    dayOfWeek = rnd.nextInt(1, 8),
                    startPeriod = rnd.nextInt(1, 10),
                    endPeriod = 10,
                    weeks = listOf(1, 2),
                    weeksText = "1-2周",
                )
            }
            val schedule = Schedule(SemesterInfo("", "", 18), schoolPeriodTimes, courses, 0L)
            for (target in courses) {
                val res = CourseSessions.sessionsOf(schedule, target)
                if (target.teacher.isBlank()) {
                    p.holds("空白教师不应合并：$res", res == listOf(target))
                } else {
                    val expected = courses.filter { it.name == target.name && it.teacher == target.teacher }
                    p.holds("分组元素集合不等", res.size == expected.size && res.toSet() == expected.toSet())
                    p.holds(
                        "分组结果未排序",
                        res == res.sortedWith(compareBy({ it.dayOfWeek }, { it.startPeriod }, { it.endPeriod }, { it.room })),
                    )
                }
            }
        }
        assertNoViolations(p)
    }

    /**
     * 历史 bug（v4.5.11）+ 几何不变量（v3.5.0）：
     * - shortCourseName 幂等且非空；
     * - wallpaperPanLimit 非负、scale==1 时至少有一轴紧贴（不留黑边）、随 scale 单调不减。
     */
    @Test
    fun widgetShortNameAndWallpaperGeometryInvariants() {
        val p = Prop("shortCourseName 幂等 + 壁纸几何约束")
        val names = listOf(
            "机械CAD/CAM-Solidworks", "体育Ⅰ（羽毛球）", "高等数学Ⅰ（上）",
            "（重修）大学物理", "/实验", "C语言程序设计", "（仅括号）", "A/B/C",
        )
        for (name in names) {
            val s1 = WidgetLayout.shortCourseName(name)
            val s2 = WidgetLayout.shortCourseName(s1)
            p.holds("非幂等: '$name' -> '$s1' -> '$s2'", s1 == s2)
            p.holds("非空课名简化后变空: '$name'", s1.isNotBlank())
        }

        val rnd = Random(350)
        repeat(400) {
            val bw = rnd.nextInt(300, 1500).toFloat()
            val bh = rnd.nextInt(600, 3200).toFloat()
            val iw = rnd.nextInt(200, 4000).toFloat()
            val ih = rnd.nextInt(200, 4000).toFloat()
            val (lx1, ly1) = wallpaperPanLimit(bw, bh, iw, ih, 1f)
            p.holds("scale=1 露边: ($lx1,$ly1)", lx1 >= 0f && ly1 >= 0f && minOf(lx1, ly1) <= 1e-5f)
            val sA = 1f + rnd.nextFloat() * 2f
            val sB = sA + rnd.nextFloat() * 3f
            val (ax, ay) = wallpaperPanLimit(bw, bh, iw, ih, sA)
            val (bx, by) = wallpaperPanLimit(bw, bh, iw, ih, sB)
            p.holds("位移上限未随 scale 单调增长", bx + 1e-6f >= ax && by + 1e-6f >= ay)
        }
        assertNoViolations(p)
    }

    /**
     * 形式化等价性验证：O(1) 位运算 rowIndexOf(p) 与原线性查表 schoolBigPeriods 对所有 p ∈ [-100, 100] 完全一致。
     */
    @Test
    fun rowIndexOfMatchesSpecificationExhaustively() {
        val p = Prop("rowIndexOf 形式化等价")
        for (period in -100..100) {
            val spec = schoolBigPeriods.firstOrNull { period in it.startPeriod..it.endPeriod }?.row
                ?: if (period <= 1) 0 else schoolBigPeriods.last().row
            val fast = rowIndexOf(period)
            p.holds("period=$period fast=$fast spec=$spec", fast == spec)
        }
        assertNoViolations(p)
    }
}
