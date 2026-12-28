package com.birdalarm.bird_alarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import click.erikaalk.coloroskit.CoText
import click.erikaalk.coloroskit.components.CoButton
import click.erikaalk.coloroskit.components.CoButtonSize
import click.erikaalk.coloroskit.components.CoButtonType
import click.erikaalk.coloroskit.components.CoSnackBarHost
import click.erikaalk.coloroskit.components.CoSnackBarState
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.AlarmSoundService
import com.birdalarm.bird_alarm.BirdQuiz
import com.birdalarm.bird_alarm.QUIZ
import com.birdalarm.bird_alarm.HapticPattern
import com.birdalarm.bird_alarm.Haptics
import com.birdalarm.bird_alarm.Store
import com.birdalarm.bird_alarm.hhmm
import com.birdalarm.bird_alarm.nativePrefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** 触发距离取得比较大：半梦半醒时手在屏幕上蹭一下不该把闹钟关掉。别调小。 */
const val SWIPE_THRESHOLD_DP = 120f
const val SWIPE_FLING_DP_S = 900f

enum class Swipe { Dismiss, Snooze, None }

/** 松手时该干什么：上滑（或向上甩）关闭，下滑（或向下甩）贪睡，都不够就弹回。 */
fun swipeOutcome(dragDp: Float, velocityDpS: Float, crossedDuringDrag: Boolean = false, heldMillis: Long = 0): Swipe = when {
    dragDp <= -SWIPE_THRESHOLD_DP -> Swipe.Dismiss
    dragDp >= SWIPE_THRESHOLD_DP -> Swipe.Snooze
    crossedDuringDrag || heldMillis > 40L -> Swipe.None
    dragDp < 0 && velocityDpS <= -SWIPE_FLING_DP_S -> Swipe.Dismiss
    dragDp > 0 && velocityDpS >= SWIPE_FLING_DP_S -> Swipe.Snooze
    else -> Swipe.None
}

fun passedThreshold(dragDp: Float): Boolean = abs(dragDp) >= SWIPE_THRESHOLD_DP

/**
 * 全屏响铃页：盖住整个应用，显示时间、闹钟标签和正在叫的鸟 + 关闭 / 贪睡。
 * 由 MainActivity 的 showWhenLocked 让它能显示在锁屏之上，不用解锁（CLAUDE.md 锁屏全屏响铃一节）。
 *
 * **盲操手势**：整屏任意位置上滑关闭 / 下滑贪睡。刚睡醒摸黑按，谁也瞄不准按钮，所以手势不挑落点；
 * 越过触发线先震一下，松手才执行，中途划回去就取消。按钮保留，睁眼时照常能点。
 */
