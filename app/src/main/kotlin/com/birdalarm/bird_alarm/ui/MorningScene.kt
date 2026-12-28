package com.birdalarm.bird_alarm.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import click.erikaalk.coloroskit.coThemeColor
import click.erikaalk.coloroskit.components.CoCard
import click.erikaalk.coloroskit.components.CoProgressBar
import click.erikaalk.coloroskit.tokens.CoTokens
import click.erikaalk.coloroskit.tokens.LocalCoDark
import com.birdalarm.bird_alarm.SetupStep
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

private val LocalJourney = staticCompositionLocalOf<State<Float>> { error("缺少引导进度") }

@Composable
internal fun MorningJourney(step: SetupStep, content: @Composable () -> Unit) {
    val position = animateFloatAsState(
        targetValue = when (step) {
            SetupStep.Permissions -> 0f
            SetupStep.Key -> 1f
            SetupStep.Choice -> 2f
            SetupStep.Location -> 3f
            else -> 4f
        },
        animationSpec = CoTokens.Motion.Effects.slow.spec(0.001f), label = "晨鸟飞行",
    )
    CompositionLocalProvider(LocalJourney provides position, content = content)
}

@Composable
internal fun SetupHeader(step: Int, title: String) {
    val space = CoTokens.List
    val journey = LocalJourney.current
    val dark = LocalCoDark.current
    CoCard(contentPadding = PaddingValues(0.dp)) {
        Spacer(Modifier.fillMaxWidth().height(152.dp).graphicsLayer { clip = true }.drawWithCache {
            val terrain = Terrain(size.width, size.height)
            onDrawBehind { landscape(journey.value, dark, terrain) }
        })
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = space.cardMarginH, vertical = space.paddingH)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText("第 $step 步，共 3 步", style = CoTokens.Type.bodyXS.toTextStyle().copy(color = coThemeColor.primaryText.current))
            JourneyProgress(journey)
        }
        Spacer(Modifier.height(6.dp))
        BasicText(title, style = CoTokens.Type.headlineM.toTextStyle().copy(color = CoTokens.Color.label1.current))
    }
}

@Composable
private fun JourneyProgress(journey: State<Float>) {
    CoProgressBar(((journey.value + 1f) / 3f).coerceAtMost(1f), Modifier.width(72.dp))
}

// 只在画布尺寸变化时创建整幅山林轮廓。翻页时各层按远近移动。
private class Terrain(val w: Float, val h: Float) {
    private fun ridge(base: Float) = Path().apply {
        moveTo(0f, h)
        for (i in 0..260) {
            val phase = i * .01f
            val y = base + .092 * sin(phase * 8.0 + base * 9) + .037 * sin(phase * 17.0)
            lineTo(w * phase, h * y.toFloat())
        }
        lineTo(2.6f * w, h)
        close()
    }
    val far = ridge(.57f)
    val near = ridge(.69f)
    val ground = ridge(.91f)
    val trees = Path().apply {
        moveTo(-.04f * w, h)
        for (i in 0..55) {
            val x = w * i * .044f
            val y = h * (.78f + .08f * sin(i * .37f))
            val height = h * (.08f + (i * 7 % 11) * .013f)
            lineTo(x - w * .022f, y)
            lineTo(x, y - height)
            lineTo(x + w * .022f, y)
        }
        lineTo(2.45f * w, h)
        close()
    }
}

