package com.jianke.schedule.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.jianke.schedule.data.ClassNow
import com.jianke.schedule.data.Course
import com.jianke.schedule.data.CourseSessions
import com.jianke.schedule.data.Schedule
import com.jianke.schedule.data.currentClassState
import com.jianke.schedule.data.layoutDay
import com.jianke.schedule.data.ongoingCourseOf
import com.jianke.schedule.data.schoolBigPeriods
import com.jianke.schedule.data.ScheduleWeek
import com.jianke.schedule.data.WidgetRowStatus
import com.jianke.schedule.data.rowStatusOf
import com.jianke.schedule.data.schoolLessonTimes
import java.util.IdentityHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.ChevronBackward
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.icon.extended.Weeks
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

private val DAY_LABELS = listOf("一", "二", "三", "四", "五", "六", "日")
private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
private val ROW_COUNT = schoolBigPeriods.size
private const val MODE_WEEK = 0
private const val MODE_TODAY = 1
private const val MODE_UPDATE = 2

// 课表超过这么多天没更新就提醒一次（学校可能临时调课）
private const val STALE_DAYS = 7

/**
 * 提醒用户定期更新课表。
 *
 * 教务系统不会推送调课通知，而登录有验证码、CAS 票据一次性，
 * App 没法在后台自动重登，所以只能靠用户自己隔段时间点一次更新。
 */
const val UPDATE_WARNING = "由于无法实现实时更新课表，为了防止学校临时更改课表导致的课表不准确，" +
    "建议同学们一周至少更新一次课表，保持课表的准确性！！！"

