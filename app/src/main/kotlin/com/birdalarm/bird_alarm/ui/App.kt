package com.birdalarm.bird_alarm.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import click.erikaalk.coloroskit.components.CoAccessory
import click.erikaalk.coloroskit.components.CoFloatingNavigationBar
import click.erikaalk.coloroskit.components.CoNavItem
import click.erikaalk.coloroskit.components.CoSnackBarHost
import click.erikaalk.coloroskit.motion.CoNavHost
import click.erikaalk.coloroskit.motion.CoPageTransitions
import click.erikaalk.coloroskit.motion.coPageHost
import click.erikaalk.coloroskit.tokens.CoTokens
import com.birdalarm.bird_alarm.Permissions
import com.birdalarm.bird_alarm.SetupStep
import com.birdalarm.bird_alarm.RepeatRule
import com.birdalarm.bird_alarm.Store
import kotlinx.coroutines.launch

private enum class Tab(val label: String, val glyph: Glyph) {
    Alarms("闹钟", Glyph.Alarm),
    Library("鸟鸣", Glyph.Bird),
    Settings("设置", Glyph.Settings),
}

/** 二级页面，都从一级页面进入。 */
enum class Route { Xeno, Permissions, About, LocalBirds, Setup }

private const val TABS = "tabs"

private val N = CoTokens.FloatingNavBar

/** 一级页面给悬浮底栏让出的高度（DESIGN §6：栏高 + 8dp，系统导航条和末尾 32dp 由 BirdPage 加）。 */
private val TabBottom = N.height + N.toNavBar

@Composable
fun BirdAlarmApp() {
    val ringing = Store.ringingAsset
    val holder = rememberSaveableStateHolder()
    val nav = rememberNavController()
    val route = nav.currentBackStackEntryAsState().value?.destination?.route
    // 正在编辑的闹钟：id，新建时为 ""
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val pager = rememberPagerState { Tab.entries.size }
    val states = Tab.entries.map { rememberLazyListState() }
    val lists = remember { states }
    val scope = rememberCoroutineScope()
    val activity = LocalActivity.current
    // 转场期间连点只响应第一次
    val push: (Route) -> Unit = { if (nav.currentDestination?.route == TABS) nav.navigate(it.name) }
    val pop: () -> Unit = { if (nav.currentDestination?.route != TABS) nav.popBackStack() }

    // 开始响铃时收掉编辑面板，响完不再弹回来
    LaunchedEffect(ringing) { if (ringing != null) editing = null }
    // 响铃中返回键不退出：响铃页只能关闭或贪睡
    BackHandler(enabled = ringing != null) { }

    Box(Modifier.fillMaxSize().background(CoTokens.Color.bgGrouped.current)) {
        if (ringing != null) {
            // 响铃页盖住整个应用。页面（连同面板、弹出菜单这些独立窗口）先拿出组合，否则会压在响铃页上面点不到
            val trigger = Store.ringingTrigger
            key(trigger) { RingScreen(ringing, trigger) }
        } else {
            LaunchedEffect(route, pager.settledPage) {
                Store.stopPreview()
                if (route != Route.Xeno.name) Store.cancelSearch()
                if (route == Route.Xeno.name || pager.settledPage == Tab.Library.ordinal) Store.ensureNames()
            }
            // 响铃页收起后恢复原来的页面和滚动位置
            AnimatedContent(Store.setupStep == SetupStep.Done, Modifier.coPageHost(),
                transitionSpec = { CoPageTransitions.enter() togetherWith CoPageTransitions.exit() }, label = "离开引导") { ready ->
                if (!ready) SetupScreen()
                else holder.SaveableStateProvider("pages") { CoNavHost(nav, TABS) {
                    composable(TABS) {
                        Box(Modifier.fillMaxSize().background(CoTokens.Color.bgGrouped.current)) {
                            HorizontalPager(pager) { page ->
                                // 既能点底栏也能左右滑动翻页
                                when (Tab.entries[page]) {
                                    Tab.Alarms -> AlarmsScreen(TabBottom, lists[page]) { editing = it.id }
                                    Tab.Library -> LibraryScreen(TabBottom, lists[page], { push(Route.LocalBirds) }) { push(Route.Xeno) }
                                    Tab.Settings -> SettingsScreen(TabBottom, lists[page], { push(Route.Permissions) },
                                        { push(Route.About) }, { push(Route.Setup) }, { push(Route.LocalBirds) })
                                }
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
                                endAccessory = if (pager.targetPage == Tab.Alarms.ordinal && !Store.alarmsReadOnly) {
                                    CoAccessory("新建闹钟", onClick = { editing = "" }, primary = true) {
                                        GlyphIcon(Glyph.Plus, it, size = CoTokens.Fab.iconSize)
                                    }
                                } else null,
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }
                    composable(Route.Xeno.name) { XenoScreen(pop) }
                    composable(Route.LocalBirds.name) { LocalBirdsScreen(pop) }
                    composable(Route.Setup.name) { SetupScreen(pop) }
                    composable(Route.Permissions.name) { PermissionScreen(pop) }
                    composable(Route.About.name) { AboutScreen(pop) }
                } }
            }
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
