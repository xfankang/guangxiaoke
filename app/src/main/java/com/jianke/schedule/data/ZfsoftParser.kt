package com.jianke.schedule.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 正方教务（jwglxt）课表数据解析。
 *
 * 不同学校的正方版本字段略有差异，所以这里对字段名做了容错：
 * 只要能拿到 kbList / 课表 JSON，就尽量解析出来。
 */
object ZfsoftParser {

    /**
     * 从任意一段 JSON 文本里提取课程列表；解析不出来返回 null。
     *
     * @param bigPeriodMode 接口里的 jcs 如果用的是「大节」编号（1~5），
     *        需要换算成小节（第 n 大节 = 第 2n-1 ~ 2n 小节）。
     */
    fun parseCourses(raw: String, bigPeriodMode: Boolean = false): List<Course>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return try {
            when {
                trimmed.startsWith("[") -> parseCourseArray(JSONArray(trimmed), bigPeriodMode)
                trimmed.startsWith("{") -> parseCourseObject(JSONObject(trimmed), bigPeriodMode)
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 从返回里把所有「课程记录数组」都读出来。
     *
     * 之前只读 kbList，结果漏了 2 门课——接口里其实还有别的列表（sjkList 等），
     * 所以这里改成：遍历顶层所有数组，凡是元素带课程名 + 星期的就当课表记录解析。
     * 首选的 kbList 依然优先。
     */
    private fun parseCourseObject(obj: JSONObject, bigPeriodMode: Boolean): List<Course>? {
        val preferred = listOf("kbList", "kbListXq", "courses", "list", "rows")
        val out = ArrayList<Course>()
        val seen = HashSet<String>()

        fun take(arr: JSONArray?) {
            if (arr == null) return
            for (c in parseCourseArray(arr, bigPeriodMode)) {
                val key = c.name + "|" + c.dayOfWeek + "|" + c.startPeriod + "|" + c.endPeriod +
                    "|" + c.weeks.joinToString(",")
                if (seen.add(key)) out.add(c)
            }
        }

        for (k in preferred) take(obj.optJSONArray(k))
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k in preferred) continue
            val arr = obj.optJSONArray(k) ?: continue
            if (!looksLikeCourseList(arr)) continue
            take(arr)
        }
        return out.ifEmpty { null }
    }

    /** 数组里有没有「带课名 + 星期 + 节次」的对象——用来识别哪个数组是课表。 */
    private fun looksLikeCourseList(arr: JSONArray): Boolean {
        for (i in 0 until minOf(arr.length(), 5)) {
            val o = arr.optJSONObject(i) ?: continue
            val hasName = firstString(o, "kcmc", "courseName", "kcname", "kcmcBz") != null
            val hasDay = o.has("xqj") || o.has("xingqi") || o.has("dayOfWeek") || o.has("xq")
            val hasPeriod = o.has("jcs") || o.has("jcsText") || o.has("jc") || o.has("periods")
            if (hasName && hasDay && hasPeriod) return true
        }
        return false
    }