@Composable
fun HomeScreen(
    schedule: Schedule?,
    contentPadding: PaddingValues,
    /** 周课表是否显示周末两列；今日课程不受影响（永远显示真实的今天）。 */
    showWeekend: Boolean,
    /** 开发者模式：开启后浮窗才显示「同一门课的其他时段」等排查信息。 */
    developerMode: Boolean,
    onImport: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(MODE_WEEK) }
    val totalWeeks = (schedule?.semester?.effectiveTotalWeeks ?: 1).coerceAtLeast(1)
    // 当前周每天重算一次：进程跨周日午夜存活时（schedule 对象没变）也要翻到新的一周，
    // 否则「今日课程」还停留在上周的课，而日期高亮用的是新鲜的今天 —— 两套时间源打架
    val todayEpochDay = LocalDate.now().toEpochDay()
    val currentWeek = remember(schedule, todayEpochDay) {
        schedule?.let { ScheduleWeek.currentWeekOf(it, LocalDate.now()) } ?: 1
    }
    val pagerState = rememberPagerState(
        initialPage = (currentWeek - 1).coerceIn(0, totalWeeks - 1),
    ) { totalWeeks }
    val scope = rememberCoroutineScope()

    LaunchedEffect(schedule, totalWeeks) {
        val target = (currentWeek - 1).coerceIn(0, totalWeeks - 1)
        if (pagerState.currentPage != target) pagerState.scrollToPage(target)
    }

    var selectedCourse by remember { mutableStateOf<Course?>(null) }
    // 同一门课（课名+教师相同）的其他时段：教务常把一门课拆成多条记录，
    // 浮窗里一起列出来，用户才不会以为「周次解析错了」
    var selectedOtherSessions by remember { mutableStateOf<List<Course>>(emptyList()) }
    var anchorRect by remember { mutableStateOf<Rect?>(null) }
    var lastDismissAt by remember { mutableStateOf(0L) }
    // 浮窗出入动画的开关：与 selectedCourse 分开管理，关闭时先播退出动画再移除浮层
    var detailVisible by remember { mutableStateOf(false) }

    // 「正在进行」高亮用的当前时刻：30 秒一跳，与「今日课程」的倒计时口径一致。
    // 退到后台后不再唤醒（与 4.3.11 给今日课程加的是同一套生命周期保护），
    // 回前台立刻补一次，避免高亮停在切出去那一刻的旧状态。
    val highlightLifecycle = LocalLifecycleOwner.current.lifecycle
    var clockNow by remember { mutableStateOf(LocalTime.now()) }
    LaunchedEffect(highlightLifecycle) {
        while (true) {
            delay(30_000L)
            if (highlightLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                clockNow = LocalTime.now()
            }
        }
    }
    DisposableEffect(highlightLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) clockNow = LocalTime.now()
        }
        highlightLifecycle.addObserver(observer)
        onDispose { highlightLifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // 顶部让开玻璃顶栏；周视图的格子仍与玻璃保持间距（可读性优先）
            .padding(top = contentPadding.calculateTopPadding()),
    ) {
        if (schedule == null) {
            EmptyState(onImport = onImport, contentPadding = contentPadding)
        } else {
            ModeTabs(tab = tab, onTabChange = { tab = it })
            StaleHint(updatedAt = schedule.updatedAt, onImport = onImport)
            // 三个模块与主页面三屏共用同一套过渡（screenTransition）：
            // 先淡出再淡入 + 轻微上移，模块切换不再硬切
            AnimatedContent(
                targetState = tab,
                transitionSpec = { screenTransition() },
                modifier = Modifier.weight(1f),
                label = "homeMode",
            ) { mode ->
                when (mode) {
                    MODE_WEEK -> Column(modifier = Modifier.fillMaxSize()) {
                        val shownWeek = pagerState.currentPage + 1
                        val dayCount = if (showWeekend) 7 else 5
                        val dates = remember(schedule.semester.effectiveStartDate, shownWeek, dayCount) {
                            ScheduleWeek.weekDatesOf(schedule.semester.effectiveStartDate, shownWeek).take(dayCount)
                        }
                        val weekCourses = remember(schedule, shownWeek, dayCount) {
                            schedule.coursesOfWeek(shownWeek).filter { it.dayOfWeek <= dayCount }
                        }
                        WeekNavBar(
                            week = shownWeek,
                            totalWeeks = totalWeeks,
                            isCurrent = shownWeek == currentWeek,
                            dateRange = dateRangeOf(dates),
                            courseCount = weekCourses.size,
                            onPrev = {
                                scope.launch {
                                    pagerState.animateScrollToPage((pagerState.currentPage - 1).coerceAtLeast(0))
                                }
                            },
                            onNext = {
                                scope.launch {
                                    pagerState.animateScrollToPage(
                                        (pagerState.currentPage + 1).coerceAtMost(totalWeeks - 1),
                                    )
                                }
                            },
                            onToday = {
                                scope.launch {
                                    pagerState.animateScrollToPage((currentWeek - 1).coerceIn(0, totalWeeks - 1))
                                }
                            },
                        )
                        DayHeader(dates = dates, isCurrentWeek = shownWeek == currentWeek)
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                // 周视图格子不让它钻进 Dock 底下（课不被玻璃压住）
                                .padding(bottom = contentPadding.calculateBottomPadding()),
                        ) { page ->
                            val pageCourses = remember(schedule, page, dayCount) {
                                schedule.coursesOfWeek(page + 1).filter { it.dayOfWeek <= dayCount }
                            }
                            WeekGrid(
                                courses = pageCourses,
                                dayCount = dayCount,
                                highlight = if (detailVisible) selectedCourse else null,
                                // 「正在进行」那节课：只在当前周的页面上高亮，翻到别周没有「现在」
                                ongoing = ongoingCourseOf(
                                    weekCourses = pageCourses,
                                    week = page + 1,
                                    currentWeek = currentWeek,
                                    today = LocalDate.now(),
                                    now = clockNow,
                                ),
                                onCourseClick = { course, rect ->
                                    val now = System.currentTimeMillis()
                                    // 浮层是独立窗口：点外面时它会先被关掉，这一次触摸就不能再当成
                                    // 「点课程」而把浮层又打开（否则同一个位置会反复弹）。
                                    if (now - lastDismissAt < 320L) {
                                        lastDismissAt = 0L
                                    } else if (selectedCourse == course && detailVisible) {
                                        // 再点同一门课：浮窗播放收起动画
                                        detailVisible = false
                                    } else {
                                        selectedCourse = course
                                        // 「其他时段」属于排查信息，只有开发者模式才显示；
                                        // 普通用户只看当前这一条排课记录，界面更清爽
                                        selectedOtherSessions = if (developerMode) {
                                            CourseSessions
                                                .sessionsOf(schedule, course)
                                                .filter { it != course }
                                        } else {
                                            emptyList()
                                        }
                                        anchorRect = rect
                                        detailVisible = true
                                    }
                                },
                            )
                        }
                    }
                    MODE_TODAY -> TodayTimeline(
                        schedule = schedule,
                        week = currentWeek,
                        bottomPad = contentPadding.calculateBottomPadding(),
                        modifier = Modifier.fillMaxSize(),
                    )
                    else -> UpdatePage(
                        updatedAt = schedule.updatedAt,
                        onImport = onImport,
                        bottomPad = contentPadding.calculateBottomPadding(),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    val course = selectedCourse
    val rect = anchorRect
    if (course != null && rect != null) {
        Popup(
            popupPositionProvider = CoursePopupPositionProvider(rect),
            onDismissRequest = {
                // 点外面：先播收起动画，播完再移除浮层（见下方 LaunchedEffect）
                detailVisible = false
                lastDismissAt = System.currentTimeMillis()
            },
            // focusable = true：点浮层外面时由浮层窗口吃掉这次触摸并关闭，
            // 不会「穿透」到底下的课程格子又把它点开。
            properties = PopupProperties(focusable = true),
        ) {
            AnimatedVisibility(
                visible = detailVisible,
                // 弹出：从格子尺度弹性放大（轻微过冲更有「弹出」感）+ 淡入
                enter = scaleIn(
                    initialScale = 0.7f,
                    animationSpec = spring(dampingRatio = 0.7f, stiffness = 320f),
                ) + fadeIn(tween(180)),
                // 收起：明显缩小淡出，与弹出幅度对齐
                exit = scaleOut(
                    targetScale = 0.78f,
                    animationSpec = tween(170),
                ) + fadeOut(tween(160)),
            ) {
                Card(
                    modifier = Modifier.width(266.dp),
                    cornerRadius = 18.dp,
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
                ) {
                    CourseDetailCard(course = course, otherSessions = selectedOtherSessions)
                }
            }
        }

        // 收起动画播完后移除浮层（~330ms 动画 + 余量）
        LaunchedEffect(detailVisible) {
            if (!detailVisible) {
                delay(220)
                if (!detailVisible) selectedCourse = null
            }
        }
    }
}

/**
 * 「更新课表」页：显示上次更新时间 + 一键更新 + 红字提醒。
 */
@Composable
private fun UpdatePage(
    updatedAt: Long,
    onImport: () -> Unit,
    bottomPad: Dp,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Ui.Page),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(28.dp))
        Text(
            text = "上次更新",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
        )
        Spacer(Modifier.height(6.dp))
        Text(text = lastUpdateText(updatedAt), style = MiuixTheme.textStyles.title2)
        Spacer(Modifier.height(22.dp))
        TextButton(
            text = "立即更新课表",
            onClick = onImport,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "更新时会重新登录学校系统，页面加载完就自动导入，不用手动操作",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
        )
        Spacer(Modifier.height(26.dp))
        // 红字提醒
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Ui.CardCorner))
                .background(Color(0xFFE53935).copy(alpha = 0.14f))
                .padding(16.dp),
        ) {
            Text(
                text = UPDATE_WARNING,
                style = MiuixTheme.textStyles.footnote1,
                color = Color(0xFFE53935),
            )
        }
        // 滚动内容末尾留出玻璃 Dock 的高度：卡片滚动时从玻璃下面穿过
        Spacer(Modifier.height(bottomPad + 28.dp))
    }
}

