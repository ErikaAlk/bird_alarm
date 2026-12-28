package com.birdalarm.bird_alarm.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import click.erikaalk.coloroskit.CoText
import click.erikaalk.coloroskit.coThemeColor
import click.erikaalk.coloroskit.components.CoCard
import click.erikaalk.coloroskit.components.CoProgressBar
import click.erikaalk.coloroskit.tokens.CoTokens
import click.erikaalk.coloroskit.tokens.LocalCoDark
import com.birdalarm.bird_alarm.R
import com.birdalarm.bird_alarm.SetupStep
import kotlin.math.roundToInt

/** 引导插画，每幅直接画出这一步的用处。 */
internal enum class GuideScene {
    /** 手机响铃页。 */
    Ring,
    /** 钥匙打开三条鸟鸣录音。 */
    Unlock,
    /** 地图上以所在地为中心，周围有三种鸟。 */
    Nearby,
    /** 三条可以下载的鸟鸣录音。 */
    Recordings;

    companion object {
        fun of(step: SetupStep) = when (step) {
            SetupStep.Permissions -> Ring
            SetupStep.Key -> Unlock
            SetupStep.Choice, SetupStep.Location -> Nearby
            SetupStep.Catalog, SetupStep.Done -> Recordings
        }
    }
}

/**
 * 引导各步共用的画面。插画卡、进度和顶栏在换步时留在原位，只有下面的内容更换。
 * [weights] 是每幅插画的占比，总和始终为 1。同一只鸟、同一张卡片在各幅中的位置按占比混合，所以换步时直接变形过去。
 */
internal class GuideMotion(
    val shared: SharedTransitionScope,
    val page: AnimatedVisibilityScope,
    val progress: State<Float>,
    val weights: List<State<Float>>,
)

internal val LocalGuide = staticCompositionLocalOf<GuideMotion?> { null }

/** 在引导里换步时留在原位的部件。引导以外的页面不受影响。 */
@Composable
internal fun Modifier.guideShared(key: String): Modifier {
    val guide = LocalGuide.current ?: return this
    return with(guide.shared) { this@guideShared.sharedElement(rememberSharedContentState(key), guide.page) }
}

@Composable
internal fun rememberGuideWeights(step: SetupStep): List<State<Float>> {
    val current = GuideScene.of(step)
    return GuideScene.entries.map {
        animateFloatAsState(if (it == current) 1f else 0f, CoTokens.Motion.Effects.slow.spec(0.001f), label = "引导插画")
    }
}

@Composable
internal fun rememberGuideProgress(step: SetupStep) = animateFloatAsState(
    when (step) {
        SetupStep.Permissions -> 1f
        SetupStep.Key -> 2f
        else -> 3f
    } / 3f,
    CoTokens.Motion.Effects.slow.spec(0.001f), label = "引导进度",
)

@Composable
internal fun SetupHeader(step: Int, title: String) {
    val space = CoTokens.List
    val dark = LocalCoDark.current
    val guide = checkNotNull(LocalGuide.current) { "引导页头只能用在引导里" }
    val screen = ImageBitmap.imageResource(if (dark) R.drawable.guide_ring_dark else R.drawable.guide_ring_light)
    CoCard(Modifier.guideShared("插画"), contentPadding = PaddingValues(0.dp)) {
        Spacer(Modifier.fillMaxWidth().height(GuideHeight.dp).clipToBounds().drawBehind {
            // 纵向固定为 GuideHeight 个单位，横向以中线为 0
            val k = size.height / GuideHeight
            drawRect(if (dark) Color(0xFF1B3B34) else Color(0xFFD9F1E9))
            translate(size.width / 2) {
                scale(k, k, Offset.Zero) { guide(guide.weights.map { it.value }, dark, screen, size.width / k / 2) }
            }
        })
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = space.cardMarginH, vertical = space.paddingH)) {
        Row(Modifier.guideShared("进度"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CoText("第 $step 步，共 3 步", style = CoTokens.Type.bodyXS, color = coThemeColor.primaryText.current)
            CoProgressBar(guide.progress.value, Modifier.width(72.dp))
        }
        Spacer(Modifier.height(6.dp))
        CoText(title, style = CoTokens.Type.headlineM)
    }
}

private const val GuideHeight = 152
private const val Middle = GuideHeight / 2f

/** 地图上查询范围的圆心。 */
private val Center = Offset(0f, 84f)

private val Ink = Color(0xFF22332F)
private val Green = Color(0xFF14A38F)
private val Orange = Color(0xFFFFA13D)
private val Blue = Color(0xFF4C8DD6)
private val Coral = Color(0xFFF0705A)
private val Gold = Color(0xFFFFB52E)
private val Birds = listOf(Green, Orange, Blue)
private val round = StrokeCap.Round

