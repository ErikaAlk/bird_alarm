package com.birdalarm.bird_alarm.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import click.erikaalk.coloroskit.CoText
import click.erikaalk.coloroskit.coThemeColor
import click.erikaalk.coloroskit.components.CoBarAction
import click.erikaalk.coloroskit.components.CoBottomSheet
import click.erikaalk.coloroskit.components.CoButton
import click.erikaalk.coloroskit.components.CoButtonType
import click.erikaalk.coloroskit.components.CoCard
import click.erikaalk.coloroskit.components.CoCardPosition
import click.erikaalk.coloroskit.components.CoCardRow
import click.erikaalk.coloroskit.components.CoEmptyState
import click.erikaalk.coloroskit.components.CoListItem
import click.erikaalk.coloroskit.components.CoMenuItem
import click.erikaalk.coloroskit.components.CoNumberPicker
import click.erikaalk.coloroskit.components.CoPanelTitleBar
import click.erikaalk.coloroskit.components.CoPopupMenu
import click.erikaalk.coloroskit.components.CoSeekBar
import click.erikaalk.coloroskit.components.CoSegmentedButton
import click.erikaalk.coloroskit.components.CoSwitch
import click.erikaalk.coloroskit.components.CoTextField
import click.erikaalk.coloroskit.components.CoTrailing
import click.erikaalk.coloroskit.components.LocalCoBottomSheetCancel
import click.erikaalk.coloroskit.components.LocalCoBottomSheetClose
import click.erikaalk.coloroskit.components.coFocusIndication
import click.erikaalk.coloroskit.material.CoCircleShape
import click.erikaalk.coloroskit.motion.coTouchMotion
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.AlarmPermission
import com.birdalarm.bird_alarm.BirdAlarm
import com.birdalarm.bird_alarm.Permissions
import com.birdalarm.bird_alarm.RepeatRule
import com.birdalarm.bird_alarm.Store
import com.birdalarm.bird_alarm.nextRingStatus
import com.birdalarm.bird_alarm.hhmm
import com.birdalarm.bird_alarm.repeatText
import com.birdalarm.bird_alarm.weekdayShort
import com.birdalarm.bird_alarm.weekdaysText
import java.time.LocalTime
import java.util.UUID
import kotlinx.coroutines.launch

private val L = CoTokens.List

/** 独立卡片列表（闹钟）每张 86dp，卡间 12dp（DESIGN §6）。 */
private val AlarmCardHeight = 86.dp
private val AlarmCardGap = L.cardGapMin

/** 判定「双击」的时间窗口。星期格自己按时间戳判双击，单击零延迟（onDoubleTap 会让单击等 300ms 才生效）。 */
private const val DOUBLE_TAP_MS = 320L

@Composable
fun AlarmsScreen(bottomExtra: Dp, state: LazyListState, onEdit: (BirdAlarm) -> Unit) {
    // 同一时间保留存储顺序，与排程选择响铃标签时的顺序一致。
    val alarms = remember(Store.alarms) { Store.alarms.sortedBy { it.time } }
    val switchLabels = remember(alarms) {
        buildMap {
            alarms.groupBy { alarm ->
                val times = if (alarm.rule == RepeatRule.ClassSchedule) {
                    "早八 ${alarm.time.hhmm()}，无早八 ${alarm.noEarlyTime.hhmm()}"
                } else alarm.time.hhmm()
                "$times，${repeatText(alarm)}，${alarm.label}闹钟"
            }.forEach { (label, group) ->
                group.forEachIndexed { index, alarm ->
                    put(alarm.id, if (group.size == 1) label else "$label，第 ${index + 1} 个")
                }
            }
        }
    }
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    var canSchedule by remember(activity) { mutableStateOf(Permissions.canSchedule(activity)) }
    LifecycleResumeEffect(activity) {
        canSchedule = Permissions.canSchedule(activity)
        onPauseOrDispose { }
    }
    BirdPage("闹钟", state = state, bottomExtra = bottomExtra) {
        item(key = "status") {
            val remaining by rememberRingRemaining()
            if (!canSchedule && (remaining != null || alarms.any { it.enabled })) {
                CardGroup {
                    row { position ->
                        CoListItem(
                            "精确闹钟权限未开启", position, summary = "开启后才能安排响铃",
                            trailing = CoTrailing.Status("去开启"),
                            onClick = { Permissions.open(activity, AlarmPermission.ExactAlarm) },
                        )
                    }
                }
                Spacer(Modifier.height(AlarmCardGap))
            } else if (remaining != null || !Store.alarmsReadOnly) {
                StatusLine(nextRingStatus(remaining))
            }
        }
        if (Store.alarmsReadOnly) {
            item(key = "alarmError") {
                Footer("闹钟记录无法读取，已安排的闹钟仍可能响铃。请在“设置”的“云端备份”中恢复完整备份。")
            }
        } else if (alarms.isEmpty()) item(key = "empty") { CoEmptyState("暂无闹钟") }
        if (canSchedule && Store.scheduleUnavailable && alarms.any { it.enabled && it.rule == RepeatRule.ClassSchedule }) {
            item(key = "scheduleUnavailable") {
                Footer("课表未能完整更新。已知日期沿用上次课表，缺少记录的工作日按早八时间响铃。")
                Spacer(Modifier.height(AlarmCardGap))
            }
        }
        items(alarms, key = { "alarm:${it.id}" }) { alarm ->
            AlarmCard(alarm, switchLabels.getValue(alarm.id), onEdit) { enabled ->
                scope.launch {
                    if (!Store.setEnabled(alarm.id, enabled)) Store.toast(Store.ALARM_WRITE_ERROR)
                    else if (enabled && alarm.rule == RepeatRule.ClassSchedule) Permissions.requestSchedule(activity)
                }
            }
            Spacer(Modifier.height(AlarmCardGap))
        }
    }
}