/** 距离 updatedAt 经过的整天数（<=0 时返回 0）。 */
private fun daysSince(updatedAt: Long): Int =
    if (updatedAt <= 0L) -1 else ((System.currentTimeMillis() - updatedAt) / 86_400_000L).toInt()

/** 上次更新时间的口语化描述。 */
private fun lastUpdateText(updatedAt: Long): String {
    val days = daysSince(updatedAt)
    return when {
        days < 0 -> "从未更新"
        days == 0 -> "今天"
        days == 1 -> "昨天"
        else -> days.toString() + " 天前"
    }
}

/**
 * 「周课表 / 今日课程」分段切换。
 *
 * 文案用「周课表」而不是「本周课表」：滑到第 12 周时还写「本周」跟屏幕上显示的周次对不上。
 */
@Composable
private fun ModeTabs(tab: Int, onTabChange: (Int) -> Unit) {
    SegmentedTabs(
        tabs = listOf("周课表", "今日课程", "更新课表"),
        selectedIndex = tab,
        onSelected = onTabChange,
        modifier = Modifier
            .padding(horizontal = Ui.Page)
            .padding(top = 2.dp, bottom = 10.dp),
    )
}

@Composable
private fun WeekNavBar(
    week: Int,
    totalWeeks: Int,
    isCurrent: Boolean,
    dateRange: String?,
    courseCount: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit,
) {
    val subtitle = listOfNotNull(dateRange, courseCount.toString() + " 门课").joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Ui.Page)
            .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleIconButton(
            icon = MiuixIcons.ChevronBackward,
            contentDescription = "上一周",
            onClick = onPrev,
            enabled = week > 1,
        )
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "第 " + week + " 周",
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.width(8.dp))
                if (isCurrent) {
                    StatusPill(
                        text = "本周",
                        container = MiuixTheme.colorScheme.primary.copy(alpha = 0.14f),
                        content = MiuixTheme.colorScheme.primary,
                    )
                } else {
                    StatusPill(
                        text = "回到本周",
                        container = MiuixTheme.colorScheme.surfaceContainerHigh,
                        content = MiuixTheme.colorScheme.primary,
                        onClick = onToday,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
            )
        }
        CircleIconButton(
            icon = MiuixIcons.ChevronForward,
            contentDescription = "下一周",
            onClick = onNext,
            enabled = week < totalWeeks,
        )
    }
}