private fun DrawScope.landscape(t: Float, dark: Boolean, terrain: Terrain) {
    val h = size.height
    val w = size.width
    val light = (t / 3f).coerceIn(0f, 1f)
    val high = if (dark) Color(0xFF142C43) else lerp(Color(0xFFA6DAD8), Color(0xFF91DAD7), light)
    val low = if (dark) Color(0xFF75655F) else lerp(Color(0xFFFFDBA3), Color(0xFFFFF3C7), light)
    drawRect(Brush.verticalGradient(listOf(high, low), endY = h * .8f))
    val sun = Offset(w * (.74f - .105f * t), h * (.55f - light * .33f))
    val glow = if (dark) Color(0xFFFFBC80) else Color(0xFFFFF4BC)
    for (i in 3 downTo 1) drawCircle(glow.copy(alpha = .14f), h * (.14f + i * .065f), sun)
    drawCircle(glow, h * .15f, sun)
    for (i in 0..3) {
        val x = w * (.15f + i * .31f - t * .055f)
        val y = h * (.15f + i % 2 * .14f)
        drawLine(Color.White.copy(alpha = if (dark) .12f else .5f), Offset(x, y), Offset(x + .22f * h, y), h * .018f, StrokeCap.Round)
        drawLine(Color.White.copy(alpha = .3f), Offset(x + .12f * h, y - h * .035f), Offset(x + .28f * h, y - h * .035f), h * .012f, StrokeCap.Round)
    }
    translate(-w * .08f * t) { drawPath(terrain.far, if (dark) Color(0xFF365263) else Color(0xFF98C6B5)) }
    translate(-w * .16f * t) { drawPath(terrain.near, if (dark) Color(0xFF224654) else Color(0xFF5CA89B)) }
    val forest = if (dark) Color(0xFF143640) else Color(0xFF247E74)
    translate(-w * .31f * t) { drawPath(terrain.trees, forest) }
    val ink = if (dark) Color(0xFF092B32) else Color(0xFF10524C)
    translate(-w * .39f * t) { drawPath(terrain.ground, ink) }
    for (i in 0..2) {
        val center = Offset(w * (.94f - t * .18f - i * .065f), h * (.13f + i % 2 * .055f + i * .017f))
        val r = h * (.035f - i * .005f)
        val wing = r * (.55f + .28f * sin(t * 13f + i))
        val mark = Path().apply {
            moveTo(center.x - r, center.y - wing)
            quadraticTo(center.x - r * .35f, center.y - wing, center.x, center.y)
            quadraticTo(center.x + r * .35f, center.y - wing, center.x + r, center.y - wing)
        }
        drawPath(mark, if (dark) Color(0xFFB6D8C8) else ink, style = Stroke(h * .009f, cap = StrokeCap.Round))
    }
    // 每次落脚的位置由同一根分枝的世界坐标决定，飞行中的高度和振翅幅度随距离变化。
    val advance = t.coerceAtMost(2f)
    val perch = w * (.25f + .2f * advance)
    for (i in 0..4) {
        val x = perch + (i - t) * w * 1.18f
        if (x < -.46f * w || x > 1.46f * w) continue
        val side = if (i == 0) -1f else 1f
        val branch = Path().apply {
            moveTo(x + side * w * .46f, h * 1.12f)
            quadraticTo(x + side * w * .22f, h * .78f, x - side * h * .36f, h * .755f)
            quadraticTo(x + side * w * .22f, h * .75f, x + side * w * .46f, h * 1.02f)
            close()
        }
        drawPath(branch, Color(0xFF513F32))
        for (j in 0..4) {
            val leaf = Offset(x + side * h * (.29f + j * .1f), h * (.81f + j * .023f))
            rotate(side * (if (j % 2 == 0) -57f else 40f), leaf) {
                drawOval(if (j % 2 == 0) Color(0xFF85C973) else Color(0xFF4DA77A),
                    leaf - Offset(h * .025f, h * .035f), Size(h * .19f, h * .075f))
            }
        }
    }
    val flight = abs(sin(PI * t)).toFloat()
    val feet = Offset(perch, h * (.765f - .19f * flight))
    translate(feet.x, feet.y) {
        scale(h / 255f, h / 255f, Offset.Zero) { perchedBird(t, flight, dark) }
    }
}

private fun DrawScope.perchedBird(t: Float, flight: Float, dark: Boolean) {
    val ink = Color(0xFF163B3A)
    val green = Color(0xFF14A38F)
    val cream = Color(0xFFFFF0BE)
    val outline = Stroke(3.5f, cap = StrokeCap.Round)
    for (x in listOf(-9f, 10f)) {
        drawLine(ink, Offset(x, -28f), Offset(x - 4f, -flight * 16), 4f, StrokeCap.Round)
    }
    rotate(-10f * flight, Offset(0f, -52f)) {
        drawLine(ink, Offset(-21f, -41f), Offset(-65f, -22f), 15f, StrokeCap.Round)
        drawLine(green, Offset(-21f, -41f), Offset(-65f, -22f), 9f, StrokeCap.Round)
        drawOval(green, Offset(-42f, -118f), Size(89f, 104f))
        drawOval(cream, Offset(-22f, -80f), Size(65f, 64f))
        drawOval(ink, Offset(-42f, -118f), Size(89f, 104f), style = outline)
        val pivot = Offset(-22f, -59f)
        rotate(flight * (42f + 68f * sin(t * 16f)), pivot) {
            drawOval(Color(0xFF08796E), Offset(-56f, -72f), Size(53f, 37f))
            drawArc(ink, 30f, 167f, false, Offset(-56f, -72f), Size(53f, 37f), style = outline)
        }
        drawCircle(ink, 6.5f, Offset(23f, -88f))
        drawCircle(Color.White, 2f, Offset(25f, -90f))
        drawCircle(Color(0xFFFF9E88), 6f, Offset(30f, -72f))
        val bill = Path().apply {
            moveTo(43f, -86f)
            lineTo(67f, -77f)
            lineTo(43f, -68f)
            close()
        }
        drawPath(bill, Color(0xFFFFA83B))
        drawPath(bill, ink, style = outline)
        val clock = Offset(-32f, -107f)
        drawCircle(cream, 24f, clock)
        drawCircle(ink, 24f, clock, style = outline)
        drawLine(ink, clock, clock + Offset(0f, -15f), 3.5f, StrokeCap.Round)
        rotate(t * 30f, clock) { drawLine(ink, clock, clock + Offset(11f, 5f), 3.5f, StrokeCap.Round) }
    }
    val song = (1f - abs(t - 1f)).coerceIn(0f, 1f)
    if (song > 0f) for (i in 0..2) {
        val note = Offset(87f + i * 22f, -90f - i * 15f - song * 8f)
        val tint = (if (dark) cream else ink).copy(alpha = song)
        drawCircle(tint, 5f, note)
        drawLine(tint, note + Offset(4f, 0f), note + Offset(4f, -17f), 3f, StrokeCap.Round)
        drawLine(tint, note + Offset(4f, -17f), note + Offset(12f, -14f), 3f, StrokeCap.Round)
    }
}