    private fun parseCourseArray(arr: JSONArray, bigPeriodMode: Boolean): List<Course> {
        val out = ArrayList<Course>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = firstString(o, "kcmc", "courseName", "kcname", "kcmcBz") ?: continue
            val day = firstInt(o, "xqj", "xingqi", "dayOfWeek", "xq") ?: continue
            val periods = parsePeriods(firstString(o, "jcs", "jcsText", "jc", "periods"))
                ?: continue
            // 大节编号 -> 小节：第 n 大节 = 2n-1 ~ 2n 小节。
            // 加倍后必须夹回可存储范围（1..20）：encode 不校验、decode 校验，
            // 越界的记录落盘后再读会被静默拒收（v4.3.7 的丢课事故同一类）。
            val firstPeriod = (if (bigPeriodMode) periods.first * 2 - 1 else periods.first)
                .coerceIn(1, MAX_PERIOD)
            val lastPeriod = (if (bigPeriodMode) periods.second * 2 else periods.second)
                .coerceIn(firstPeriod, MAX_PERIOD)
            // 周次字段各版本不一样：正方标准是 zcd，但这个学校 sjkList 用的是 qsjsz，
            // 必须都试一遍；否则会走到「空 -> 每周都有」的兜底，把整张课表搞乱。
            val weeksText = firstString(
                o,
                "zcd",
                "zcmc",
                "qsjsz",
                "zc",
                "zcdText",
                "zcstr",
                "weeks",
            ).orEmpty()
            val weeks = parseWeeks(weeksText)
            out.add(
                Course(
                    name = name,
                    teacher = firstString(o, "xm", "teacher", "jsxm").orEmpty(),
                    room = firstString(o, "cdmc", "room", "jsmc", "cdmcId").orEmpty(),
                    dayOfWeek = day,
                    startPeriod = firstPeriod,
                    endPeriod = lastPeriod,
                    weeks = weeks,
                    weeksText = weeksText,
                    color = CourseColors.of(name),
                ),
            )
        }
        return out
    }

    private fun firstString(o: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.optString(k, "").trim()
            if (v.isNotEmpty() && v != "null") return v
        }
        return null
    }

    private fun firstInt(o: JSONObject, vararg keys: String): Int? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.optString(k, "")
            val n = v.toIntOrNull() ?: continue
            if (n in 1..7) return n
        }
        return null
    }

    /**
     * 结束节次的统一上限，与存储层（ScheduleCodec 按 1~20 校验）保持一致。
     * 大节编号加倍最坏能算出 40 节，不夹住的话落盘再回读时这门课会被静默拒收。
     */
    private const val MAX_PERIOD = 20

    /** "1-2" / "3" / "1-2节" -> 1..2 / 3..3（单遍字符扫描，零正则/列表分配）。 */
    fun parsePeriods(text: String?): Pair<Int, Int>? {
        if (text.isNullOrBlank()) return null
        val len = text.length
        var start = 0
        var end = 0
        var found = 0
        var i = 0
        while (i < len) {
            val ch = text[i]
            if (ch in '0'..'9') {
                var num = 0
                var overflow = false
                while (i < len && text[i] in '0'..'9') {
                    val d = text[i] - '0'
                    if (num > (Int.MAX_VALUE - d) / 10) overflow = true
                    else num = num * 10 + d
                    i++
                }
                if (!overflow && num > 0) {
                    if (found == 0) {
                        start = num
                        found = 1
                    } else if (found == 1) {
                        end = num
                        found = 2
                        break
                    }
                }
            } else {
                i++
            }
        }
        if (found == 0) return null
        if (found == 1) end = start
        if (start !in 1..20 || end !in 1..20) return null
        return if (start <= end) start to end else end to start
    }

    /**
     * 解析周次文本，支持：
     *   "1-16周"  "1-16周(单)"  "1-16周(双)"  "3-5,7-9周"  "1,2,3周"  "1-16"
     *
     * 用 32 位位掩码单遍扫描（1..30 周恰好放进一个 Int）：消除 replace/split/Regex/TreeSet
     * 与整数装箱开销，热路径提速数十倍。
     */
    fun parseWeeks(text: String): List<Int> {
        if (text.isBlank()) return ALL_TWENTY_WEEKS
        var mask = 0
        val len = text.length
        var i = 0
        while (i < len) {
            var hasNonWs = false
            var odd = false
            var even = false
            var from = 0
            var to = 0
            var numCount = 0
            while (i < len) {
                val ch = text[i]
                if (ch == ',' || ch == '，' || ch == '、') {
                    i++
                    break
                }
                if (!ch.isWhitespace() && ch != '第') hasNonWs = true
                when {
                    ch in '0'..'9' -> {
                        var num = 0
                        var overflow = false
                        while (i < len && text[i] in '0'..'9') {
                            val d = text[i] - '0'
                            if (num > (Int.MAX_VALUE - d) / 10) overflow = true
                            else num = num * 10 + d
                            i++
                        }
                        if (!overflow && num > 0) {
                            if (numCount == 0) {
                                from = num
                                numCount = 1
                            } else if (numCount == 1) {
                                to = num
                                numCount = 2
                            }
                        }
                    }
                    ch == '单' || ch == '奇' -> {
                        odd = true
                        i++
                    }
                    ch == '双' || ch == '偶' -> {
                        even = true
                        i++
                    }
                    else -> i++
                }
            }
            if (!hasNonWs) continue
            if (numCount == 0) return emptyList()
            if (numCount == 1) to = from
            val lo = maxOf(1, minOf(from, to))
            val hi = minOf(30, maxOf(from, to))
            if (lo <= hi) {
                var rangeMask = ((1 shl (hi - lo + 1)) - 1) shl (lo - 1)
                if (odd != even) {
                    rangeMask = rangeMask and (if (odd) ODD_WEEKS_MASK else EVEN_WEEKS_MASK)
                }
                mask = mask or rangeMask
            }
        }
        val count = Integer.bitCount(mask)
        if (count == 0) return emptyList()
        val out = ArrayList<Int>(count)
        var m = mask
        while (m != 0) {
            val bit = Integer.numberOfTrailingZeros(m)
            out.add(bit + 1)
            m = m and (m - 1)
        }
        return out
    }

    private val ALL_TWENTY_WEEKS: List<Int> = (1..20).toList()
    private const val ODD_WEEKS_MASK: Int = 0x15555555 // 奇数周 bit0,2,4,...,28 (周 1,3,...,29)
    private const val EVEN_WEEKS_MASK: Int = 0x2AAAAAAA // 偶数周 bit1,3,5,...,29 (周 2,4,...,30)
}