private val RANGE_FORMAT = DateTimeFormatter.ofPattern("M/d")

/** 「11/17 – 11/23」；没有日期就返回 null。 */
private fun dateRangeOf(dates: List<LocalDate?>): String? {
    val first = dates.firstOrNull() ?: return null
    val last = dates.lastOrNull() ?: return null
    return first.format(RANGE_FORMAT) + " – " + last.format(RANGE_FORMAT)
}

/**
 * 5 天视图每列相对 7 列基准宽度的倍数上限。
 *
 * 7 天时列宽很窄，看着像「课表条」；隐藏周末后如果硬把 5 列撑满整屏，
 * 每格会变成 63dp 宽的大方块，课名缩在中间、整屏像一堆色块，很丑。
 * 这里限制在 7 列基准的 1.2 倍以内，剩下的宽度两侧平分留白。
 */
private const val FIVE_DAY_WIDTH_RATIO = 1.3f

/** 课表里每一天的列宽。每列各留一份 CellGap；5 天视图限宽，避免格子被拉成大方块。 */
private fun dayColumnWidth(maxWidth: Dp, dayCount: Int): Dp {
    val fill = (maxWidth - Ui.PeriodGutter - Ui.CellGap * dayCount) / dayCount
    if (dayCount >= 7) return fill
    val sevenDay = (maxWidth - Ui.PeriodGutter - Ui.CellGap * 7) / 7
    return minOf(fill, sevenDay * FIVE_DAY_WIDTH_RATIO)
}

/** 课表整体（节次栏 + 各天）在可用宽度里的左偏移：5 天视图限宽后整体居中，两侧留白平分。 */
private fun gridLeftOffset(maxWidth: Dp, dayCount: Int): Dp {
    if (dayCount >= 7) return 0.dp
    val dayWidth = dayColumnWidth(maxWidth, dayCount)
    val total = Ui.PeriodGutter + dayWidth * dayCount + Ui.CellGap * (dayCount - 1)
    return ((maxWidth - total) / 2f).coerceAtLeast(0.dp)
}

/** 表头：星期几 + 日期，今天那一列用主题色标出来。 */
@Composable
private fun DayHeader(dates: List<LocalDate?>, isCurrentWeek: Boolean) {
    val today = LocalDate.now()
    // 壁纸模式下表头直接压在图上，给它一条半透明底，保证「周几 + 日号」读得清
    val onWallpaper = LocalWallpaperActive.current
    // 列宽必须用跟 WeekGrid 同一套算法：这里差一点，表头的星期几就跟底下的格子错开
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Ui.Page),
    ) {
        val dayWidth = dayColumnWidth(maxWidth, dates.size)
        val leftOffset = gridLeftOffset(maxWidth, dates.size)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(
                    if (onWallpaper) MiuixTheme.colorScheme.surface.copy(alpha = 0.55f)
                    else Color.Transparent,
                )
                .padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(leftOffset))
            Spacer(Modifier.width(Ui.PeriodGutter))
            dates.forEachIndexed { index, date ->
                val isToday = isCurrentWeek && date != null && date == today
                Column(
                    modifier = Modifier
                        .padding(horizontal = Ui.CellGap / 2)
                        .width(dayWidth)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isToday) MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
                            else Color.Transparent,
                        )
                        .padding(vertical = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = DAY_LABELS[index],
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (isToday) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onBackgroundVariant
                        },
                    )
                    Spacer(Modifier.height(1.dp))
                    Text(
                        text = date?.dayOfMonth?.toString() ?: "·",
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = if (isToday) FontWeight.Medium else FontWeight.Normal,
                        color = if (isToday) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onBackground
                        },
                    )
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
}

/**
 * 课表太久没更新时的提醒条。
 *
 * 学校会不定时调课（换教室、改时间、临时加课），但教务系统不会推送通知，
 * 只能靠用户主动重新拉一次。所以超过一周没更新就提示一下，点右边直接更新。
 */
@Composable
private fun StaleHint(updatedAt: Long, onImport: () -> Unit) {
    val days = daysSince(updatedAt)
    if (days < STALE_DAYS) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Ui.Page)
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(Ui.CardCorner))
            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
            .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "课表已 " + days + " 天没更新，学校可能已调课",
            style = MiuixTheme.textStyles.footnote1,
            modifier = Modifier.weight(1f),
        )
        TextButton(text = "立即更新", onClick = onImport)
    }
}

