package com.birdalarm.bird_alarm.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import click.erikaalk.coloroskit.components.CoBarAction
import click.erikaalk.coloroskit.components.CoButton
import click.erikaalk.coloroskit.components.CoButtonSize
import click.erikaalk.coloroskit.components.CoCard
import click.erikaalk.coloroskit.components.CoCardPosition
import click.erikaalk.coloroskit.components.CoCardRow
import click.erikaalk.coloroskit.components.CoCategoryTitle
import click.erikaalk.coloroskit.components.CoCircleProgress
import click.erikaalk.coloroskit.components.CoEmptyState
import click.erikaalk.coloroskit.components.CoListItem
import click.erikaalk.coloroskit.components.CoLoading
import click.erikaalk.coloroskit.components.CoTextField
import click.erikaalk.coloroskit.components.CoTrailing
import click.erikaalk.coloroskit.tokens.CoTokens
import click.erikaalk.coloroskit.tokens.LocalCoDark
import com.birdalarm.bird_alarm.BirdName
import com.birdalarm.bird_alarm.BirdSound
import com.birdalarm.bird_alarm.PhotoResult
import com.birdalarm.bird_alarm.PhotoStatus
import com.birdalarm.bird_alarm.Store
import com.birdalarm.bird_alarm.alternateNames
import com.birdalarm.bird_alarm.filterNames
import com.birdalarm.bird_alarm.pickDailyBird
import com.birdalarm.bird_alarm.recordingOrdinals
import com.birdalarm.bird_alarm.searchRecordings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

private val L = CoTokens.List

@Composable
fun LibraryScreen(bottomExtra: Dp, state: LazyListState, onOpenXeno: () -> Unit) {
    val promptForKey = rememberApiKeyPrompt()
    var query by rememberSaveable { mutableStateOf("") }
    val names = Store.names
    val term = query.trim()
    val today = rememberMinuteClock().value.toLocalDate()
    val daily = remember(today, Store.names) { pickDailyBird(Store.names, today) }
    // 下载 / 导入的排在内置前面，下完一定能在音库里看到
    val library = remember(Store.library) { Store.library.sortedBy { it.builtIn } }
    val ordinals = remember(library) { recordingOrdinals(library) }
    val (recordings, other) = remember(term, library) { searchRecordings(term, library) }
    val shownSpecies = remember(recordings) {
        recordings.mapNotNullTo(hashSetOf()) { sound -> sound.sciName.takeIf { it.isNotBlank() && sound.playable } }
    }
    val matches by key(term, names, shownSpecies) {
        produceState<List<BirdName>?>(null) {
            if (term.isNotEmpty() && names.isNotEmpty()) {
                value = withContext(Dispatchers.Default) { filterNames(term, names, shownSpecies) }
            }
        }
    }
    val results = matches.orEmpty()
    var replacingId by rememberSaveable { mutableStateOf<String?>(null) }
    var choosingAudio by rememberSaveable { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { Store.importAudio(it, replacingId) }
        replacingId = null
        choosingAudio = false
    }
    fun chooseAudio(id: String?) {
        if (choosingAudio) return
        choosingAudio = true
        replacingId = id
        importer.launch(arrayOf("audio/*"))
    }
    fun LazyListScope.recordingRows(items: List<BirdSound>, searching: Boolean) {
        itemsIndexed(items, key = { _, sound -> "lib:" + sound.id }) { i, sound ->
            val replace = sound.localMissing && sound.id.startsWith("local-")
            SoundRow(sound, positionOf(i, items.size), fromSearch = searching, ordinal = ordinals[sound.id],
                onReplace = if (replace) ({ chooseAudio(sound.id) }) else null)
        }
    }
    BirdPage(
        "鸟鸣",
        state = state,
        bottomExtra = bottomExtra,
        actions = if (Store.libraryReadOnly) emptyList() else
            listOf(CoBarAction("导入本地音频", { chooseAudio(null) }, icon = { GlyphIcon(Glyph.Import, it) })),
    ) {
        // 搜索框放在最上面，输入后才显示名录。
        item(key = "search") {
            CoCard(contentPadding = PaddingValues(horizontal = L.paddingH)) {
                CoTextField(query, {
                    if (it.trim() != term) Store.stopSearchPreview()
                    query = it
                }, label = "搜索鸟种或录音", keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search))
            }
        }
        if (Store.libraryReadOnly) {
            item(key = "libraryError") { Footer("音库记录无法读取，已保留原数据。请在“设置”的“云端备份”中恢复完整备份。") }
        }
        if (query.isNotBlank()) {
            if (recordings.isNotEmpty()) {
                item(key = "matchedRecordings") { CoCategoryTitle("音库中的录音") }
                recordingRows(recordings, searching = true)
            }
            if (matches == null || names.isEmpty()) {
                item(key = "searchLoading") { CoLoading() }
            } else if (results.isEmpty() && recordings.isEmpty()) {
                item(key = "noResult") { CoEmptyState("无搜索结果") }
            } else if (results.isNotEmpty()) {
                item(key = "resultsGap") {
                    if (recordings.isEmpty()) Spacer(Modifier.height(L.groupTop)) else CoCategoryTitle("鸟种名录")
                }
                itemsIndexed(results, key = { _, b -> "sp:" + b.sci }) { i, bird -> SpeciesRow(bird, positionOf(i, results.size), promptForKey) }
            }
        }
        if (daily != null) {
            item(key = "dailyTitle") { CoCategoryTitle("每日一鸟") }
            item(key = "daily:" + daily.sci) { DailyBirdCard(daily, promptForKey) }
        }
        groupGap("xenoGap")
        item(key = "xeno") { CoListItem("xeno-canto 高级查询", CoCardPosition.Full, trailing = CoTrailing.Arrow, onClick = onOpenXeno) }
        if (other.isNotEmpty()) {
            item(key = "libraryTitle") { CoCategoryTitle(if (recordings.isEmpty()) "音库" else "其他录音") }
            recordingRows(other, searching = false)
        }
        if (!Store.libraryReadOnly) item(key = "libraryFooter") { Footer("音库共 ${library.size} 条鸟鸣，响铃时从能离线播放的里面随机抽一条") }
    }
}

