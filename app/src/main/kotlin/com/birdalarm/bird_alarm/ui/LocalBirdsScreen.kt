package com.birdalarm.bird_alarm.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import click.erikaalk.coloroskit.components.*
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.*
import kotlinx.coroutines.delay

internal data class VerifiedBirds(
    val birds: List<BirdName>,
    val scanned: Int,
    val scanning: Boolean,
    val error: String?,
    val retry: () -> Unit,
)

@Composable
internal fun rememberVerifiedBirds(candidates: List<BirdName>, debounce: Boolean = false): VerifiedBirds {
    val api = Store.settings.xenoApiKey
    var attempt by remember { mutableIntStateOf(0) }
    val allowed = api.isNotBlank() && !Store.libraryReadOnly
    return key(candidates, api, attempt) {
        var scanned by remember { mutableIntStateOf(0) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(allowed) {
            if (!allowed || candidates.isEmpty()) return@LaunchedEffect
            if (debounce) delay(400)
            queryData({ error = it }, xeno = true) {
                candidates.forEachIndexed { index, bird ->
                    if (Store.soundFor(bird)?.nativeRef == null) AvailableBirds.lookup(bird)
                    scanned = index + 1
                }
            }
        }
        val birds = candidates.filter { Store.soundFor(it)?.nativeRef != null || allowed && AvailableBirds.verified(it) != null }
        VerifiedBirds(birds, scanned, allowed && scanned < candidates.size && error == null, error) { attempt++ }
    }
}

@Composable
internal fun LocalBirdsScreen(onBack: () -> Unit, finish: (() -> Unit)? = null) {
    val prompt = rememberApiKeyPrompt()
    var locating by rememberSaveable { mutableStateOf(false) }
    val month = rememberMinuteClock().value.monthValue
    LaunchedEffect(Unit) { Store.ensureNames() }
    val candidates = remember(Store.names, Store.calendar, month, locating) {
        if (locating) emptyList() else localCandidates(Store.names, Store.calendar, month)
    }
    val list = rememberVerifiedBirds(candidates)
    val missing = list.birds.filter { Store.soundFor(it)?.nativeRef == null }
    val batch = AvailableBirds.queued.isNotEmpty()
    val actions = if (finish == null) emptyList() else listOf(CoBarAction("完成", onClick = finish, text = "完成"))
    BirdPage("当地鸟鸣", onBack = onBack, actions = actions, largeTitle = finish == null) {
        if (finish != null) item { SetupHeader(3, "挑选喜欢的鸟鸣") }
        if (batch) {
            stepButton("停止批量下载", action = AvailableBirds::stop)
            item { Footer(AvailableBirds.batchStatus) }
            groupGap("activeBatch")
        }
        if (Store.libraryReadOnly) {
            item { Footer("音库记录无法读取，请先恢复完整备份。") }
            return@BirdPage
        }
        if (Store.settings.xenoApiKey.isBlank()) {
            item { CoListItem("填写 xeno-canto API Key", CoCardPosition.Full, onClick = prompt) }
            return@BirdPage
        }
        if (locating) {
            item { LocalLocation { locating = false } }
            item { CoListItem("取消定位", CoCardPosition.Full, onClick = { locating = false }) }
            return@BirdPage
        }
        item {
            CoListItem(if (Store.city.isEmpty()) "获取大致位置" else Store.city, CoCardPosition.Full,
                summary = if (finish == null) "使用大致位置向 iNaturalist 查询周围 100 公里的鸟类" else null,
                trailing = CoTrailing.Status(if (Store.city.isBlank()) "定位" else "重新定位", arrow = false),
                enabled = !batch, onClick = { locating = true })
        }
        if (Store.city.isEmpty()) return@BirdPage
        item {
            StatusLine(when {
                Store.names.isEmpty() -> "正在读取鸟种名录…"
                list.scanning -> "正在检查录音 ${list.scanned}/${candidates.size}，已找到 ${list.birds.size} 种"
                list.error != null -> "录音检查中断"
                list.birds.isEmpty() -> "没有找到可用的当地录音"
                else -> "全年共 ${list.birds.size} 种，${month} 月有记录的鸟种排在前面"
            })
        }
        if (list.error != null) {
            item { CoListItem("重试", CoCardPosition.Full, summary = list.error, onClick = list.retry) }
            item { CoListItem("修改 API Key", CoCardPosition.Full, onClick = prompt) }
        }
        if (!batch && (missing.isNotEmpty() || list.scanning)) {
            item {
                val title = when {
                    list.scanning -> "检查并下载全部可用鸟鸣"
                    list.error != null -> "下载已确认的 ${missing.size} 种"
                    else -> "全部下载（${missing.size} 种）"
                }
                CoButton(title,
                    { AvailableBirds.downloadAll(if (list.scanning) candidates else missing) },
                    Modifier.fillMaxWidth().padding(horizontal = CoTokens.List.cardMarginH))
            }
        }
        if (!batch && AvailableBirds.batchStatus.isNotBlank()) item { Footer(AvailableBirds.batchStatus) }
        if (list.birds.isNotEmpty()) {
            item { CoCategoryTitle("当地鸟类") }
            itemsIndexed(list.birds, key = { _, bird -> bird.sci }) { index, bird ->
                SpeciesRow(bird, positionOf(index, list.birds.size), prompt)
            }
        }
    }
}
