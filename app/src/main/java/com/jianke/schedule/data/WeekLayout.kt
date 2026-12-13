package com.jianke.schedule.data

/** 一门课在课表格子里的摆放位置。 */
data class PlacedCourse(
    val course: Course,
    val startRow: Int,
    val endRow: Int,
    val lane: Int,
    val lanes: Int,
)

/**
 * 第 n 小节落在第几大节（0 起）。
 *
 * 越界的脏数据（解析层允许 q 到 15、节次到 20）不能落回第 0 行：
 * 那会压在 1-2 节的课上。夹到最近的一行——小于 1 归第 0 行，大于 10 归最后一行（晚上）。
 */
fun rowIndexOf(period: Int): Int = ((period - 1) shr 1).coerceIn(0, LAST_ROW)

private const val ROW_COUNT = 5
private const val LAST_ROW = ROW_COUNT - 1

/**
 * 计算某一天所有课程的摆放位置（O(n) 按 5 大节行分桶 + 车道分配）。
 *
 * 正常情况下一天里不会有时间重叠的课，此时每门课都独占整列（lanes = 1），
 * 渲染结果和「直接按天画」完全一样。
 *
 * 但重叠是真实存在的（选课冲突、重修撞课、实践环节压着正常课），
 * 一旦重叠就必须并排显示，否则两门课的格子叠在一起、文字糊成一团。
 *
 * 注意：按输入数组下标记录车道，不用 HashMap<Course, Int>——同名同节次的
 * 重复 Course 值相等，用 Map 会把前一门的键覆盖掉，导致两门课落进同一车道重叠。
 */
fun layoutDay(dayCourses: List<Course>): List<PlacedCourse> {
    val n = dayCourses.size
    if (n == 0) return emptyList()
    if (n == 1) {
        val c = dayCourses[0]
        val s = rowIndexOf(c.startPeriod)
        val e = maxOf(s, rowIndexOf(c.endPeriod))
        return listOf(PlacedCourse(c, s, e, lane = 0, lanes = 1))
    }

    // 所有 startRow/endRow 都落在 0..4，用 5 个桶按 (startRow, endRow) 线性排序
    val starts = IntArray(n)
    val ends = IntArray(n)
    val bucketCounts = IntArray(ROW_COUNT * ROW_COUNT)
    for (idx in 0 until n) {
        val c = dayCourses[idx]
        val s = rowIndexOf(c.startPeriod)
        val e = maxOf(s, rowIndexOf(c.endPeriod))
        starts[idx] = s
        ends[idx] = e
        bucketCounts[s * ROW_COUNT + e]++
    }
    val bucketOffsets = IntArray(ROW_COUNT * ROW_COUNT)
    var running = 0
    for (b in 0 until bucketCounts.size) {
        bucketOffsets[b] = running
        running += bucketCounts[b]
    }
    val order = IntArray(n)
    for (idx in 0 until n) {
        val b = starts[idx] * ROW_COUNT + ends[idx]
        order[bucketOffsets[b]++] = idx
    }

    val out = ArrayList<PlacedCourse>(n)
    val lanes = IntArray(n)
    // 5 个链表队列，按「已占用车道当前最晚结束行 r ∈ 0..4」分桶，O(1) 弹出最早结束的车道
    val headByEnd = IntArray(ROW_COUNT) { -1 }
    val nextLane = IntArray(n) { -1 }

    var i = 0
    while (i < n) {
        val firstIdx = order[i]
        var maxEnd = ends[firstIdx]
        var j = i + 1
        while (j < n && starts[order[j]] <= maxEnd) {
            val e = ends[order[j]]
            if (e > maxEnd) maxEnd = e
            j++
        }

        headByEnd.fill(-1)
        var laneCount = 0
        for (k in i until j) {
            val idx = order[k]
            val s = starts[idx]
            val e = ends[idx]
            var picked = -1
            for (r in 0 until s) {
                val h = headByEnd[r]
                if (h >= 0) {
                    picked = h
                    headByEnd[r] = nextLane[h]
                    break
                }
            }
            if (picked < 0) picked = laneCount++
            nextLane[picked] = headByEnd[e]
            headByEnd[e] = picked
            lanes[idx] = picked
        }

        for (k in i until j) {
            val idx = order[k]
            out.add(
                PlacedCourse(
                    course = dayCourses[idx],
                    startRow = starts[idx],
                    endRow = ends[idx],
                    lane = lanes[idx],
                    lanes = laneCount,
                ),
            )
        }
        i = j
    }
    return out
}