@Composable
private fun isDownloading(id: String): Boolean =
    remember(id) { derivedStateOf { Store.isDownloading(id) } }.value

@Composable
private fun DownloadState(id: String) {
    val progress = remember(id) { derivedStateOf { Store.downloads[id] } }.value
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        if (progress == null) CoLoading() else CoCircleProgress(progress)
    }
}

@Composable
private fun PlayState(playing: Boolean) {
    Box(Modifier.size(48.dp).semantics { stateDescription = if (playing) "正在试听，点按停止" else "点按试听" }, contentAlignment = Alignment.Center) {
        GlyphIcon(if (playing) Glyph.Pause else Glyph.Play, CoTokens.Color.label1.current)
    }
}

/** 名录搜索结果：音库里已经有就点按试听，没有就点按下载一条回来。 */
@Composable
private fun SpeciesRow(bird: BirdName, position: CoCardPosition, promptForKey: () -> Unit) {
    val sound = Store.soundFor(bird)
    val key = "species-${bird.sci}"
    val downloading = isDownloading(key)
    CoCardRow(position, onClick = { if (sound != null) Store.togglePreview(sound, fromSearch = true) else Store.downloadSpecies(bird, promptForKey) },
        enabled = !downloading && (sound != null || !Store.libraryReadOnly)) {
        Column(Modifier.weight(1f)) {
            RowTitle(bird.display)
            val names = alternateNames(bird.display, bird.en, bird.sci)
            if (names.isNotEmpty()) RowText(metaText(names))
        }
        when {
            downloading -> DownloadState(key)
            sound != null -> PlayState(Store.previewing == sound.id)
            !Store.libraryReadOnly -> Box(Modifier.size(48.dp).semantics { stateDescription = "点按下载鸟鸣" }, contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Download, CoTokens.Color.label1.current) }
        }
    }
}

