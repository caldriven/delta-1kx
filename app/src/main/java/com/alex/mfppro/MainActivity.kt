package com.alex.mfppro

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.sp
import com.alex.mfppro.ui.C
import com.alex.mfppro.ui.TradeResultBanner
import com.alex.mfppro.ui.AlertLine
import com.alex.mfppro.ui.BottomBar
import com.alex.mfppro.ui.NavItem
import com.alex.mfppro.ui.MfpTheme
import com.alex.mfppro.ui.PositionsScreen
import com.alex.mfppro.ui.OverviewScreen
import com.alex.mfppro.ui.SettingsScreen
import com.alex.mfppro.ui.TradeScreen

class MainActivity : ComponentActivity() {
    // A widget tap while the app is already running.
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        com.alex.mfppro.ui.WidgetLink.handle(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) com.alex.mfppro.ui.WidgetLink.handle(intent)
        enableEdgeToEdge()
        val repo = (application as MfpApp).repo
        com.alex.mfppro.ui.Split.pct = repo.prefs.profitSplit
        com.alex.mfppro.ui.Comp.hide = repo.prefs.hideComp
        com.alex.mfppro.ui.TradeScope.all = repo.prefs.tradeShowAll
        // Retry the background monitor here too: starting it from Application.onCreate can be refused.
        if (repo.prefs.monitorBackground) com.alex.mfppro.data.MonitorService.setEnabled(this, true)
        com.alex.mfppro.ui.Palette.colorBlind = repo.prefs.colorBlind
        com.alex.mfppro.ui.Palette.theme = com.alex.mfppro.ui.AppTheme.entries.firstOrNull { it.name == repo.prefs.theme } ?: com.alex.mfppro.ui.AppTheme.STANDARD
        setContent {
            // Status and navigation bar icons follow the theme (dark icons on the light theme).
            val dark = com.alex.mfppro.ui.Palette.theme.dark
            androidx.compose.runtime.LaunchedEffect(dark) {
                val bar = if (dark) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)
            }
            MfpTheme {
                com.alex.mfppro.ui.TermsGate(repo)
                var tab by rememberSaveable { mutableStateOf(0) }
                var marketId by rememberSaveable { mutableStateOf(repo.prefs.lastMarketId) }
                var compact by rememberSaveable { mutableStateOf(false) }
                val orderOpen = com.alex.mfppro.ui.OrderPanel.open != null
                // Full-chart focus: account strip and bottom bar tucked away, one Trade button left to bring them back.
                var focus by rememberSaveable { mutableStateOf(false) }
                val focusOn = focus && tab == 1 && !compact
                LaunchedEffect(tab, compact) { if (tab != 1 || compact) focus = false }
                var analysis by rememberSaveable { mutableStateOf(repo.prefs.marketsAnalysis) }
                // Bar order of the paged screens: Dashboard, Markets, Trade, Journal.
                val pageTabs = remember { listOf(0, 4, 1, 2) }
                val pager = androidx.compose.foundation.pager.rememberPagerState(initialPage = maxOf(0, pageTabs.indexOf(tab))) { pageTabs.size }
                val pagerScope = androidx.compose.runtime.rememberCoroutineScope()
                var dragPos by remember { mutableStateOf<Float?>(null) }
                // Any tab change (tap, back, open market) glides the pager there.
                LaunchedEffect(tab) {
                    val i = pageTabs.indexOf(tab)
                    if (i >= 0 && dragPos == null) {
                        // Far jumps hop to the neighbour first so the screens in between are never built.
                        val cur = pager.currentPage
                        if (kotlin.math.abs(i - cur) > 1) pager.scrollToPage(if (i > cur) i - 1 else i + 1)
                        pager.animateScrollToPage(i, animationSpec = androidx.compose.animation.core.tween(260, easing = androidx.compose.animation.core.FastOutSlowInEasing))
                    }
                }
                val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                // Screens visited, so Android back steps through them before leaving the app.
                val history = androidx.compose.runtime.saveable.rememberSaveable(
                    saver = androidx.compose.runtime.saveable.listSaver(save = { it.toList() }, restore = { androidx.compose.runtime.mutableStateListOf<Int>().apply { addAll(it) } }),
                ) { androidx.compose.runtime.mutableStateListOf<Int>() }
                val go = { t: Int -> if (t != tab) { history.remove(t); history.add(tab); tab = t } }
                androidx.activity.compose.BackHandler(enabled = history.isNotEmpty()) { tab = history.removeAt(history.lastIndex) }
                val openMarket = { id: String -> marketId = id; repo.prefs.lastMarketId = id; go(1) }
                // Widget taps: a position opens its manage screen over the Dashboard, a market opens its chart.
                val linkReq = com.alex.mfppro.ui.WidgetLink.request
                LaunchedEffect(linkReq) { if (linkReq != null) { com.alex.mfppro.ui.OrderPanel.open = null; go(0) } }
                val linkMarket = com.alex.mfppro.ui.WidgetLink.market
                LaunchedEffect(linkMarket) { linkMarket?.let { com.alex.mfppro.ui.WidgetLink.market = null; com.alex.mfppro.ui.OrderPanel.open = null; openMarket(it) } }
                // A small window (Samsung pop-up view, split screen): just the chart and the positions, no bar.
                val cfg = androidx.compose.ui.platform.LocalConfiguration.current
                val mini = cfg.screenHeightDp < 560 || cfg.screenWidthDp < 300
                val snack = remember { SnackbarHostState() }
                LaunchedEffect(Unit) { repo.messages.collect { snack.showSnackbar(it, withDismissAction = true) } }
                Box(Modifier.fillMaxSize()) {
                Scaffold(
                    containerColor = C.bg,
                    snackbarHost = { SnackbarHost(snack) },
                    bottomBar = {
                        if (!mini) androidx.compose.animation.AnimatedContent(focusOn, label = "focus",
                            // One curve for the whole drop: the bar slides down out of view while the chart grows
                            // into the space at the same pace, then the pill fades in. The bar coming back is the
                            // reverse. No springs, so nothing overshoots or wobbles.
                            transitionSpec = {
                                val ease = androidx.compose.animation.core.FastOutSlowInEasing
                                val d = com.alex.mfppro.ui.FOCUS_MS
                                val barIn = !targetState
                                val enter = if (barIn) androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(d, easing = ease)) { it } +
                                        androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(d / 2, easing = ease))
                                    else androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(d / 2, delayMillis = d / 2, easing = ease)) +
                                        androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(d / 2, delayMillis = d / 2, easing = ease), initialScale = 0.94f)
                                val exit = if (barIn) androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(d / 3, easing = ease))
                                    else androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(d, easing = ease)) { it } +
                                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(d, easing = ease))
                                (enter togetherWith exit).using(androidx.compose.animation.SizeTransform(clip = false) { _, _ -> androidx.compose.animation.core.tween(d, easing = ease) })
                            }) { hidden ->
                        if (hidden) Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 6.dp), contentAlignment = Alignment.Center) {
                            // The bar tucked away: tap the middle button for the Trade view, slide it up for the bar.
                            Row(
                                Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(50)).background(com.alex.mfppro.ui.C.panel2)
                                    .pointerInput(Unit) {
                                        var dy = 0f
                                        detectVerticalDragGestures(onDragStart = { dy = 0f },
                                            onDragEnd = { if (dy < -24.dp.toPx()) focus = false }) { ch, d -> ch.consume(); dy += d }
                                    }
                                    .clickable {
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                        compact = true
                                    }.padding(horizontal = 18.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                androidx.compose.material3.Icon(Icons.Filled.Tune, "Trade", tint = com.alex.mfppro.ui.C.accent, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                androidx.compose.material3.Text("Trade", color = com.alex.mfppro.ui.C.text, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.KeyboardArrowUp, "Slide up for the bar", tint = com.alex.mfppro.ui.C.muted, modifier = Modifier.size(16.dp))
                            }
                        } else BottomBar(
                            listOf(
                                NavItem("Dashboard", Icons.Filled.Dashboard, 0),
                                NavItem(if (tab == 4 && analysis) "Analysis" else "Markets", if (tab == 4 && analysis) Icons.Filled.Insights else Icons.Filled.QueryStats, 4, mode = if (tab == 4) (if (analysis) 1 else 0) else null, modes = listOf("List", "Analysis")),
                                // On Trade, this button flips between chart and position management.
                                NavItem("Trade", if (tab == 1 && compact) Icons.Filled.Tune else Icons.Filled.CandlestickChart, 1, mode = if (tab == 1) (if (compact) 1 else 0) else null, modes = listOf("Chart", "Trade")),
                                NavItem("Journal", Icons.AutoMirrored.Filled.MenuBook, 2),
                                // Opens the order panel over whatever screen is showing.
                                NavItem("Order", Icons.Filled.SwapVert, 5),
                            ),
                            tab,
                            pages = pageTabs.size,
                            onSwipeDown = if (tab == 1 && !compact) ({ focus = true }) else null,
                            dragPos = dragPos,
                            onDrag = { f ->
                                dragPos = f
                                // The pager takes the nearest page plus an offset within ±0.5.
                                val page = f.roundToInt()
                                pagerScope.launch { pager.scrollToPage(page, (f - page).coerceIn(-0.5f, 0.5f)) }
                            },
                            onDragEnd = {
                                val t = (dragPos ?: 0f).roundToInt().coerceIn(0, pageTabs.size - 1)
                                dragPos = null
                                if (pageTabs[t] == tab) pagerScope.launch { pager.animateScrollToPage(t) } else go(pageTabs[t])
                            },
                        ) {
                            // Order toggles the panel; any other tab closes it.
                            if (it == 5) com.alex.mfppro.ui.OrderPanel.open = if (orderOpen) null else (marketId ?: "") to com.alex.mfppro.ui.TicketRequest(buy = true)
                            else if (orderOpen) { com.alex.mfppro.ui.OrderPanel.open = null; if (it != tab) go(it) }
                            // Markets, like Trade, flips between its two views when tapped again.
                            else if (it == 4 && tab == 4) {
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                analysis = !analysis; repo.prefs.marketsAnalysis = analysis
                            } else if (it == 1 && tab == 1) {
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                // On the big chart the middle button drops the bar for the full screen; the pill
                                // it leaves brings up Trade. On Trade it goes back to the big chart.
                                if (compact) compact = false else focus = true
                            } else go(it)
                        }
                        }
                    },
                ) { pad ->
                    Box(Modifier.padding(pad)) {
                        // Main screens sit side by side in a pager that only the bottom bar moves
                        // (no swiping on the screens themselves); Settings opens over them.
                        if (mini) TradeScreen(repo, marketId, false, onPickMarket = { marketId = it; repo.prefs.lastMarketId = it }, mini = true)
                        else androidx.compose.animation.AnimatedContent(tab == 3, label = "settings",
                            transitionSpec = { androidx.compose.animation.fadeIn().togetherWith(androidx.compose.animation.fadeOut()) }) { inSettings ->
                            if (inSettings) SettingsScreen(repo, onBack = { tab = if (history.isNotEmpty()) history.removeAt(history.lastIndex) else 0 })
                            else androidx.compose.foundation.pager.HorizontalPager(pager, userScrollEnabled = false, key = { pageTabs[it] }) { i ->
                                when (pageTabs[i]) {
                                    0 -> PositionsScreen(repo, onOpenMarket = openMarket, onOpenSettings = { go(3) })
                                    1 -> TradeScreen(repo, marketId, compact, onPickMarket = openMarket, focus = focusOn,
                                        onOpenMarkets = { analysis = false; repo.prefs.marketsAnalysis = false; go(4) })
                                    2 -> com.alex.mfppro.ui.JournalScreen(repo, onOpenSettings = { go(3) })
                                    else -> OverviewScreen(repo, analysis, onOpenMarket = openMarket)
                                }
                            }
                        }
                        com.alex.mfppro.ui.OrderPanel.open?.let { (id, req) ->
                            val markets by repo.markets.collectAsStateWithLifecycle()
                            val venues by repo.venues.collectAsStateWithLifecycle()
                            val m = markets.firstOrNull { it.marketId == id } ?: venues.firstOrNull { it.marketId == id } ?: markets.firstOrNull { it.symbol == "BTC" }
                            if (m == null) com.alex.mfppro.ui.OrderPanel.open = null
                            else androidx.compose.runtime.key(id, req) { com.alex.mfppro.ui.OrderTicket(repo, m, req) { com.alex.mfppro.ui.OrderPanel.open = null } }
                        }
                        com.alex.mfppro.ui.PairPanel.open?.let { req ->
                            androidx.compose.runtime.key(req) { com.alex.mfppro.ui.PairTicket(repo, req) { com.alex.mfppro.ui.PairPanel.open = null } }
                        }
                    }
                }
                com.alex.mfppro.ui.Overlay.content?.invoke()
                com.alex.mfppro.ui.WidgetManage(repo, onOpenMarket = openMarket)
                // Order results above everything, panels and dialogs' backdrop included.
                AlertLine()
                TradeResultBanner(repo)
                }
            }
        }
    }
}