/** 手机从卡片底部露出上半部分，屏幕的高宽比与响铃页截图一致。 */
private val Phone = Rect(Offset(-43f, 10f), Size(86f, 168f))
private val PhoneScreen = Phone.deflate(4f)

private fun DrawScope.guide(weights: List<Float>, dark: Boolean, screen: ImageBitmap, half: Float) {
    val (ring, unlock, nearby, recordings) = weights.map { it.coerceIn(0f, 1f) }
    fun mix(a: Float, b: Float, c: Float, d: Float) = a * ring + b * unlock + c * nearby + d * recordings
    fun mix(a: Rect, b: Rect, c: Rect, d: Rect) =
        Rect(mix(a.left, b.left, c.left, d.left), mix(a.top, b.top, c.top, d.top), mix(a.right, b.right, c.right, d.right), mix(a.bottom, b.bottom, c.bottom, d.bottom))

    if (nearby > 0f) map(nearby, dark, half)
    if (ring > 0f) {
        waves(ring, dark)
        phone(ring * ring, dark, screen)
    }

    val slice = (GuideHeight - PhoneScreen.top) / 3
    // 三张卡片：由手机屏幕的上中下三段展开成录音，再收成地图上的圆形头像
    val surface = if (dark) Color(0xFF2C5148) else Color.White
    val rows = unlock + recordings
    val cards = Birds.indices.map { i ->
        val top = 12f + i * 44f
        fun row(left: Float) = Rect(Offset(left, top), Size(150f, 40f))
        val spot = Center + Spots[i]
        mix(Rect(Offset(PhoneScreen.left, PhoneScreen.top + i * slice), Size(PhoneScreen.width, slice)), row(-26f), Rect(spot, 18f), row(-75f))
    }
    val shown = 1f - ring
    val cover = (shown * 5f).coerceAtMost(1f)
    cards.forEachIndexed { i, card ->
        if (shown <= 0f) return@forEachIndexed
        drawRoundRect(surface.copy(alpha = cover), card.topLeft, card.size, CornerRadius(mix(6f, 12f, 18f, 12f)))
        birdHead(Offset(mix(card.center.x, card.left + 23f, card.center.x, card.left + 23f), card.center.y), 11.5f, Birds[i], dark, shown)
        if (rows > 0f) recording(card, i, rows * rows, unlock * unlock, recordings * recordings, dark)
    }
    if (nearby > 0f) pin(nearby)
    // 钥匙从左侧进来，去地图时转成竖直并缩进定位标记里
    if (unlock > 0f) key(Offset(mix(-half - 90f, -104f, 0f, -half - 90f), Middle + mix(0f, 0f, -24f, 0f)), nearby, unlock)
}

private val Spots = listOf(Offset(66f, -24f), Offset(-66f, -14f), Offset(42f, 44f))

private fun DrawScope.waves(shown: Float, dark: Boolean) {
    val color = if (dark) Color(0xFF6FD6BF) else Green
    for (i in 0..2) {
        val r = 62f + i * 20f * shown
        for (start in listOf(-28f, 152f)) {
            drawArc(color.copy(alpha = (0.9f - i * 0.27f) * shown), start, 56f, false, Offset(-r, Middle - r), Size(r * 2, r * 2), style = Stroke(5f, cap = round))
        }
    }
}

private fun DrawScope.phone(shown: Float, dark: Boolean, screen: ImageBitmap) {
    drawRoundRect((if (dark) Color(0xFF5C7A72) else Ink).copy(alpha = shown), Phone.topLeft, Phone.size, CornerRadius(14f))
    clipPath(Path().apply { addRoundRect(RoundRect(PhoneScreen, CornerRadius(11f))) }) {
        drawImage(screen, dstOffset = IntOffset(PhoneScreen.left.roundToInt(), PhoneScreen.top.roundToInt()),
            dstSize = IntSize(PhoneScreen.width.roundToInt(), PhoneScreen.height.roundToInt()), alpha = shown, filterQuality = FilterQuality.High)
    }
}

/** 录音卡片里的声音波形和行尾图标。 */
private fun DrawScope.recording(card: Rect, row: Int, wave: Float, play: Float, download: Float, dark: Boolean) {
    val bars = listOf(5f, 11f, 18f, 9f, 15f, 22f, 12f, 7f, 16f, 10f, 5f)
    val middle = card.center.y
    bars.indices.forEach { i ->
        val h = bars[(i + row * 4) % bars.size] * wave
        val x = card.left + card.width * (50f + i * 6f) / 150f
        drawLine(Birds[row].copy(alpha = wave), Offset(x, middle - h / 2), Offset(x, middle + h / 2), 3f, round)
    }
    val end = Offset(card.left + card.width * 132f / 150f, middle)
    val ink = if (dark) Color(0xFFE4EFE9) else Ink
    if (download > 0f) drawPath(Path().apply {
        moveTo(end.x, end.y - 8f); lineTo(end.x, end.y + 3f)
        moveTo(end.x - 5f, end.y - 2f); lineTo(end.x, end.y + 3f); lineTo(end.x + 5f, end.y - 2f)
        moveTo(end.x - 7f, end.y + 8f); lineTo(end.x + 7f, end.y + 8f)
    }, ink.copy(alpha = download), style = Stroke(2.5f, cap = round, join = StrokeJoin.Round))
    if (play > 0f) drawPath(Path().apply {
        moveTo(end.x - 4f, end.y - 7f); lineTo(end.x + 7f, end.y); lineTo(end.x - 4f, end.y + 7f); close()
    }, ink.copy(alpha = play))
}