/** 走字位（第几节 + 上课时间）的颜色：壁纸模式下压在图上，不能再用低对比的次要色。 */
@Composable
private fun gutterColor(): Color = if (LocalWallpaperActive.current) {
    MiuixTheme.colorScheme.onBackground
} else {
    MiuixTheme.colorScheme.onBackgroundVariant
}

// 摆放算法统一使用 data/WeekLayout.kt，避免界面与测试各维护一份。

@Composable
private fun WeekGrid(
    courses: List<Course>,
    dayCount: Int,
    highlight: Course?,
    ongoing: Course?,
    onCourseClick: (Course, Rect) -> Unit,
) {
    val wallpaper = LocalWallpaperActive.current
    val rects = remember(courses) { IdentityHashMap<Course, Rect>() }
    val dayLayouts = remember(courses, dayCount) {
        (1..dayCount).map { day -> day to layoutDay(courses.filter { it.dayOfWeek == day }) }
    }
    val slotColor = if (wallpaper) {
        MiuixTheme.colorScheme.surface.copy(alpha = 0.55f)
    } else {
        MiuixTheme.colorScheme.surfaceContainer
    }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Ui.Page),
    ) {
        val rowHeight: Dp = maxHeight / ROW_COUNT
        val dayWidth: Dp = dayColumnWidth(maxWidth, dayCount)
        val leftOffset: Dp = gridLeftOffset(maxWidth, dayCount)
        val step: Dp = dayWidth + Ui.CellGap
        Box(modifier = Modifier.fillMaxSize()) {
            schoolBigPeriods.forEach { bp ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(rowHeight)
                        .offset(y = rowHeight * bp.row),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(Modifier.width(leftOffset))
                    Column(
                        modifier = Modifier.width(Ui.PeriodGutter),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = bp.periods,
                            style = MiuixTheme.textStyles.footnote2,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = gutterColor(),
                        )
                        Text(
                            text = bp.startTime,
                            style = MiuixTheme.textStyles.footnote2,
                            fontSize = 9.sp,
                            color = gutterColor(),
                        )
                        // 下课时间：改版时漏掉了，补回来
                        Text(
                            text = bp.endTime,
                            style = MiuixTheme.textStyles.footnote2,
                            fontSize = 9.sp,
                            color = gutterColor(),
                        )
                    }
                    for (d in 0 until dayCount) {
                        Box(
                            modifier = Modifier
                                .padding(horizontal = Ui.CellGap / 2)
                                .width(dayWidth)
                                .height(rowHeight - Ui.CellGap)
                                .clip(RoundedCornerShape(Ui.CellCorner))
                                // 空格子一律用同一个底色。之前「今天」那一列会加一层淡色高亮，
                                // 结果空的那几格看着像多出来的课，已去掉（今天的标记改由日期表头承担）。
                                .background(slotColor),
                        )
                    }
                }
            }
            // 按天分组摆放：同一天里时间重叠的课并排，不重叠的照旧占满整列
            dayLayouts.forEach { (day, placed) ->
                placed.forEach { p ->
                    val course = p.course
                    // 格子外框按「列宽 + 净间距」算，格子自己再各缩进半个间距，
                    // 这样上下相邻的两门课之间也会留出缝，不会糊成一片。
                    val fullW = dayWidth + Ui.CellGap
                    val laneW = fullW / p.lanes
                    val x = leftOffset + Ui.PeriodGutter + step * (day - 1) + laneW * p.lane
                    val y = rowHeight * p.startRow
                    val h = rowHeight * (p.endRow - p.startRow + 1)
                    // 浮窗显示期间，来源格子轻微放大，点浮窗的来去有了「从哪来」的反馈
                    val cellScale by animateFloatAsState(
                        targetValue = if (highlight === course) 1.05f else 1f,
                        animationSpec = spring(dampingRatio = 0.6f, stiffness = 500f),
                        label = "cellScale",
                    )
                    Box(
                        modifier = Modifier
                            .offset(x = x, y = y)
                            .graphicsLayer {
                                scaleX = cellScale
                                scaleY = cellScale
                            }
                            .width(laneW)
                            .height(h)
                            .onGloballyPositioned { coords ->
                                rects[course] = coords.boundsInRoot()
                            }
                            .pointerInput(course) {
                                detectTapGestures {
                                    rects[course]?.let { r -> onCourseClick(course, r) }
                                }
                            },
                    ) {
                        CourseCell(course, isOngoing = course === ongoing)
                    }
                }
            }
        }
    }
}

