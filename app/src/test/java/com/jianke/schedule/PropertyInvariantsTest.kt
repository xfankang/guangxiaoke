package com.jianke.schedule

import com.jianke.schedule.data.ApiValidator
import com.jianke.schedule.data.Course
import com.jianke.schedule.data.CourseColors
import com.jianke.schedule.data.CourseSessions
import com.jianke.schedule.data.MobileDomParser
import com.jianke.schedule.data.PeriodTime
import com.jianke.schedule.data.Schedule
import com.jianke.schedule.data.ScheduleCodec
import com.jianke.schedule.data.ScheduleMerger
import com.jianke.schedule.data.ScheduleWeek
import com.jianke.schedule.data.SemesterInfo
import com.jianke.schedule.data.UpdateChecker
import com.jianke.schedule.data.WidgetLayout
import com.jianke.schedule.data.ZfsoftParser
import com.jianke.schedule.data.layoutDay
import com.jianke.schedule.data.nextWidgetRefreshAt
import com.jianke.schedule.data.rowIndexOf
import com.jianke.schedule.data.schoolPeriodTimes
import com.jianke.schedule.data.widgetDay
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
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
            val decoded = ScheduleCodec.decode(JSONObject(ScheduleCodec.encode(schedule)))
            p.holds("n=$n 往返不等：\n  原=" + schedule + "\n  回=" + decoded, decoded == schedule)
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
            val once = ScheduleCodec.decode(JSONObject(ScheduleCodec.encode(schedule)))
                ?: return@repeat
            val twice = ScheduleCodec.decode(JSONObject(ScheduleCodec.encode(once)))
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
            val n = rnd.nextInt(0, 7)
            val courses = (0 until n).map { i ->
                val start = rnd.nextInt(1, 21)
                val end = rnd.nextInt(start, 21)
                Course(
                    name = "c$i", teacher = "", room = "", dayOfWeek = 1,
                    startPeriod = start, endPeriod = end, weeks = emptyList(), weeksText = "",
                )
            }
            val placed = layoutDay(courses)

            p.holds("课程数 $n 返回 ${placed.size}", placed.size == courses.size)
            p.holds("课程重复/丢失", placed.map { it.course }.sortedBy { it.name } == courses.sortedBy { it.name })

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
}