@Composable
fun RingScreen(asset: String, trigger: Long) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val c = CoTokens.Color
    val sound = remember(asset) { Store.ringingSound(asset) }
    val quiz = remember(asset, trigger) {
        if (nativePrefs(context).getBoolean(QUIZ, false)) BirdQuiz.create(sound, trigger) else null
    }
    var guesses by rememberSaveable(asset, trigger) { mutableStateOf(listOf<String>()) }
    val label = Store.alarms.firstOrNull { it.id == Store.activeAlarmId }?.label?.ifBlank { null } ?: "鸟瘾闹钟"
    val now by rememberMinuteClock()
    var drag by remember { mutableFloatStateOf(0f) } // dp，向上为负
    var passed by remember { mutableStateOf(false) }
    var fired by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { CoSnackBarState() }
    var notice by remember { mutableStateOf<Job?>(null) }

    // 关闭与贪睡各震一种花样：摸黑操作时，震动是唯一能确认「我刚才到底干了什么」的信号
    fun act(outcome: Swipe) {
        if (fired || outcome == Swipe.None || !Store.isCurrentRing(trigger)) return
        if (outcome == Swipe.Snooze && !com.birdalarm.bird_alarm.Permissions.canSchedule(context)) {
            drag = 0f
            passed = false
            if (notice?.isActive != true) notice = scope.launch { snackbar.show("请先允许精确闹钟，当前响铃将继续") }
            return
        }
        fired = true
        if (outcome == Swipe.Dismiss) {
            Haptics.vibrate(context, HapticPattern.Dismiss)
            Store.dismissRinging()
        } else {
            Haptics.vibrate(context, HapticPattern.Snooze)
            Store.snoozeRinging(trigger)
        }
    }

    fun reset() {
        drag = 0f
        passed = false
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(c.bgGrouped.current).pointerInput(Unit) {
            val tracker = VelocityTracker()
            var crossedDuringDrag = false
            var lastMove = 0L
            detectDragGestures(
                orientationLock = Orientation.Vertical,
                onDragStart = { down, _, _ ->
                    tracker.resetTracking()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    lastMove = down.uptimeMillis
                    crossedDuringDrag = false
                },
                onDragEnd = { up ->
                    val v = with(density) { tracker.calculateVelocity().y.toDp().value }
                    val outcome = swipeOutcome(drag, v, crossedDuringDrag, up.uptimeMillis - lastMove)
                    if (outcome == Swipe.None) reset() else act(outcome)
                },
                onDragCancel = { reset() },
            ) { change, amount ->
                if (fired || amount.y == 0f) return@detectDragGestures
                lastMove = change.uptimeMillis
                tracker.addPosition(change.uptimeMillis, change.position)
                drag += with(density) { amount.y.toDp().value }
                val crossed = passedThreshold(drag)
                if (crossed) crossedDuringDrag = true
                // 越过 / 退回触发线都震一下：这是盲操时唯一的反馈
                if (crossed != passed) {
                    passed = crossed
                    Haptics.vibrate(context, HapticPattern.Tick)
                }
            }
        }.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        val wide = maxWidth > maxHeight && maxWidth >= 440.dp
        val short = maxHeight < (if (wide) 270.dp else 500.dp) || density.fontScale > 1.3f
        val compact = wide || short
        val showHints = quiz == null || maxHeight >= (if (wide) 220.dp else 420.dp) * density.fontScale.coerceAtLeast(1f)

        @Composable
        fun info(modifier: Modifier) {
            if (quiz != null && quiz.answer !in guesses) {
                QuizChoices(quiz, guesses, now.toLocalTime().hhmm(), label, modifier) { guesses = guesses + it }
                return
            }
            Column(
                modifier.graphicsLayer { translationY = drag * 0.35f * density.density },
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val clock = if (short) CoTokens.Type.displayM else CoTokens.Type.displayL
                BasicText(
                    now.toLocalTime().hhmm(),
                    style = clock.dp().copy(color = c.label1.current, fontWeight = FontWeight(CoTokens.Type.displayM.weight)),
                )
                BasicText(label, maxLines = if (compact) 1 else 3, overflow = TextOverflow.Ellipsis,
                    style = CoTokens.Type.headlineS.toTextStyle().copy(color = c.label2.current, textAlign = TextAlign.Center))
                Spacer(Modifier.height(if (compact) 12.dp else 48.dp))
                val title = if (short) CoTokens.Type.headlineM else CoTokens.Type.headlineL
                BasicText(
                    if (quiz == null) sound.cnName else "答对了，是${quiz.answer}",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
                    style = title.toTextStyle().copy(color = c.label1.current, textAlign = TextAlign.Center),
                )
                if (sound.source.isNotEmpty()) {
                    BasicText(sound.source, Modifier.padding(top = 4.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = CoTokens.Type.bodyS.toTextStyle().copy(color = c.label2.current, textAlign = TextAlign.Center))
                }
            }
        }

        @Composable
        fun ColumnScope.controls() {
            if (showHints) SwipeHint(Glyph.ChevronUp, if (passed && drag < 0) "松手关闭闹钟" else "上滑关闭闹钟", progress = (-drag / SWIPE_THRESHOLD_DP).coerceIn(0f, 1f))
            if (wide) Spacer(Modifier.height(16.dp)) else info(Modifier.weight(1f).fillMaxWidth())
            CoButton("关闭闹钟", { act(Swipe.Dismiss) }, Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            CoButton("贪睡 ${AlarmSoundService.SNOOZE_MINUTES} 分钟", { act(Swipe.Snooze) }, Modifier.fillMaxWidth(), type = CoButtonType.Secondary)
            if (showHints) Spacer(Modifier.height(16.dp))
            if (showHints) SwipeHint(
                Glyph.ChevronDown, if (passed && drag > 0) "松手贪睡" else "下滑贪睡 ${AlarmSoundService.SNOOZE_MINUTES} 分钟",
                progress = (drag / SWIPE_THRESHOLD_DP).coerceIn(0f, 1f),
            )
        }

        if (wide) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                info(Modifier.weight(1f))
                Spacer(Modifier.width(32.dp))
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { controls() }
            }
        } else {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) { controls() }
        }
        // 放在顶部，避开关闭和贪睡按钮
        CoSnackBarHost(snackbar, Modifier.align(Alignment.TopCenter))
    }
}

@Composable
private fun QuizChoices(
    quiz: BirdQuiz,
    guesses: List<String>,
    time: String,
    label: String,
    modifier: Modifier,
    onGuess: (String) -> Unit,
) {
    val c = CoTokens.Color
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val compact = maxHeight < 260.dp
        val showClock = maxHeight >= 220.dp
        val roomy = maxHeight >= 380.dp
        val gap = if (compact) 4.dp else 8.dp
        Column(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(vertical = gap),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            if (showClock) {
                val clock = if (roomy) CoTokens.Type.displayL else CoTokens.Type.displayM
                BasicText(time, style = clock.dp().copy(color = c.label1.current))
            }
            if (roomy) {
                BasicText(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = CoTokens.Type.headlineS.dp().copy(color = c.label2.current))
            }
            val prompt = if (compact) CoTokens.Type.bodyM else CoTokens.Type.headlineS
            BasicText(
                if (guesses.isEmpty()) "哪种鸟最先叫？" else "再听听，换一个试试",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = prompt.dp().copy(color = c.label1.current, textAlign = TextAlign.Center),
            )
            for (choice in quiz.choices) {
                CoButton(
                    choice, { onGuess(choice) }, Modifier.fillMaxWidth(),
                    type = CoButtonType.Secondary,
                    size = if (compact) CoButtonSize.Small else CoButtonSize.Large,
                    enabled = choice !in guesses,
                )
            }
        }
    }
}

/** 上下两条滑动提示：跟着手指的位移由次要色变成主色、变实。 */
@Composable
private fun SwipeHint(glyph: Glyph, text: String, progress: Float) {
    val c = CoTokens.Color
    val color = lerp(c.label2.current, c.label1.current, progress)
    Row(Modifier.alpha(0.6f + 0.4f * progress).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        GlyphIcon(glyph, color, size = 20.dp)
        Spacer(Modifier.width(6.dp))
        CoText(text, style = CoTokens.Type.bodyM, color = color)
    }
}