/**
 * 闹钟卡片：大号时间 + 「重复 ｜ 标签」+ 开关。关闭的闹钟文字降到 30%（DESIGN §11.1）。
 * 删除走**长按**弹出菜单或编辑面板里的删除，**别做成左滑**：整页要留给左右滑动切页，左滑删除会抢手势。
 */
@Composable
private fun AlarmCard(alarm: BirdAlarm, switchLabel: String, onEdit: (BirdAlarm) -> Unit, onEnabled: (Boolean) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val meta = buildList {
        add(repeatText(alarm))
        if (alarm.rule == RepeatRule.ClassSchedule) add("无早八 ${alarm.noEarlyTime.hhmm()}")
        add(alarm.label)
    }
    Box {
        CoCardRow(CoCardPosition.Full, onClick = { onEdit(alarm) }, onLongClick = { menu = true }) {
            // 卡片行自带上下 10dp + 首尾各 2dp 内边距，内容再撑到整张卡 86dp
            Column(
                Modifier.weight(1f).heightIn(min = AlarmCardHeight - (L.paddingV + L.edgePadding) * 2).alpha(if (alarm.enabled) 1f else 0.3f),
                verticalArrangement = Arrangement.Center,
            ) {
                BasicText(alarm.time.hhmm(), style = CoTokens.Type.displayM.dp().copy(color = CoTokens.Color.label1.current))
                RowText(metaText(meta), maxLines = 1)
            }
            Spacer(Modifier.size(L.switchGap))
            CoSwitch(alarm.enabled, onEnabled, Modifier.semantics {
                contentDescription = switchLabel
                onClick(if (alarm.enabled) "关闭闹钟" else "启用闹钟") {
                    onEnabled(!alarm.enabled)
                    true
                }
            })
        }
        // 锚点放在卡片内侧右下：锚在整张卡上时菜单会贴到屏幕边缘外
        Box(Modifier.align(Alignment.BottomEnd).padding(end = L.cardMarginH + L.paddingH)) {
            CoPopupMenu(menu, { menu = false }, listOf(CoMenuItem("删除") {
                Store.scope.launch {
                    if (!Store.deleteAlarm(alarm.id)) Store.toast(Store.ALARM_WRITE_ERROR)
                }
            }))
        }
    }
}

/**
 * 新建 / 编辑闹钟的面板。多字段表单，明确提交：顶栏“取消 / 完成”（DESIGN §11.2）。
 * 闹钟是随手能重建的对象，删除不确认，删后可以撤销（DESIGN §11.4）。
 */
