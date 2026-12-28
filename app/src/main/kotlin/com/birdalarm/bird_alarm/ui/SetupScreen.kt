package com.birdalarm.bird_alarm.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import click.erikaalk.coloroskit.components.*
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.BirdPlace
import com.birdalarm.bird_alarm.SetupStep
import com.birdalarm.bird_alarm.Store
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/** 引导各步共用的顶栏标题，每步的标题写在插画下面。 */
internal const val GUIDE_TITLE = "使用引导"
private const val ACCOUNT = "https://xeno-canto.org/account"

@Composable
internal fun AccountLink() {
    val context = LocalContext.current
    val intent = remember { Intent(Intent.ACTION_VIEW, Uri.parse(ACCOUNT)) }
    CoListItem("获取 API Key", CoCardPosition.Full, summary = ACCOUNT,
        trailing = CoTrailing.Custom { GlyphIcon(Glyph.External, CoTokens.Color.label3.current) },
        onClick = { context.startActivity(intent) })
}

internal fun LazyListScope.stepButton(title: String, enabled: Boolean = true, secondary: Boolean = false, action: () -> Unit) {
    item {
        CoButton(title, action, Modifier.fillMaxWidth().padding(horizontal = CoTokens.List.cardMarginH),
            type = if (secondary) CoButtonType.Secondary else CoButtonType.Primary, enabled = enabled)
    }
}

@Composable
internal fun SetupScreen(exit: (() -> Unit)? = null) {
    var replay by rememberSaveable { mutableStateOf(SetupStep.Permissions) }
    val current = if (exit == null) Store.setupStep else replay
    // 引导完成后保留最后一步的画面，直到离开
    val shown = remember { arrayOf(current) }
    if (current != SetupStep.Done) shown[0] = current
    val step = shown[0]
    fun go(next: SetupStep) {
        if (current == SetupStep.Done) return
        if (exit == null) Store.advanceSetup(next)
        else if (next == SetupStep.Done) exit()
        else replay = next
    }
    val previous = when (step) {
        SetupStep.Key -> SetupStep.Permissions
        SetupStep.Choice -> SetupStep.Key
        SetupStep.Location, SetupStep.Catalog -> SetupStep.Choice
        else -> null
    }
    val back = {
        BirdPlace.cancel()
        if (previous != null) go(previous)
    }
    var choosingCity by rememberSaveable { mutableStateOf(false) }
    BackHandler(previous != null && current != SetupStep.Done, onBack = back)
    val progress = rememberGuideProgress(step)
    val weights = rememberGuideWeights(step)
    // 插画卡、进度和顶栏留在原位，其余内容先淡出再淡入
    SharedTransitionLayout(Modifier.fillMaxSize().background(CoTokens.Color.bgGrouped.current)) {
        AnimatedContent(step, transitionSpec = {
            fadeIn(tween(CoTokens.Motion.Duration.fast, CoTokens.Motion.Duration.moment)) togetherWith fadeOut(tween(CoTokens.Motion.Duration.moment))
        }, label = "引导步骤") { shownStep -> CompositionLocalProvider(LocalGuide provides GuideMotion(this@SharedTransitionLayout, this, progress, weights)) { when (shownStep) {
            SetupStep.Permissions -> SetupPermissions(exit) { go(SetupStep.Key) }
            SetupStep.Key -> KeyStep(back) { go(SetupStep.Choice) }
            SetupStep.Choice -> BirdPage(GUIDE_TITLE, onBack = back, largeTitle = false) {
                item { SetupHeader(3, "想听附近的鸟鸣吗？") }
                item {
                    CoListItem("按月份选鸟", CoCardPosition.Full, summary = "从周围 100 公里内当月有记录的鸟种中随机播放。")
                }
                item { Footer("选择下载后申请大致位置，经纬度保留一位小数后发给 iNaturalist。也可手动选择城市。") }
                groupGap("local")
                stepButton(if (Store.settings.xenoApiKey.isBlank()) "填写密钥后下载" else "下载当地鸟鸣") {
                    go(if (Store.settings.xenoApiKey.isBlank()) SetupStep.Key else SetupStep.Location)
                }
                groupGap("skip")
                stepButton("暂不下载", secondary = true) { go(SetupStep.Done) }
            }
            SetupStep.Location -> BirdPage(GUIDE_TITLE, onBack = back, largeTitle = false) {
                item { SetupHeader(3, "查找附近的鸟") }
                item {
                    LocalLocation(enable = true, chooseCity = {
                        BirdPlace.cancel()
                        choosingCity = true
                    }) { go(SetupStep.Catalog) }
                    if (choosingCity) CitySheet(enable = true) { choosingCity = false }
                }
                groupGap("skip")
                stepButton("暂不下载", secondary = true) {
                    BirdPlace.cancel()
                    go(SetupStep.Done)
                }
            }
            SetupStep.Catalog -> LocalBirdsScreen(back, finish = { go(SetupStep.Done) })
            SetupStep.Done -> Unit
        } } }
    }
}

@Composable
private fun KeyStep(back: () -> Unit, next: () -> Unit) {
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf(Store.settings.xenoApiKey) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    BirdPage(GUIDE_TITLE, Modifier.imePadding(), onBack = back, largeTitle = false) {
        item { SetupHeader(2, "解锁更多鸟鸣") }
        item { AccountLink() }
        item { Footer("登录并验证邮箱后，从账户页复制密钥。密钥用于向 xeno-canto 查询录音。") }
        groupGap("key")
        item {
            CoCard(contentPadding = PaddingValues(horizontal = CoTokens.List.paddingH)) {
                CoTextField(value, { value = it; error = null }, label = "粘贴 API Key", error = error, enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation())
            }
        }
        groupGap("continue")
        stepButton("保存并继续", value.isNotBlank() && !saving) {
            saving = true
            scope.launch {
                val saved = Store.setApiKey(value)
                if (!isActive) return@launch
                if (saved) next()
                else error = "无法保存密钥，请检查设备存储空间"
                saving = false
            }
        }
        groupGap("skip")
        stepButton(if (Store.settings.xenoApiKey.isBlank()) "稍后填写" else "保留原密钥", enabled = !saving, secondary = true, action = next)
    }
}