private fun DrawScope.key(at: Offset, turn: Float, shown: Float) = translate(at.x, at.y) {
    rotate(90f * turn, Offset.Zero) {
        scale(1f - 0.5f * turn, 1f - 0.5f * turn, Offset.Zero) {
            // 先画深色轮廓，再画钥匙本身
            for ((color, extra) in listOf(Ink.copy(alpha = shown) to 5f, Gold.copy(alpha = shown) to 0f)) {
                drawPath(Path().apply {
                    addOval(Rect(Offset.Zero, 15f))
                    moveTo(20f, 0f); lineTo(65f, 0f); lineTo(65f, 12f)
                    moveTo(50f, 0f); lineTo(50f, 15f)
                }, color, style = Stroke(9f + extra, cap = round, join = StrokeJoin.Round))
            }
        }
    }
}

private fun DrawScope.map(shown: Float, dark: Boolean, half: Float) {
    val h = GuideHeight.toFloat()
    // 绿地、河流、道路
    val park = (if (dark) Color(0xFF28564A) else Color(0xFFB9E3CF)).copy(alpha = shown)
    drawRoundRect(park, Offset(-half + 14f, 14f), Size(74f, 46f), CornerRadius(10f))
    drawRoundRect(park, Offset(half - 96f, 98f), Size(80f, 70f), CornerRadius(10f))
    val river = Path().apply { moveTo(half * 0.35f, -10f); cubicTo(half * 0.75f, 40f, half * 0.45f, 80f, half + 10f, 88f) }
    drawPath(river, (if (dark) Color(0xFF2F5F80) else Color(0xFF9CCDEB)).copy(alpha = shown), style = Stroke(16f))
    val road = Path().apply {
        moveTo(-half, 118f); lineTo(half, 66f)
        moveTo(-half * 0.45f, -5f); lineTo(-half * 0.28f, h + 5f)
        moveTo(-half, 74f); lineTo(-half * 0.36f, 78f)
    }
    drawPath(road, (if (dark) Color(0xFF3B6459) else Color.White).copy(alpha = shown), style = Stroke(7f))
    // 查询范围
    val range = if (dark) Color(0xFF6FD6BF) else Green
    drawCircle(range.copy(alpha = 0.18f * shown), 64f * shown, Center)
    drawCircle(range.copy(alpha = shown), 64f * shown, Center, style = Stroke(2.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 6f))))
}

/** 所在地标记，针尖落在查询范围的圆心。 */
private fun DrawScope.pin(shown: Float) = translate(Center.x, Center.y) {
    scale(shown, shown, Offset.Zero) {
        val shape = Path().apply {
            moveTo(0f, 0f)
            cubicTo(-6f, -14f, -19f, -20f, -19f, -34f)
            cubicTo(-19f, -58f, 19f, -58f, 19f, -34f)
            cubicTo(19f, -20f, 6f, -14f, 0f, 0f)
            close()
        }
        drawPath(shape, Coral.copy(alpha = shown))
        drawCircle(Color.White.copy(alpha = shown), 7.5f, Offset(0f, -34f))
    }
}

/** 朝右的小鸟头像，[r] 是头的半径。 */
private fun DrawScope.birdHead(at: Offset, r: Float, color: Color, dark: Boolean, shown: Float) = translate(at.x - r * 0.2f, at.y) {
    val beak = Path().apply { moveTo(r * 0.8f, -r * 0.4f); lineTo(r * 1.6f, 0f); lineTo(r * 0.8f, r * 0.4f); close() }
    drawPath(beak, (if (color == Orange) Coral else Gold).copy(alpha = shown))
    drawCircle(color.copy(alpha = shown), r, Offset.Zero)
    drawCircle(Color(0xFFFFEFBD).copy(alpha = shown), r * 0.5f, Offset(r * 0.2f, r * 0.42f))
    drawCircle((if (dark) Color(0xFF14211E) else Ink).copy(alpha = shown), r * 0.18f, Offset(r * 0.38f, -r * 0.25f))
}