/** 音库 / 搜索结果里的一条鸟鸣：点按试听；只能在线播放的可以下载到本机（下载后才进闹钟的抽取池）。 */
@Composable
fun SoundRow(
    sound: BirdSound,
    position: CoCardPosition,
    onAdd: ((BirdSound) -> Unit)? = null,
    onReplace: (() -> Unit)? = null,
    fromSearch: Boolean = false,
    ordinal: Int? = null,
) {
    val downloading = isDownloading(sound.id)
    val number = ordinal?.let { "第 $it 条" }
    fun actionLabel(action: String) = if (number == null) action else "$action，${sound.cnName}，$number"
    CoCardRow(position, onClick = onReplace ?: { Store.togglePreview(sound, fromSearch) }, enabled = sound.playable || (onReplace != null && !downloading)) {
        Column(Modifier.weight(1f)) {
            RowTitle(sound.cnName)
            val names = alternateNames(sound.cnName, sound.enName, sound.sciName)
            if (names.isNotEmpty()) RowText(metaText(names), maxLines = 1)
            val source = if (sound.localMissing) "本地文件不可用" else sound.source
            RowText(metaText(listOfNotNull(number, source)), maxLines = 1)
        }
        if (onAdd != null && !Store.libraryReadOnly) IconButton(Glyph.Plus, "加入音库", { onAdd(sound) })
        when {
            downloading -> DownloadState(sound.id)
            onReplace != null -> IconButton(Glyph.Import, actionLabel("重新选择音频"), onReplace)
            !Store.libraryReadOnly && sound.url != null && sound.localPath == null -> IconButton(Glyph.Download, actionLabel("下载到本机"), { Store.download(sound) })
        }
        if (sound.playable) PlayState(Store.previewing == sound.id)
    }
}

private sealed interface PhotoState {
    data object Loading : PhotoState
    data class Shown(val image: ImageBitmap, val attribution: String) : PhotoState
    data class Missing(val failed: Boolean) : PhotoState
}

/**
 * 「每日一鸟」：当天固定的一只鸟 + 一张 CC 授权的实拍（卡片底部按许可证要求标出作者）。已经在音库就试听，没有就下载。
 * 照片取不到时换成卡通鸟占位，尺寸不变；**失败要说出来并能点按重试**，只画占位的话用户会以为还在加载。
 */
@Composable
private fun DailyBirdCard(bird: BirdName, promptForKey: () -> Unit) {
    var attempt by remember(bird.sci) { mutableIntStateOf(0) }
    val width = LocalWindowInfo.current.containerSize.width.coerceAtLeast(1)
    val height = with(LocalDensity.current) { 190.dp.roundToPx() }
    val retry = attempt
    val source by key(bird.sci, retry) {
        produceState<Pair<PhotoResult, File?>?>(null) {
            value = withContext(Dispatchers.IO) { Store.loadPhoto(bird.sci, forceRefresh = retry > 0) }
        }
    }
    // 分屏调整只需按新尺寸解码，重试请求只在点按时发起一次。
    val loaded = source
    val photo by produceState<PhotoState>(PhotoState.Loading, loaded, width, height) {
        if (loaded == null) {
            value = PhotoState.Loading
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val (result, file) = loaded
            val bitmap = file?.let {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(it.path, options)
                options.inSampleSize = com.birdalarm.bird_alarm.BirdPhotos.sampleSize(options.outWidth, options.outHeight, width, height)
                options.inJustDecodeBounds = false
                BitmapFactory.decodeFile(it.path, options)?.asImageBitmap()
            }
            if (bitmap != null && result.photo != null) PhotoState.Shown(bitmap, result.photo.attribution)
            else {
                file?.delete()
                PhotoState.Missing(failed = result.status != PhotoStatus.None)
            }
        }
    }
    val sound = Store.soundFor(bird)
    val speciesKey = "species-${bird.sci}"
    val white = Color.White
    CoCard(contentPadding = PaddingValues(0.dp)) {
        Box(Modifier.fillMaxWidth().height(190.dp)) {
            when (val p = photo) {
                is PhotoState.Shown -> Image(p.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                PhotoState.Loading -> Box(Modifier.fillMaxSize().background(CoTokens.Color.fill4.current), contentAlignment = Alignment.Center) { CoLoading() }
                is PhotoState.Missing -> Box(
                    Modifier.fillMaxSize().background(CoTokens.Color.fill4.current)
                        .clickable(remember { MutableInteractionSource() }, indication = null, enabled = p.failed, role = Role.Button) { attempt++ },
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(Modifier.padding(top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CartoonBird(LocalCoDark.current, Modifier.size(96.dp))
                        BasicText(
                            if (p.failed) "照片加载失败，点按重试" else "暂无照片",
                            style = CoTokens.Type.bodyXS.toTextStyle().copy(color = CoTokens.Color.label2.current),
                        )
                    }
                }
            }
            // 下半部压暗，压在上面的鸟名才读得清（照片亮暗不可控）
            Box(Modifier.fillMaxWidth().height(96.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xB3000000)))))
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = L.paddingH, vertical = 12.dp)) {
                BasicText(bird.display, maxLines = 1, overflow = TextOverflow.Ellipsis, style = CoTokens.Type.headlineL.dp().copy(color = white))
                val names = alternateNames(bird.display, bird.en, bird.sci)
                if (names.isNotEmpty()) {
                    BasicText(names.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = CoTokens.Type.bodyXS.dp().copy(color = white.copy(alpha = 0.88f)))
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(L.paddingH), verticalAlignment = Alignment.CenterVertically) {
            when {
                sound != null && sound.playable ->
                    CoButton(if (Store.previewing == sound.id) "停止" else "试听", { Store.togglePreview(sound) }, size = CoButtonSize.Small)
                isDownloading(speciesKey) -> DownloadState(speciesKey)
                !Store.libraryReadOnly -> CoButton("下载", { Store.downloadSpecies(bird, promptForKey) }, size = CoButtonSize.Small)
            }
            Spacer(Modifier.width(L.paddingH))
            // 照片署名：CC 许可证要求标出作者与协议，别省
            BasicText(
                (photo as? PhotoState.Shown)?.attribution.orEmpty(),
                Modifier.weight(1f),
                style = CoTokens.Type.caption.toTextStyle().copy(color = CoTokens.Color.label2.current, textAlign = TextAlign.End),
            )
        }
    }
}

