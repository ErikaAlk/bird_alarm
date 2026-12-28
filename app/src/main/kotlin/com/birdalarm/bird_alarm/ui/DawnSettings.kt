package com.birdalarm.bird_alarm.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import click.erikaalk.coloroskit.components.*
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
internal fun DawnSettings(chooseCity: () -> Unit) {
    val month = rememberMinuteClock().value.monthValue
    val local = Store.calendar[month].orEmpty()
    val count = Store.library.filter { it.nativeRef != null && it.sciName in local }.distinctBy { it.sciName }.size
    CardGroup {
        row { p ->
            CoListItem("按所在地和季节选鸟", p,
                summary = when {
                    !Store.seasonal -> "按城市周围 100 公里的当月观鸟记录筛选"
                    count == 0 -> "本月音库没有匹配鸟种，将从全部可用录音中抽取"
                    else -> "${month} 月可随机播放 $count 种当地鸟鸣"
                },
                trailing = CoTrailing.Switch(Store.seasonal) {
                    if (it && Store.city.isBlank()) chooseCity() else Store.setDawnOption(LOCAL, it)
                })
        }
        if (Store.seasonal) row { p ->
            CoListItem("所在地", p, summary = Store.city, trailing = CoTrailing.Status("更换", arrow = false), onClick = chooseCity)
        }
        row { p -> CoListItem("清晨鸟鸣合唱", p, summary = "最多三种鸟鸣依次加入",
            trailing = CoTrailing.Switch(Store.chorus) { Store.setDawnOption(CHORUS, it) }) }
        row { p -> CoListItem("认鸟挑战", p, summary = "猜猜最先响起的鸟鸣，随时可以关闭闹钟或贪睡",
            trailing = CoTrailing.Switch(Store.quiz) { Store.setDawnOption(QUIZ, it) }) }
    }
}

@Composable
internal fun CitySheet(dismiss: () -> Unit) {
    var term by remember { mutableStateOf("") }
    var cities by remember { mutableStateOf(emptyList<BirdCity>()) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val spacing = CoTokens.List
    CoBottomSheet(onDismissRequest = dismiss, grouped = true) {
        val close = LocalCoBottomSheetClose.current
        val focus = LocalFocusManager.current
        fun request(city: BirdCity?) {
            focus.clearFocus()
            busy = true
            status = "正在查询…"
            scope.launch {
                try {
                    if (city == null) {
                        cities = withContext(Dispatchers.IO) { findCities(term) }
                        status = if (cities.isEmpty()) "未找到城市，请使用拼音或英文名称" else "选择城市并启用筛选"
                    } else {
                        val months = withContext(Dispatchers.IO) {
                            birdCalendar(city) { status = "正在读取 ${it} 月的观鸟记录（共 12 个月）" }
                        }
                        if (months.values.all { it.isEmpty() }) status = "附近暂无观鸟记录，请选择其他城市"
                        else {
                            Store.useCity(city, months)
                            close()
                        }
                    }
                } catch (e: IOException) {
                    status = "查询失败，${e.userMessage()}，请重试"
                } catch (e: org.json.JSONException) {
                    status = "无法读取查询结果，请稍后重试"
                } finally {
                    busy = false
                }
            }
        }
        CoPanelTitleBar("所在地", dismiss = CoBarAction("取消", onClick = close, text = "取消"),
            confirm = CoBarAction("查询", text = "查询", enabled = term.isNotBlank() && !busy, onClick = { request(null) }))
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(bottom = spacing.listBottomPadding)) {
            CoCard(contentPadding = PaddingValues(horizontal = spacing.paddingH)) {
                CoTextField(term, {
                    term = it
                    cities = emptyList()
                    status = ""
                }, label = if (android.os.Build.VERSION.SDK_INT >= 29) "城市名，如兰州或 Lanzhou" else "城市拼音或英文名，如 Lanzhou", enabled = !busy)
            }
            Footer("城市名称发送至 Open-Meteo，城市中心坐标发送至 iNaturalist。全年记录保存在本机，响铃时无需联网。")
            if (status.isNotBlank()) Footer(status)
            cities.forEachIndexed { i, city ->
                CoListItem(city.name, positionOf(i, cities.size), enabled = !busy, onClick = { request(city) })
            }
        }
    }
}

internal fun LazyListScope.seasonalRows(month: Int, promptForKey: () -> Unit) {
    if (!Store.seasonal) return
    val species = Store.calendar[month].orEmpty()
    val missing = Store.names.asSequence().filter { it.sci in species && Store.soundFor(it)?.nativeRef == null }.take(5).toList()
    if (missing.isEmpty()) return
    item(key = "nearbyTitle") { CoCategoryTitle("当地 ${month} 月可见的鸟") }
    itemsIndexed(missing, key = { _, bird -> "nearby:" + bird.sci }) { index, bird ->
        SpeciesRow(bird, positionOf(index, missing.size), promptForKey)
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
        CoAlertDialog(onDismissRequest = { pending = null }, title = "清空 ${records.size} 条自定义鸟鸣？",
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
