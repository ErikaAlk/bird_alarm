package com.birdalarm.bird_alarm.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import click.erikaalk.coloroskit.components.*
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DawnSettings(openPlace: (PlaceSheet) -> Unit, onLocal: () -> Unit) {
    val context = LocalContext.current
    val granted = rememberLocationGranted()
    val month = rememberMinuteClock().value.monthValue
    val local = Store.calendar[month].orEmpty()
    val count = Store.library.filter { it.nativeRef != null && it.sciName in local }.distinctBy { it.sciName }.size
    CardGroup {
        row { p ->
            CoListItem("按所在地和季节选鸟", p,
                summary = when {
                    !Store.seasonal -> "从附近当月有记录的鸟种中随机播放"
                    count == 0 -> "本月音库没有匹配鸟种，将从全部可用录音中抽取"
                    else -> "${month} 月可随机播放 $count 种当地鸟鸣"
                },
                trailing = CoTrailing.Switch(Store.seasonal) {
                    if (!it) {
                        BirdPlace.cancel()
                        Store.setDawnOption(LOCAL, false)
                    } else if (Store.city.isNotBlank() && (!Store.followPlace || BirdPlace.granted(context))) {
                        Store.setDawnOption(LOCAL, true)
                        BirdPlace.follow(context)
                    } else openPlace(PlaceSheet.Locate)
                })
        }
        if (Store.seasonal) {
            row { p -> PlaceRow(p, open = openPlace) }
            if (Store.followPlace && !granted) row { p ->
                CoListItem("位置权限", p, summary = "开启后才能随所在地更新，目前沿用上次的观鸟记录",
                    trailing = CoTrailing.Status("去开启"), onClick = { openPlace(PlaceSheet.Locate) })
            }
        }
        row { p -> CoListItem("当地鸟鸣", p, trailing = CoTrailing.Arrow, onClick = onLocal) }
        row { p -> CoListItem("清晨鸟鸣合唱", p, summary = "最多三种鸟鸣依次加入",
            trailing = CoTrailing.Switch(Store.chorus) { Store.setDawnOption(CHORUS, it) }) }
        row { p -> CoListItem("认鸟挑战", p, summary = "听声音猜鸟名，开启后会关闭合唱",
            trailing = CoTrailing.Switch(Store.quiz) { Store.setDawnOption(QUIZ, it) }) }
    }
}

@Composable
internal fun CitySheet(enable: Boolean?, dismiss: () -> Unit) {
    var term by remember { mutableStateOf("") }
    var cities by remember { mutableStateOf(emptyList<BirdCity>()) }
    var status by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    val completed = BirdPlace.completed
    val initial = remember { completed }
    val busy = searching || BirdPlace.updating
    val scope = rememberCoroutineScope()
    val spacing = CoTokens.List
    LaunchedEffect(Unit) { BirdPlace.cancel() }
    CoBottomSheet(onDismissRequest = {
        BirdPlace.cancel()
        dismiss()
    }, grouped = true) {
        val close = LocalCoBottomSheetClose.current
        val focus = LocalFocusManager.current
        LaunchedEffect(completed) { if (completed != initial) close() }
        fun search() {
            focus.clearFocus()
            BirdPlace.cancel()
            searching = true
            status = "正在查询…"
            scope.launch {
                queryData({ status = it }) {
                    cities = withContext(Dispatchers.IO) { findCities(term) }
                    status = if (cities.isEmpty()) "未找到城市，请使用拼音或英文名称" else ""
                }
                searching = false
            }
        }
        CoPanelTitleBar("所在地", dismiss = CoBarAction("取消", onClick = close, text = "取消"),
            confirm = CoBarAction("查询", text = "查询", enabled = term.isNotBlank() && !busy, onClick = ::search))
        val input = rememberAutoFocus()
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(top = spacing.cardGapMin, bottom = spacing.listBottomPadding)) {
            CoCard(contentPadding = PaddingValues(horizontal = spacing.paddingH)) {
                CoTextField(term, {
                    term = it
                    cities = emptyList()
                    status = ""
                }, Modifier.focusRequester(input), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions { if (term.isNotBlank()) search() }, label = if (android.os.Build.VERSION.SDK_INT >= 29) "城市名，如兰州或 Lanzhou" else "城市拼音或英文名，如 Lanzhou", enabled = !busy)
            }
            Footer("城市名称发送至 Open-Meteo，城市中心坐标发送至 iNaturalist。全年记录保存在本机，响铃时无需联网。")
            val message = BirdPlace.status.ifBlank { status }
            if (message.isNotBlank()) Footer(message)
            if (cities.isNotEmpty()) {
                CoCategoryTitle("选择城市")
                cities.forEachIndexed { i, city ->
                    CoListItem(city.name, positionOf(i, cities.size), enabled = !busy, onClick = { BirdPlace.choose(city, enable) })
                }
            }
        }
    }
}

@Composable
internal fun ClearLibrary(library: List<BirdSound>) {
    val custom = library.filterNot { it.builtIn }
    if (custom.isEmpty() || Store.libraryReadOnly) return
    var pending by remember { mutableStateOf<List<BirdSound>?>(null) }
    CoListItem("清空自定义鸟鸣", CoCardPosition.Full, trailing = CoTrailing.Status("${custom.size} 条", arrow = false),
        onClick = { pending = custom })
    pending?.let { records ->
        CoAlertDialog(onDismissRequest = { pending = null }, title = "要清空 ${records.size} 条自定义鸟鸣吗？",
            message = "下载的录音、导入的应用内副本和在线条目将被删除，无法撤销。内置鸟鸣和导入原件会保留。",
            buttons = listOf(
                CoDialogButton("取消") { pending = null },
                CoDialogButton("清空", CoDialogButtonRole.Danger) {
                    pending = null
                    Store.deleteSounds(records)
                },
            ))
    }
}