@Composable
fun AlarmEditorSheet(existing: BirdAlarm?, onDismiss: () -> Unit, onSaved: suspend (BirdAlarm) -> Boolean) {
    val start = existing?.time ?: LocalTime.now().withSecond(0).withNano(0)
    var hour by rememberSaveable { mutableIntStateOf(start.hour) }
    var minute by rememberSaveable { mutableIntStateOf(start.minute) }
    var noEarlyHour by rememberSaveable { mutableIntStateOf((existing?.noEarlyTime ?: BirdAlarm.DEFAULT_NO_EARLY).hour) }
    var noEarlyMinute by rememberSaveable { mutableIntStateOf((existing?.noEarlyTime ?: BirdAlarm.DEFAULT_NO_EARLY).minute) }
    var rule by rememberSaveable { mutableStateOf(existing?.rule ?: RepeatRule.Weekdays) }
    val context = LocalContext.current
    // 没有 Cadence 时不提供「课表」。已经使用课表规则的闹钟仍要显示当前规则
    val rules = remember {
        RepeatRule.entries.filter { it != RepeatRule.ClassSchedule || existing?.rule == it || Permissions.hasScheduleProvider(context) }
    }
    var days by rememberSaveable { mutableStateOf(existing?.repeatDays?.sorted().orEmpty().ifEmpty { (1..7).toList() }) }
    var lead by rememberSaveable { mutableIntStateOf(existing?.lightLeadMinutes ?: BirdAlarm.DEFAULT_LIGHT_LEAD) }
    var label by rememberSaveable { mutableStateOf(existing?.label ?: BirdAlarm.DEFAULT_LABEL) }
    fun time() = LocalTime.of(hour, minute)
    fun noEarlyTime() = LocalTime.of(noEarlyHour, noEarlyMinute)
    val draft = listOf(time(), noEarlyTime(), rule, days, lead, label).joinToString("|")
    val initial = rememberSaveable { draft }
    val missingDays = rule == RepeatRule.Weekdays && days.isEmpty()

    CoBottomSheet(onDismissRequest = onDismiss, grouped = true, dirty = draft != initial) {
        val close = LocalCoBottomSheetClose.current
        val cancel = LocalCoBottomSheetCancel.current
        // 退场动画结束前，按钮仍可能收到第二次点击。
        var closing by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        fun finish(action: suspend () -> Boolean) {
            if (closing) return
            closing = true
            scope.launch {
                if (action()) close() else {
                    failed = true
                    closing = false
                }
            }
        }
        suspend fun save() = onSaved(
            BirdAlarm(
                id = existing?.id ?: UUID.randomUUID().toString(),
                time = time(),
                repeatDays = days.toSet(),
                rule = rule,
                enabled = existing?.enabled ?: true,
                label = label.trim().ifEmpty { BirdAlarm.DEFAULT_LABEL },
                lightLeadMinutes = lead,
                noEarlyTime = noEarlyTime(),
            ),
        )
        CoPanelTitleBar(
            if (existing == null) "新建闹钟" else "编辑闹钟",
            dismiss = CoBarAction("取消", onClick = cancel, text = "取消", enabled = !closing),
            confirm = CoBarAction("完成", text = "完成", onClick = { finish(::save) }, enabled = !closing && !missingDays),
        )
        if (failed) Footer(Store.ALARM_WRITE_ERROR)
        Column(Modifier.verticalScroll(rememberScrollState()).imePadding().padding(bottom = L.listBottomPadding)) {
            // 课表闹钟分别设置有早八和无早八的时间。
            if (rule == RepeatRule.ClassSchedule) {
                Row(Modifier.fillMaxWidth().padding(horizontal = L.cardMarginH)) {
                    TimeWheel("早八", hour, minute, { hour = it }, { minute = it }, Modifier.weight(1f))
                    TimeWheel("无早八", noEarlyHour, noEarlyMinute, { noEarlyHour = it }, { noEarlyMinute = it }, Modifier.weight(1f))
                }
            } else {
                TimeWheel(null, hour, minute, { hour = it }, { minute = it }, Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(L.groupTop))
            CoCard {
                CoSegmentedButton(rules.map { it.label }, rules.indexOf(rule), { rule = rules[it] }, Modifier.fillMaxWidth())
                if (rule == RepeatRule.Weekdays) {
                    Spacer(Modifier.height(L.paddingV))
                    WeekdayPicker(days.toSet()) { days = it.sorted() }
                }
                Spacer(Modifier.height(L.paddingV))
                RowText(metaText(listOf(ruleDetail(rule, days.toSet(), time(), noEarlyTime()))), maxLines = Int.MAX_VALUE)
            }
            if (Store.settings.lightSync) {
                Spacer(Modifier.height(L.groupTop))
                CoCard {
                    Row(Modifier.clearAndSetSemantics { }, verticalAlignment = Alignment.CenterVertically) {
                        RowTitle("光闹钟提前亮起", Modifier.weight(1f))
                        RowText(metaText(listOf("$lead 分钟")))
                    }
                    Spacer(Modifier.height(L.paddingV))
                    CoSeekBar(
                        lead / 30f, { lead = Math.round(it * 30) },
                        modifier = Modifier.clearAndSetSemantics {
                            contentDescription = "光闹钟提前亮起"
                            stateDescription = "$lead 分钟"
                            progressBarRangeInfo = ProgressBarRangeInfo(lead.toFloat(), 0f..30f, 29)
                            setProgress { value ->
                                val minutes = Math.round(value).coerceIn(0, 30)
                                if (minutes == lead) return@setProgress false
                                lead = minutes
                                true
                            }
                        },
                        steps = 30,
                    )
                }
            }
            Spacer(Modifier.height(L.groupTop))
            CoCard(contentPadding = PaddingValues(horizontal = L.paddingH)) {
                CoTextField(label, { label = it }, label = "标签", keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done))
            }
            if (existing != null) {
                Spacer(Modifier.height(L.groupTop))
                CoButton(
                    "删除闹钟", { finish { Store.deleteAlarm(existing.id) } },
                    Modifier.fillMaxWidth().padding(horizontal = L.cardMarginH),
                    type = CoButtonType.Secondary, textColor = CoTokens.Color.error.current, enabled = !closing,
                )
            }
        }
    }
}