/**
 * 课表格子。
 *
 * 整格平铺课程色（识别色混进中性表面），课名用主题前景色而不是硬编码白字 ——
 * 原来 14 种高饱和色块 + 白字，整屏像一张彩虹拼图，浅色模式下白字还常常不够清楚。
 * 左侧那条 3dp 色条已经去掉：颜色直接铺满整格，识别一样在，格子边缘也干净。
 */
@Composable
private fun CourseCell(course: Course, isOngoing: Boolean = false) {
    val onWallpaper = LocalWallpaperActive.current
    val shape = RoundedCornerShape(Ui.CellCorner)
    val fill = courseTint(course.color).let {
        if (onWallpaper) it.copy(alpha = Ui.CellOnWallpaper) else it
    }
    val ink = courseInk(fill)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(Ui.CellGap / 2)
            .clip(shape)
            .background(fill)
            // 此刻正在上的课：主色描边一圈（画在课程色之上、文字之下，不影响内容）
            .then(
                if (isOngoing) {
                    Modifier.border(2.dp, MiuixTheme.colorScheme.primary, shape)
                } else {
                    Modifier
                },
            ),
    ) {
        // 一格放得下多少字，按它自己的高度算。
        // 屏幕上只有 5 行大节，矮屏一格可能只有 70dp 出头，写死行数会把地点挤到卡片外面被裁掉。
        val avail = maxHeight - 10.dp
        val nameLine = 14.dp // 11sp 中文实际占一行的高度（含行距）
        val roomLine = 12.dp
        val roomGap = 3.dp
        val roomLines = when {
            avail >= nameLine * 3 + roomGap + roomLine * 2 -> 2
            avail >= nameLine * 3 + roomGap + roomLine -> 1
            else -> 0
        }
        val roomBlock = if (roomLines > 0) roomGap + roomLine * roomLines else 0.dp
        val nameLines = ((avail - roomBlock) / nameLine).toInt().coerceIn(1, 6)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 5.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = course.name,
                style = MiuixTheme.textStyles.footnote2,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.Medium,
                color = ink.primary,
                textAlign = TextAlign.Center,
                maxLines = nameLines,
                overflow = TextOverflow.Ellipsis,
            )
            if (roomLines > 0 && course.room.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = shortRoom(course.room),
                    style = MiuixTheme.textStyles.footnote2,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    textAlign = TextAlign.Center,
                    color = ink.secondary,
                    maxLines = roomLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun shortRoom(room: String): String {
    val cut = room.indexOf("（")
    val base = if (cut > 2) room.substring(0, cut) else room
    return base.trim()
}

/** 详情浮层就贴在点中的那门课旁边，不遮挡整块屏幕。 */
private class CoursePopupPositionProvider(private val anchor: Rect) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: androidx.compose.ui.unit.IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val margin = 16
        val centerX = (anchor.left + anchor.width / 2f).toInt()
        var x = centerX - popupContentSize.width / 2
        x = x.coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin))
        val below = anchor.bottom.toInt() + 14
        var y = below
        if (y + popupContentSize.height > windowSize.height - 140) {
            y = anchor.top.toInt() - popupContentSize.height - 14
        }
        y = y.coerceIn(120, (windowSize.height - popupContentSize.height - 40).coerceAtLeast(120))
        return IntOffset(x, y)
    }
}

/**
 * 点课程后的详情浮层。
 *
 * 除了课程名、地点、教师、节次、周次，还会列出「同一门课的其他时段」——
 * 教务常把一门课拆成多条排课记录（调课/分周次/分教室），各条记录周次不同是正常的；
 * 不列出来用户会以为周次解析错了。
 */
@Composable
private fun CourseDetailCard(course: Course, otherSessions: List<Course>) {
    val accent = courseAccent(course.color)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = course.name,
                style = MiuixTheme.textStyles.title4,
            )
        }
        // 本时段的周次：优先用接口原文，原文为空时用解析结果兜底
        Spacer(Modifier.height(4.dp))
        Text(
            text = CourseSessions.weeksLabel(course),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
            modifier = Modifier.padding(start = 18.dp),
        )
        Spacer(Modifier.height(12.dp))
        Hairline()
        Spacer(Modifier.height(8.dp))
        InfoRow(label = "地点", value = course.room.ifBlank { "—" })
        InfoRow(label = "教师", value = course.teacher.ifBlank { "—" })
        InfoRow(
            label = "节次",
            value = "周" + DAY_LABELS[course.dayOfWeek - 1] + " 第 " + course.periodText + " 节",
        )
        val range = lessonRangeText(course)
        if (range != null) {
            InfoRow(label = "时间", value = range)
        }

        // 同一门课的其他时段（最多列 4 个，避免浮窗过高）
        if (otherSessions.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Hairline()
            Spacer(Modifier.height(8.dp))
            Text(
                text = "同一门课的其他时段",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
            )
            otherSessions.take(4).forEach { session ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "周" + DAY_LABELS[session.dayOfWeek - 1] + " 第 " +
                        session.periodText + " 节 · " + CourseSessions.weeksLabel(session),
                    style = MiuixTheme.textStyles.body2,
                )
                Spacer(Modifier.height(2.dp))
                val detail = listOf(
                    session.room.ifBlank { "教室待定" },
                    lessonRangeText(session) ?: "时间待定",
                ).joinToString(" · ")
                Text(
                    text = detail,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
            if (otherSessions.size > 4) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "…另有 " + (otherSessions.size - 4) + " 个时段",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "教务常把同一门课拆成多条记录（调课/分周次/分教室），各时段周次不同属正常；如有时间冲突以教务为准。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
            )
        }
    }
}

