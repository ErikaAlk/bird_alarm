package com.birdalarm.bird_alarm.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import click.erikaalk.coloroskit.components.CoAccessory
import click.erikaalk.coloroskit.components.CoFloatingNavigationBar
import click.erikaalk.coloroskit.components.CoNavItem
import click.erikaalk.coloroskit.components.CoSnackBarHost
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.Permissions
import com.birdalarm.bird_alarm.RepeatRule
import com.birdalarm.bird_alarm.Store
import kotlinx.coroutines.launch

private enum class Tab(val label: String, val glyph: Glyph) {
    Alarms("闹钟", Glyph.Alarm),
    Library("鸟鸣", Glyph.Bird),
    Settings("设置", Glyph.Settings),
}

/** 二级页面。都从一级页面往下进，一根栈就够。 */
enum class Route { Xeno, Permissions, About }

private val N = CoTokens.FloatingNavBar

/** 一级页面给悬浮底栏让出的高度（DESIGN §6：栏高 + 8dp，系统导航条和末尾 32dp 由 BirdPage 加）。 */
private val TabBottom = N.height + N.toNavBar

@Composable
fun BirdAlarmApp() {
    val ringing = Store.ringingAsset
    val holder = rememberSaveableStateHolder()
    var stack by rememberSaveable { mutableStateOf(listOf<Route>()) }
    // 正在编辑的闹钟：id，新建时为 ""
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val pager = rememberPagerState { Tab.entries.size }
    val lists = Tab.entries.map { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val activity = LocalActivity.current
    val push: (Route) -> Unit = { stack = stack + it }
    val pop: () -> Unit = {
        if (stack.lastOrNull() == Route.Xeno) Store.cancelSearch()
        stack.lastOrNull()?.let { holder.removeState(it.name) }
        stack = stack.dropLast(1)
    }

    // 开始响铃时收掉编辑面板，响完不再弹回来
    LaunchedEffect(ringing) { if (ringing != null) editing = null }
    BackHandler(enabled = ringing == null && stack.isNotEmpty(), onBack = pop)
    // 响铃中返回键不退出：响铃页只能关闭或贪睡
    BackHandler(enabled = ringing != null) { }

    Box(Modifier.fillMaxSize().background(CoTokens.Color.bgGrouped.current)) {
        if (ringing != null) {
            // 响铃页盖住整个应用。页面（连同面板、弹出菜单这些独立窗口）先拿出组合，否则会压在响铃页上面点不到
            val trigger = Store.ringingTrigger
            key(trigger) { RingScreen(ringing, trigger) }
        } else {
            val route = stack.lastOrNull()
            LaunchedEffect(route, pager.settledPage) {
                Store.stopPreview()
                if (route == Route.Xeno || pager.settledPage == Tab.Library.ordinal) Store.ensureNames()
            }
            holder.SaveableStateProvider(route?.name ?: "tabs") {
                when (route) {
                    null -> HorizontalPager(pager) { page ->
                        // 既能点底栏也能左右滑动翻页
                        when (Tab.entries[page]) {
                            Tab.Alarms -> AlarmsScreen(TabBottom, lists[page]) { editing = it.id }
                            Tab.Library -> LibraryScreen(TabBottom, lists[page]) { push(Route.Xeno) }
                            Tab.Settings -> SettingsScreen(TabBottom, lists[page], { push(Route.Permissions) }, { push(Route.About) })
                        }
                    }
                    Route.Xeno -> XenoScreen(pop)
                    Route.Permissions -> PermissionScreen(pop)
                    Route.About -> AboutScreen(pop)
                }
            }
            if (route == null) {
                val background = CoTokens.Color.bgGrouped.current
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .navigationBarsPadding().height(TabBottom + N.barPaddingTop)
                        .background(Brush.verticalGradient(listOf(background.copy(alpha = 0f), background))),
                )
            }
            CoFloatingNavigationBar(
                items = Tab.entries.map { t -> CoNavItem(t.label) { selected, tint -> GlyphIcon(t.glyph, tint, selected) } },
                selectedIndex = pager.targetPage,
                dispatchWhenAlreadySelected = true,
                onSelect = { index ->
                    scope.launch {
                        if (pager.settledPage == index && !pager.isScrollInProgress) {
                            lists[index].animateScrollToItem(0)
                        } else {
                            pager.animateScrollToPage(index)
                        }
                    }
                },
                endAccessory = if (route == null && pager.targetPage == Tab.Alarms.ordinal && !Store.alarmsReadOnly) {
                    CoAccessory("新建闹钟", onClick = { editing = "" }, primary = true) {
                        GlyphIcon(Glyph.Plus, it, size = CoTokens.Fab.iconSize)
                    }
                } else null,
                visible = route == null,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            CoSnackBarHost(Store.snackbar, Modifier.align(Alignment.BottomCenter))
            editing?.takeUnless { Store.alarmsReadOnly }?.let { id ->
                AlarmEditorSheet(
                    existing = Store.alarms.firstOrNull { it.id == id },
                    onDismiss = { editing = null },
                    onSaved = { alarm ->
                        val saved = Store.saveAlarm(alarm)
                        if (saved && alarm.enabled && alarm.rule == RepeatRule.ClassSchedule && activity != null) {
                            Permissions.requestSchedule(activity)
                        }
                        saved
                    },
                )
            }
        }
    }
}
