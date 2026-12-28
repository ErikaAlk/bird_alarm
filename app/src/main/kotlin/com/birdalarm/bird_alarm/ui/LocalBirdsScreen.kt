package com.birdalarm.bird_alarm.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import click.erikaalk.coloroskit.components.*
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.*

@Composable
internal fun LocalBirdsScreen(onBack: () -> Unit, finish: (() -> Unit)? = null) {
    val prompt = rememberApiKeyPrompt()
    val context = LocalContext.current
    var sheet by rememberSaveable { mutableStateOf<PlaceSheet?>(null) }
    PlaceSheets(sheet, enable = null) { sheet = it }
    val month = rememberMinuteClock().value.monthValue
    LaunchedEffect(Unit) {
        BirdPlace.follow(context, opened = true)
        AvailableBirds.loadRemaining(context)
        Store.ensureNames()
    }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val candidates = remember(Store.names, Store.calendar, month) { localCandidates(Store.names, Store.calendar, month) }
    val missing = candidates.filter { Store.soundFor(it)?.nativeRef == null }
    val pool = missing.filterNot(AvailableBirds::unavailable)
    val batch = AvailableBirds.running
    if (choosing) TextSheet(
        title = "随机下载", initial = minOf(20, pool.size).toString(), label = "数量",
        footer = "从音库中还没有的 ${pool.size} 种当地鸟类里随机挑选，没有可用录音的会换成其他鸟种。",
        keyboardType = KeyboardType.Number, confirm = "下载",
        validate = { if (it.trim().toIntOrNull() in 1..pool.size) null else "请输入 1 到 ${pool.size} 之间的整数" },
        onSave = {
            AvailableBirds.download(context, pool.shuffled(), it.trim().toInt())
            null
        },
        onDismiss = { choosing = false },
    )
    val actions = if (finish == null) emptyList() else listOf(CoBarAction("完成", onClick = finish, text = "完成"))
    BirdPage(if (finish == null) "当地鸟鸣" else GUIDE_TITLE, onBack = onBack, actions = actions, largeTitle = finish == null) {
        if (finish != null) item { SetupHeader(3, "挑选喜欢的鸟鸣") }
        if (Store.libraryReadOnly) {
            item { Footer("音库记录无法读取，请先恢复完整备份。") }
            return@BirdPage
        }
        item(key = "place") {
            CardGroup {
                if (Store.city.isNotBlank()) row { p -> PlaceRow(p, enabled = !batch) { sheet = it } }
                else {
                    row { p -> CoListItem("使用当前位置", p, onClick = { sheet = PlaceSheet.Locate }) }
                    row { p -> CoListItem("选择城市", p, onClick = { sheet = PlaceSheet.City }) }
                }
            }
        }
        item(key = "placeFooter") { Footer("查询周围 100 公里的鸟类时，大致位置会发给 iNaturalist。") }
        groupGap("placeGap")
        if (Store.settings.xenoApiKey.isBlank()) {
            item(key = "apiKey") {
                CoListItem("填写 xeno-canto API Key", CoCardPosition.Full, summary = "填写后可下载当地鸟鸣", onClick = prompt)
            }
            groupGap("apiKeyGap")
        }
        if (Store.city.isBlank()) return@BirdPage
        item(key = "scan") {
            StatusLine(when {
                Store.names.isEmpty() -> "正在读取鸟种名录…"
                else -> "全年有记录 ${candidates.size} 种，音库已有 ${candidates.size - missing.size} 种" +
                    if (missing.size > pool.size) "，${missing.size - pool.size} 种暂无录音" else ""
            })
        }
        if (batch) {
            groupGap("activeBatch")
            val stopping = AvailableBirds.stoppedByUser
            stepButton(if (stopping) "正在停止" else "停止批量下载", enabled = !stopping, action = AvailableBirds::stop)
            item { Footer(AvailableBirds.batchStatus + if (stopping) "。" else "。退到后台后继续下载，可在通知中查看进度。") }
        }
        val unfinished = AvailableBirds.remaining
        if (!batch && unfinished != null && Store.names.isNotEmpty() && Store.settings.xenoApiKey.isNotBlank()) {
            groupGap("resumeGap")
            stepButton("继续上次下载（剩余 ${unfinished.limit ?: unfinished.birds.size} 种）", secondary = true) { AvailableBirds.resume(context) }
        }
        if (!batch && pool.isNotEmpty() && Store.settings.xenoApiKey.isNotBlank()) {
            groupGap("downloadGap")
            stepButton("全部下载（${pool.size} 种）") { AvailableBirds.download(context, pool) }
            if (pool.size > 1) {
                groupGap("randomGap")
                stepButton("随机下载", secondary = true) { choosing = true }
            }
        }
        if (!batch && AvailableBirds.batchStatus.isNotBlank()) item { Footer(AvailableBirds.batchStatus) }
        if (candidates.isNotEmpty()) {
            item { CoCategoryTitle("当地鸟类，${month} 月有记录的在前") }
            itemsIndexed(candidates, key = { _, bird -> bird.sci }) { index, bird ->
                SpeciesRow(bird, positionOf(index, candidates.size), prompt)
            }
        }
    }
}