@Composable
private fun rememberApiKeyPrompt(): () -> Unit {
    // 响铃移除面板时同步清除打开状态，查询条件由页面独立保存。
    var visible by remember { mutableStateOf(false) }
    if (visible) ApiKeySheet(required = true) { visible = false }
    return { visible = true }
}

/** xeno-canto 高级查询：按 xeno-canto 的查询语法搜录音，试听、加进音库或下载到本机。 */
@Composable
fun XenoScreen(onBack: () -> Unit) {
    val promptForKey = rememberApiKeyPrompt()
    var query by rememberSaveable { mutableStateOf(Store.xenoQuery) }
    LaunchedEffect(Unit) { Store.editQuery(query) }
    val library = remember(Store.library) { Store.library.associateBy { it.id } }
    BirdPage("xeno-canto", onBack = onBack) {
        item(key = "query") {
            CoCard(contentPadding = PaddingValues(horizontal = L.paddingH)) {
                CoTextField(
                    query, {
                        query = it
                        Store.editQuery(it)
                    }, label = "查询条件",
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { Store.searchXeno(promptForKey) }),
                )
            }
        }
        item(key = "hint") { Footer("例如 cnt:China q:A，或 gen:Turdus sp:merula") }
        item(key = "search") {
            CoButton(
                if (Store.searching) "正在搜索…" else "搜索", { Store.searchXeno(promptForKey) },
                Modifier.fillMaxWidth().padding(horizontal = L.cardMarginH, vertical = L.groupTop),
                enabled = !Store.searching && query.isNotBlank(),
            )
        }
        val results = Store.xenoResults
        if (results.isNotEmpty()) {
            item(key = "resultsTitle") { CoCategoryTitle("搜索结果") }
            itemsIndexed(results, key = { _, s -> "xc:" + s.id }) { i, sound ->
                val saved = library["${sound.id}-local"] ?: library[sound.id]
                SoundRow(saved?.takeUnless { it.localMissing } ?: sound, positionOf(i, results.size), onAdd = if (saved == null) Store::addSound else null)
            }
            item(key = "resultsFooter") { Footer("加进音库的录音可以在线试听，下载到本机后才会在闹钟里响") }
        }
    }
}