/** 一节课的上下课时间范围；作息表查不到返回 null。 */
private fun lessonRangeText(course: Course): String? {
    val first = schoolLessonTimes[course.startPeriod]
    val last = schoolLessonTimes[course.endPeriod]
    return if (first != null && last != null) first.first + " - " + last.second else null
}

private const val STATUS_DONE = 0
private const val STATUS_ONGOING = 1
private const val STATUS_TODO = 2

/**
 * 今日课程：左边时间、中间状态点、右边课程卡。
 *
 * 原来「nb上完一节课 / nb又又又上完一节课」是直接怼在卡片右侧当进度文案用的，
 * 上完第四节就能拉出十个字，把课名挤没。现在状态交给右上角的胶囊（未开始 / 进行中 / 已完成），
 * 梗缩小成已完成课程下面的一行小字，只在上完课之后出现。
 */
@Composable
private fun TodayTimeline(
    schedule: Schedule,
    week: Int,
    bottomPad: Dp,
    modifier: Modifier = Modifier,
) {
    val today = LocalDate.now()
    val todayCourses = schedule.coursesOfWeek(week)
        .filter { it.dayOfWeek == today.dayOfWeek.value }
        .sortedBy { it.startPeriod }
    // 停在今日课程页时状态也要走：原来取的是「组合那一刻」的时间，
    // 一节课上完胶囊还挂着「进行中」。每半分钟刷一次足够。
    var now by remember { mutableStateOf(LocalTime.now()) }
    // 停在今日课程页时状态也要走：原来取的是「组合那一刻」的时间，
    // 一节课上完胶囊还挂着「进行中」。每半分钟刷一次足够；
    // 退到后台后（生命周期不在 STARTED）就不再刷新，不给系统添无谓的唤醒
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(todayCourses) {
        while (true) {
            delay(30_000)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                now = LocalTime.now()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Ui.Page),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "今天",
                style = MiuixTheme.textStyles.title4,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = today.format(DateTimeFormatter.ofPattern("M月d日")) +
                    " 周" + DAY_LABELS[today.dayOfWeek.value - 1] +
                    " · 共 " + todayCourses.size + " 门课",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
            )
        }

        // 下一节 / 正在上课的倒计时：复用下面每 30 秒刷新一次的 now，不额外起定时器
        val classNow = currentClassState(todayCourses, now)
        val countdown = when (classNow) {
            is ClassNow.Ongoing ->
                "正在上课 · " + classNow.course.name + " · 还有 " + classNow.minutesLeft + " 分钟"

            is ClassNow.Upcoming ->
                "下一节 " + classNow.start.format(TIME_FORMAT) + " · " + classNow.course.name +
                    " · 还有 " + classNow.minutesLeft + " 分钟"

            else -> null
        }
        if (countdown != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = countdown,
                style = MiuixTheme.textStyles.footnote1,
                color = if (classNow is ClassNow.Ongoing) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onBackgroundVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(12.dp))

        if (todayCourses.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MiuixIcons.Weeks,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = MiuixTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(text = "今天没有课", style = MiuixTheme.textStyles.title4)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "好好休息一下",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                )
            }
            return@Column
        }

        // 第 k 节上完的课，下面那行小字前面加 (k-1) 个「又」
        var finishedCount = 0
        var allFinished = true
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            todayCourses.forEach { course ->
                val endTime = schoolLessonTimes[course.endPeriod]?.second
                val startTime = schoolLessonTimes[course.startPeriod]?.first
                val rowStatus = rowStatusOf(course, now)
                if (rowStatus != WidgetRowStatus.DONE) allFinished = false
                val status = when (rowStatus) {
                    WidgetRowStatus.DONE -> STATUS_DONE
                    WidgetRowStatus.ONGOING -> STATUS_ONGOING
                    WidgetRowStatus.UPCOMING -> STATUS_TODO
                }
                TodayCourseRow(
                    course = course,
                    startTime = startTime,
                    endTime = endTime,
                    status = status,
                    finishedCount = if (rowStatus == WidgetRowStatus.DONE) finishedCount else 0,
                )
                if (rowStatus == WidgetRowStatus.DONE) finishedCount++
            }

            if (allFinished) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    StatusPill(
                        text = "已完成今日所有课程",
                        container = MiuixTheme.colorScheme.primary.copy(alpha = 0.14f),
                        content = MiuixTheme.colorScheme.primary,
                        // 比普通状态标签大一号，这句是「今天的课全上完了」的正反馈
                        fontSize = 15.sp,
                        horizontalPadding = 18.dp,
                        verticalPadding = 8.dp,
                        // 描一圈亮线，跟下面那些整块的课程色拉开层次
                        outline = MiuixTheme.colorScheme.primary,
                    )
                }
            }
        }
        // 末尾留出玻璃 Dock 的高度：课程卡滚动时从玻璃下面穿过
        Spacer(Modifier.height(bottomPad + 20.dp))
    }
}