/**
 * 重复规则下面那一行：自定义规则写当前选了哪几天；其余三个并列选项各写一句差异（DESIGN §9）。
 * 「课表」是新概念，只在这里说一次。
 */
private fun ruleDetail(rule: RepeatRule, days: Set<Int>, time: LocalTime, noEarlyTime: LocalTime): String = when (rule) {
    RepeatRule.Weekdays -> if (days.isEmpty()) "请选择响铃的日子" else weekdaysText(days)
    RepeatRule.ChinaWorkdays -> "周末和法定节假日不响，调休补班日照常响"
    RepeatRule.ChinaHolidays -> "周末和法定节假日响，调休补班日不响"
    RepeatRule.ClassSchedule -> "有早八时 ${time.hhmm()} 响，其余工作日 ${noEarlyTime.hhmm()} 响。课表更新失败时沿用已有记录，缺少记录的工作日按早八时间响。"
}

@Composable
private fun TimeWheel(title: String?, hour: Int, minute: Int, onHour: (Int) -> Unit, onMinute: (Int) -> Unit, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        title?.let { CoText(it, style = CoTokens.Type.bodyS, color = CoTokens.Color.label2.current) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            CoNumberPicker(hour, onHour, 0..23, wrap = true, format = { "%02d".format(it) }, semanticLabel = title.orEmpty() + "小时")
            CoText(":", style = CoTokens.Type.headlineM)
            CoNumberPicker(minute, onMinute, 0..59, wrap = true, format = { "%02d".format(it) }, semanticLabel = title.orEmpty() + "分钟")
        }
    }
}

/**
 * 星期格：七格等宽、尺寸固定，选中只换底色和字色（选中改变尺寸会把后面的格子挤走）。
 * 单击立刻切换这一天；320ms 内再点同一天算双击 → 全选，已经全选则清空。判断「已全选」要看
 * **第一下之前**的选择：第一下单击已经改过一次，看当前状态的话全选时永远清不掉。
 */
@Composable
private fun WeekdayPicker(selected: Set<Int>, onChange: (Set<Int>) -> Unit) {
    var lastTapAt by remember { mutableLongStateOf(0L) }
    var lastDay by remember { mutableIntStateOf(0) }
    var beforeLastTap by remember { mutableStateOf(emptySet<Int>()) }
    val spring = CoTokens.Chip.colorSpring.spec<Color>()
    Row(Modifier.fillMaxWidth()) {
        for (day in 1..7) {
            val on = day in selected
            val fill by animateColorAsState(if (on) coThemeColor.primary.current else CoTokens.Chip.bg.current, spring, label = "星期底色")
            val ink by animateColorAsState(if (on) coThemeColor.onPrimary.current else CoTokens.Chip.text.current, spring, label = "星期字色")
            Box(
                Modifier.weight(1f).height(48.dp)
                    .coTouchMotion()
                    .clickable(remember { MutableInteractionSource() }, indication = coFocusIndication(CoCircleShape), role = Role.Checkbox) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (day == lastDay && now - lastTapAt < DOUBLE_TAP_MS) {
                            lastDay = 0
                            onChange(if (beforeLastTap.size == 7) emptySet() else (1..7).toSet())
                        } else {
                            lastTapAt = now
                            lastDay = day
                            beforeLastTap = selected
                            onChange(if (on) selected - day else selected + day)
                        }
                    }
                    .semantics {
                        toggleableState = ToggleableState(on)
                        contentDescription = "周" + weekdayShort(day)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(36.dp).clip(CoCircleShape).background(fill),
                    contentAlignment = Alignment.Center,
                ) {
                    CoText(weekdayShort(day), style = CoTokens.Type.buttonM, color = ink)
                }
            }
        }
    }
}
