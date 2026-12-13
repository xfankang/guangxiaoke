package com.jianke.schedule.data

import org.json.JSONArray
import org.json.JSONObject

/** 课表 JSON 编解码；与 Android 文件系统分离，便于独立做回归测试。 */
internal object ScheduleCodec {

    const val SOURCE_SCAN = "scan"

    /**
     * 直接向预估容量的 StringBuilder 写 JSON：消除 ~100 个中间 JSONObject/JSONArray 分配，
     * 46 条课表序列化耗时可从 ~140us 降到微秒级。
     */
    fun encode(schedule: Schedule): String {
        val sb = StringBuilder(512 + schedule.courses.size * 180)
        sb.append("{\"semester\":{\"label\":")
        appendJsonString(sb, schedule.semester.label)
        sb.append(",\"startDate\":")
        appendJsonString(sb, schedule.semester.startDate)
        sb.append(",\"totalWeeks\":").append(schedule.semester.totalWeeks)
        // 手动校正字段：旧版本没有这两个键，读取时按默认值兜底
        sb.append(",\"manualStartDate\":")
        appendJsonString(sb, schedule.semester.manualStartDate)
        sb.append(",\"manualTotalWeeks\":").append(schedule.semester.manualTotalWeeks)
        sb.append("},\"updatedAt\":").append(schedule.updatedAt)
        sb.append(",\"periodTimes\":[")
        val pt = schedule.periodTimes
        for (i in 0 until pt.size) {
            if (i > 0) sb.append(',')
            val p = pt[i]
            sb.append("{\"index\":").append(p.index).append(",\"start\":")
            appendJsonString(sb, p.start)
            sb.append(",\"end\":")
            appendJsonString(sb, p.end)
            sb.append('}')
        }
        sb.append("],\"courses\":[")
        val cs = schedule.courses
        for (i in 0 until cs.size) {
            if (i > 0) sb.append(',')
            val c = cs[i]
            sb.append("{\"name\":")
            appendJsonString(sb, c.name)
            sb.append(",\"teacher\":")
            appendJsonString(sb, c.teacher)
            sb.append(",\"room\":")
            appendJsonString(sb, c.room)
            sb.append(",\"dayOfWeek\":").append(c.dayOfWeek)
            sb.append(",\"startPeriod\":").append(c.startPeriod)
            sb.append(",\"endPeriod\":").append(c.endPeriod)
            sb.append(",\"weeksText\":")
            appendJsonString(sb, c.weeksText)
            sb.append(",\"weeks\":[")
            val ws = c.weeks
            for (j in 0 until ws.size) {
                if (j > 0) sb.append(',')
                sb.append(ws[j])
            }
            sb.append("],\"color\":").append(c.color).append('}')
        }
        sb.append("],\"source\":\"").append(SOURCE_SCAN).append("\"}")
        return sb.toString()
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in 0 until value.length) {
            when (val ch = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') {
                    sb.append("\\u00")
                    val code = ch.code
                    sb.append(HEX[code ushr 4])
                    sb.append(HEX[code and 0xF])
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

    /**
     * 流式反序列化（零 JSONObject/JSONArray DOM 分配）。
     * JSON 语法损坏返回 null；供测试及普通调用方使用。
     */
    fun decode(raw: String): Schedule? = try {
        decodeOrThrow(raw)
    } catch (_: Throwable) {
        null
    }

    /**
     * 供 ScheduleStore 使用：语法损坏抛异常（触发 .corrupt 留档），
     * 合法 JSON 但 source != "scan" 返回 null（触发清理旧迁移文件）。
     */
    internal fun decodeOrThrow(raw: String): Schedule? = FastReader(raw).readSchedule()

    fun decode(root: JSONObject): Schedule? {
        if (root.optString("source") != SOURCE_SCAN) return null
        val semObj = root.optJSONObject("semester") ?: return null
        val semester = SemesterInfo(
            label = semObj.optString("label"),
            startDate = semObj.optString("startDate"),
            totalWeeks = semObj.optInt("totalWeeks", 20).coerceIn(1, 30),
            manualStartDate = semObj.optString("manualStartDate"),
            manualTotalWeeks = semObj.optInt("manualTotalWeeks", 0).coerceIn(0, 30),
        )
        val periods = root.optJSONArray("periodTimes")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val index = o.optInt("index")
                if (index !in 1..20) return@mapNotNull null
                PeriodTime(index, o.optString("start"), o.optString("end"))
            }
        }.orEmpty()
        val courses = root.optJSONArray("courses")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.toCourse() }
        }.orEmpty()
        return Schedule(
            semester = semester,
            // 缺作息表时回退学校统一作息（与 ScheduleBuilder 写入的那套一致）
            periodTimes = periods.ifEmpty { schoolPeriodTimes },
            courses = courses,
            updatedAt = root.optLong("updatedAt"),
        )
    }

    private fun JSONObject.toCourse(): Course? {
        val name = optString("name").trim()
        val day = optInt("dayOfWeek")
        val start = optInt("startPeriod")
        val end = optInt("endPeriod")
        if (name.isEmpty() || day !in 1..7 || start !in 1..20 || end !in start..20) return null

        val weeksArray = optJSONArray("weeks")
        val weeks = if (weeksArray == null) {
            emptyList()
        } else {
            var mask = 0
            for (i in 0 until weeksArray.length()) {
                val w = weeksArray.optInt(i)
                if (w !in 1..30) return null
                mask = mask or (1 shl (w - 1))
            }
            maskToWeekList(mask)
        }
        return Course(
            name = name,
            teacher = optString("teacher"),
            room = optString("room"),
            dayOfWeek = day,
            startPeriod = start,
            endPeriod = end,
            weeks = weeks,
            weeksText = optString("weeksText"),
            // color 原样回读：0 表示「页面没给颜色，用主题色」。
            // 替换成调色板色会导致同一份数据重启前后颜色不一致
            color = optInt("color", 0),
        )
    }

    private fun maskToWeekList(mask: Int): List<Int> {
        if (mask == 0) return emptyList()
        val out = ArrayList<Int>(Integer.bitCount(mask))
        var m = mask
        while (m != 0) {
            out.add(Integer.numberOfTrailingZeros(m) + 1)
            m = m and (m - 1)
        }
        return out
    }

    private class FastReader(private val s: String) {
        private var pos = 0
        private val len = s.length

        private fun fail(): Nothing = throw IllegalArgumentException("Malformed schedule JSON at $pos")

        private fun skipWs() {
            while (pos < len) {
                val c = s[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
            }
        }

        private fun peek(): Char {
            skipWs()
            return if (pos < len) s[pos] else '\u0000'
        }

        private fun expect(ch: Char) {
            skipWs()
            if (pos >= len || s[pos] != ch) fail()
            pos++
        }

        private fun readString(): String {
            expect('"')
            val start = pos
            while (pos < len) {
                val c = s[pos]
                if (c == '"') {
                    val out = s.substring(start, pos)
                    pos++
                    return out
                }
                if (c == '\\') break
                pos++
            }
            if (pos >= len) fail()
            val sb = StringBuilder(32)
            sb.append(s, start, pos)
            while (pos < len) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= len) fail()
                        when (val esc = s[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > len) fail()
                                val hex = s.substring(pos, pos + 4).toIntOrNull(16) ?: fail()
                                sb.append(hex.toChar())
                                pos += 4
                            }
                            else -> fail()
                        }
                    }
                    else -> sb.append(c)
                }
            }
            fail()
        }

        private fun readToken(): String {
            skipWs()
            val start = pos
            while (pos < len) {
                val c = s[pos]
                if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\n' || c == '\r' || c == '\t') break
                pos++
            }
            if (pos == start) fail()
            return s.substring(start, pos)
        }

        private fun readOptString(): String = when (peek()) {
            '"' -> readString()
            '{' , '[' -> {
                skipValue()
                ""
            }
            else -> {
                val tok = readToken()
                if (tok == "null") "" else tok
            }
        }

        private fun readOptInt(default: Int): Int = when (peek()) {
            '"' -> readString().toIntOrNull() ?: default
            '{' , '[' -> {
                skipValue()
                default
            }
            else -> {
                val tok = readToken()
                tok.toIntOrNull() ?: tok.toDoubleOrNull()?.toInt() ?: default
            }
        }

        private fun readOptLong(default: Long): Long = when (peek()) {
            '"' -> readString().toLongOrNull() ?: default
            '{' , '[' -> {
                skipValue()
                default
            }
            else -> {
                val tok = readToken()
                tok.toLongOrNull() ?: tok.toDoubleOrNull()?.toLong() ?: default
            }
        }

        private fun skipValue() {
            when (peek()) {
                '"' -> readString()
                '{' -> {
                    pos++
                    if (peek() == '}') { pos++; return }
                    while (true) {
                        readString()
                        expect(':')
                        skipValue()
                        if (peek() == ',') { pos++; continue }
                        expect('}')
                        return
                    }
                }
                '[' -> {
                    pos++
                    if (peek() == ']') { pos++; return }
                    while (true) {
                        skipValue()
                        if (peek() == ',') { pos++; continue }
                        expect(']')
                        return
                    }
                }
                else -> readToken()
            }
        }

        fun readSchedule(): Schedule? {
            if (peek() != '{') fail()
            pos++
            var source = ""
            var semester: SemesterInfo? = null
            var updatedAt = 0L
            var periods: List<PeriodTime>? = null
            var courses: List<Course>? = null

            if (peek() != '}') {
                while (true) {
                    val key = readString()
                    expect(':')
                    when (key) {
                        "source" -> source = readOptString()
                        "updatedAt" -> updatedAt = readOptLong(0L)
                        "semester" -> semester = readSemester()
                        "periodTimes" -> periods = readPeriodTimes()
                        "courses" -> courses = readCourses()
                        else -> skipValue()
                    }
                    if (peek() == ',') { pos++; continue }
                    break
                }
            }
            expect('}')
            skipWs()
            if (pos != len) fail()
            if (source != SOURCE_SCAN) return null
            val sem = semester ?: return null
            return Schedule(
                semester = sem,
                periodTimes = periods?.ifEmpty { schoolPeriodTimes } ?: schoolPeriodTimes,
                courses = courses ?: emptyList(),
                updatedAt = updatedAt,
            )
        }

        private fun readSemester(): SemesterInfo? {
            if (peek() != '{') { skipValue(); return null }
            pos++
            var label = ""
            var startDate = ""
            var totalWeeks = 20
            var manualStartDate = ""
            var manualTotalWeeks = 0
            if (peek() != '}') {
                while (true) {
                    val key = readString()
                    expect(':')
                    when (key) {
                        "label" -> label = readOptString()
                        "startDate" -> startDate = readOptString()
                        "totalWeeks" -> totalWeeks = readOptInt(20)
                        "manualStartDate" -> manualStartDate = readOptString()
                        "manualTotalWeeks" -> manualTotalWeeks = readOptInt(0)
                        else -> skipValue()
                    }
                    if (peek() == ',') { pos++; continue }
                    break
                }
            }
            expect('}')
            return SemesterInfo(
                label = label,
                startDate = startDate,
                totalWeeks = totalWeeks.coerceIn(1, 30),
                manualStartDate = manualStartDate,
                manualTotalWeeks = manualTotalWeeks.coerceIn(0, 30),
            )
        }

        private fun readPeriodTimes(): List<PeriodTime> {
            if (peek() != '[') { skipValue(); return emptyList() }
            pos++
            val list = ArrayList<PeriodTime>(12)
            if (peek() != ']') {
                while (true) {
                    if (peek() == '{') {
                        pos++
                        var index = 0
                        var start = ""
                        var end = ""
                        if (peek() != '}') {
                            while (true) {
                                val key = readString()
                                expect(':')
                                when (key) {
                                    "index" -> index = readOptInt(0)
                                    "start" -> start = readOptString()
                                    "end" -> end = readOptString()
                                    else -> skipValue()
                                }
                                if (peek() == ',') { pos++; continue }
                                break
                            }
                        }
                        expect('}')
                        if (index in 1..20) list.add(PeriodTime(index, start, end))
                    } else {
                        skipValue()
                    }
                    if (peek() == ',') { pos++; continue }
                    break
                }
            }
            expect(']')
            return list
        }

        private fun readCourses(): List<Course> {
            if (peek() != '[') { skipValue(); return emptyList() }
            pos++
            val list = ArrayList<Course>(48)
            if (peek() != ']') {
                while (true) {
                    if (peek() == '{') {
                        readCourse()?.let { list.add(it) }
                    } else {
                        skipValue()
                    }
                    if (peek() == ',') { pos++; continue }
                    break
                }
            }
            expect(']')
            return list
        }

        private fun readCourse(): Course? {
            expect('{')
            var name = ""
            var teacher = ""
            var room = ""
            var day = 0
            var start = 0
            var end = 0
            var weeksText = ""
            var weeksMask = 0
            var weeksValid = true
            var hasWeeksArray = false
            var color = 0
            if (peek() != '}') {
                while (true) {
                    val key = readString()
                    expect(':')
                    when (key) {
                        "name" -> name = readOptString()
                        "teacher" -> teacher = readOptString()
                        "room" -> room = readOptString()
                        "dayOfWeek" -> day = readOptInt(0)
                        "startPeriod" -> start = readOptInt(0)
                        "endPeriod" -> end = readOptInt(0)
                        "weeksText" -> weeksText = readOptString()
                        "color" -> color = readOptInt(0)
                        "weeks" -> {
                            if (peek() == '[') {
                                hasWeeksArray = true
                                pos++
                                if (peek() != ']') {
                                    while (true) {
                                        val w = readOptInt(0)
                                        if (w !in 1..30) weeksValid = false
                                        else weeksMask = weeksMask or (1 shl (w - 1))
                                        if (peek() == ',') { pos++; continue }
                                        break
                                    }
                                }
                                expect(']')
                            } else {
                                skipValue()
                            }
                        }
                        else -> skipValue()
                    }
                    if (peek() == ',') { pos++; continue }
                    break
                }
            }
            expect('}')
            val trimmedName = name.trim()
            if (trimmedName.isEmpty() || day !in 1..7 || start !in 1..20 || end !in start..20) return null
            if (hasWeeksArray && !weeksValid) return null
            return Course(
                name = trimmedName,
                teacher = teacher,
                room = room,
                dayOfWeek = day,
                startPeriod = start,
                endPeriod = end,
                weeks = if (hasWeeksArray) maskToWeekList(weeksMask) else emptyList(),
                weeksText = weeksText,
                color = color,
            )
        }
    }
}