@Composable
private fun TodayCourseRow(
    course: Course,
    startTime: String?,
    endTime: String?,
    status: Int,
    finishedCount: Int,
) {
    val accent = courseAccent(course.color)
    // 今日课程卡片信息更多（状态胶囊 + 地点教师），颜色铺得比课表格子淡一点
    val cardFill = courseTint(course.color, strength = 0.55f)
    val ink = courseInk(cardFill)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.width(48.dp)) {
            Text(
                text = startTime ?: "—",
                style = MiuixTheme.textStyles.body2,
                fontWeight = if (status == STATUS_ONGOING) FontWeight.Medium else FontWeight.Normal,
                color = if (status == STATUS_ONGOING) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onBackground
                },
            )
            Text(
                text = endTime ?: "",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        // 状态点：进行中是实心，已完成是空心描边，未开始是最浅的一圈
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(
                    when (status) {
                        STATUS_ONGOING -> accent
                        STATUS_DONE -> accent.copy(alpha = 0.35f)
                        else -> MiuixTheme.colorScheme.onBackgroundVariant.copy(alpha = 0.35f)
                    },
                ),
        )
        Spacer(Modifier.width(12.dp))
        Card(
            modifier = Modifier.weight(1f),
            cornerRadius = 14.dp,
            insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            colors = CardDefaults.defaultColors(
                color = cardFill,
                contentColor = ink.primary,
            ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = course.name,
                    style = MiuixTheme.textStyles.title4,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                // 胶囊用不透明底色，免得压在课程色上时对比度跟着底色一起飘。
                // 三个状态统一描一圈边、颜色跟标签文字一致：卡片本身就是一整块课程色，
                // 不描边的话胶囊和卡片糊在一起，看不出是个独立标签。
                when (status) {
                    STATUS_DONE -> StatusPill(
                        text = "已完成",
                        container = MiuixTheme.colorScheme.surfaceContainerHighest,
                        content = MiuixTheme.colorScheme.primary,
                        outline = MiuixTheme.colorScheme.primary,
                    )

                    STATUS_ONGOING -> StatusPill(
                        text = "进行中",
                        container = MiuixTheme.colorScheme.primary,
                        content = MiuixTheme.colorScheme.onPrimary,
                        outline = MiuixTheme.colorScheme.onPrimary,
                    )

                    else -> StatusPill(
                        text = "未开始",
                        container = MiuixTheme.colorScheme.surfaceContainerHighest,
                        content = MiuixTheme.colorScheme.onBackgroundVariant,
                        outline = MiuixTheme.colorScheme.onBackgroundVariant,
                    )
                }
            }
            val detail = listOf(course.room, course.teacher)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            if (detail.isNotBlank()) {
                Spacer(Modifier.height(5.dp))
                Text(
                    text = detail,
                    style = MiuixTheme.textStyles.footnote1,
                    color = ink.secondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (status == STATUS_DONE) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "nb" + "又".repeat(finishedCount) + "上完一节课",
                    style = MiuixTheme.textStyles.footnote2,
                    color = ink.primary,
                )
            }
        }
    }
}

@Composable
private fun EmptyState(onImport: () -> Unit, contentPadding: PaddingValues) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = contentPadding.calculateTopPadding(), bottom = contentPadding.calculateBottomPadding())
            .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = MiuixIcons.Weeks,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MiuixTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = "还没有课表",
            style = MiuixTheme.textStyles.title3,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "用学号登录学校统一身份认证，一次导入整个学期的课表。\n课表只保存在这台手机上。",
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(26.dp))
        Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
            Text("导入课表", modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        }
    }
}