package com.alex.mfppro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.StackedLineChart
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.SubcomposeAsyncImage
import com.alex.mfppro.data.AssetClasses
import com.alex.mfppro.data.Logos
import com.alex.mfppro.data.Market
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.Sub

/** Tabs for watchlists are keyed "list:<id>", beside All and the asset classes. */
private const val LIST_TAB = "list:"

/** MINE: a watchlist's own order (only offered on a list tab). */
private enum class SortKey(val label: String) { MINE("My order"), VOL("Volume"), CHG("Day"), H1("1h"), WEEK("7d"), OI("OI"), OIC("OI 24h"), FUND("Funding"), NAME("Name") }

/** Where the market list was, so opening a chart and coming back lands on the same rows. */
private object ListMemory {
    var query = ""
    var key: Any? = null
    var order: List<String> = emptyList()
    var index = 0
    var offset = 0
}

/**
 * Sortable market overview: every MFP market with 24h (from the UTC open) and 7d change, OI, OI change
 * and funding. Watchlists sit as tabs before the asset classes; long-press a market to add it to one.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun OverviewScreen(repo: Repo, analysis: Boolean = false, onOpenMarket: (String) -> Unit) {
    val markets by repo.markets.collectAsStateWithLifecycle()
    val stats by repo.market.stats.collectThrottled(500)
    val classes by repo.classes.collectAsStateWithLifecycle()
    val extras by repo.extras.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf(ListMemory.query) }
    var cls by remember { mutableStateOf(repo.prefs.overviewClass) }
    var sort by remember {
        val (k, d) = repo.prefs.overviewSort.split(":").let { it[0] to (it.getOrNull(1) != "asc") }
        mutableStateOf<Pair<SortKey, Boolean>>((SortKey.entries.firstOrNull { it.name.equals(k, true) } ?: SortKey.VOL) to d)
    }

    // Live 24h stats for every market while this page is open.
    DisposableEffect(markets) {
        val subs = markets.map { Sub("marketStats", it.provider, it.coin) }
        subs.forEach { repo.market.acquire(it) }
        onDispose { subs.forEach { repo.market.release(it) } }
    }
    // Reloads at most every 15 min, and as soon as a new UTC day starts (new daily candle, new day open).
    LaunchedEffect(markets) {
        while (markets.isNotEmpty()) {
            repo.loadOverviewExtras()
            kotlinx.coroutines.delay(minOf(60_000L, com.alex.mfppro.data.ServerClock.untilUtcMidnight() + 3_000))
        }
    }
    // Rolling 1h change from hourly candles: worked out while this list is open (see load1h below).
    val chg1h by repo.chg1h.collectAsStateWithLifecycle()


    val classOf = { m: Market -> AssetClasses.classOf(m, classes) }
    // Change since today's daily open (Settings → Daily open). Sorting uses only this, so markets
    // aren't ranked on two different measures while the opens load; still-loading ones sink.
    val sinceOpen = { m: Market ->
        val px = stats[m.feedKey]?.markPx
        val open = extras[m.marketId]?.dayOpen
        if (px != null && open != null && open > 0) (px / open - 1) * 100 else null
    }
    // Shown: the feed's rolling 24h until the opens load.
    val dayChg = { m: Market ->
        val px = stats[m.feedKey]?.markPx
        val open = extras[m.marketId]?.dayOpen
        if (px != null && open != null && open > 0) (px / open - 1) * 100 else stats[m.feedKey]?.change24hPct
    }
    val lists = Lists.of(repo)
    val classList = listOf("All") + lists.map { LIST_TAB + it.id } + markets.map(classOf).distinct().sortedBy {
        listOf("Crypto", "Stocks", "Indices", "Commodities", "FX", "Forex").indexOf(it).let { i -> if (i < 0) 99 else i }
    }
    // A saved class that no longer exists would leave the list empty.
    val activeCls = if (cls in classList) cls else "All"
    val listTab = activeCls.takeIf { it.startsWith(LIST_TAB) }?.removePrefix(LIST_TAB)
    val listIds = listTab?.let { id -> lists.firstOrNull { it.id == id }?.ids }.orEmpty()
    val tabLabel = { key: String -> if (key.startsWith(LIST_TAB)) lists.firstOrNull { LIST_TAB + it.id == key }?.let(Lists::label) ?: key else key }
    // "My order" only means something on a list tab; elsewhere it falls back to volume.
    val eff = if (sort.first == SortKey.MINE && listTab == null) SortKey.VOL to true else sort
    var adding by remember { mutableStateOf<Market?>(null) }
    var editing by remember { mutableStateOf(false) }
    val q = query.trim()
    val live = markets
        .filter { activeCls == "All" || (if (listTab != null) it.marketId in listIds else classOf(it) == activeCls) }
        .filter { q.isBlank() || it.symbol.contains(q, true) }
        .let { list ->
            val (key, desc) = eff
            // The opens arrive a few a second (MFP limits history requests). Until most of this list
            // has one, rank everything on the feed's rolling 24h instead of leaving the list unsorted;
            // still one measure for every row, never a mix.
            val opensReady = list.count { (extras[it.marketId]?.dayOpen ?: 0.0) > 0 } >= list.size * 0.8
            val sel: (Market) -> Double? = { m ->
                val s = stats[m.feedKey]
                when (key) {
                    SortKey.MINE, SortKey.NAME -> null
                    SortKey.CHG -> if (opensReady) sinceOpen(m) else s?.change24hPct
                    SortKey.H1 -> chg1h[m.marketId]
                    SortKey.WEEK -> extras[m.marketId]?.week
                    SortKey.VOL -> s?.dayNtlVlm
                    SortKey.OI -> s?.openInterestUsd
                    SortKey.OIC -> extras[m.marketId]?.oi24h
                    SortKey.FUND -> s?.fundingRate
                }
            }
            if (key == SortKey.MINE) list.sortedBy { listIds.indexOf(it.marketId) }.let { if (desc) it else it.reversed() }
            else if (key == SortKey.NAME) (if (desc) list.sortedByDescending { it.symbol } else list.sortedBy { it.symbol })
            else {
                // Markets without a value sink to the bottom either way.
                val (has, none) = list.partition { sel(it) != null }
                (if (desc) has.sortedByDescending { sel(it)!! } else has.sortedBy { sel(it)!! }) + none
            }
        }
    // Freeze the order between refreshes: re-sorting on every 50 ms tick made rows jump while scrolling.
    // A new sort/filter takes effect at once and starts at the top.
    val latest by androidx.compose.runtime.rememberUpdatedState(live)
    // Rolling 1h/4h/7d change only for the markets this filter lists, every 2 min while the list is open. The first
    // few passes come 4 s apart: they only work the figures out again (bars restored at start, prices arriving).
    LaunchedEffect(activeCls, q) {
        var n = 0
        while (true) {
            if (latest.isNotEmpty()) { repo.load1h(latest); n++ }
            kotlinx.coroutines.delay(if (n < 8) 4_000 else 120_000)
        }
    }
    val listKey = listOf(sort, activeCls, q, analysis)
    // Same list as last time: come back to its rows and scroll position instead of the top.
    val returning = remember { ListMemory.key == listKey && ListMemory.order.isNotEmpty() }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState(
        if (returning) ListMemory.index else 0, if (returning) ListMemory.offset else 0)
    var order by remember(sort, activeCls, q) {
        mutableStateOf(if (ListMemory.key == listKey && ListMemory.order.isNotEmpty()) ListMemory.order else live.map { it.marketId })
    }
    LaunchedEffect(listState) {
        androidx.compose.runtime.snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (i, o) -> ListMemory.index = i; ListMemory.offset = o }
    }
    SideEffect { ListMemory.key = listKey; ListMemory.order = order; ListMemory.query = query }
    // The first run after coming back keeps the restored position; a new sort, filter or search starts at the top.
    var restoring by remember { mutableStateOf(returning) }
    LaunchedEffect(sort, activeCls, q) {
        if (restoring) restoring = false else listState.scrollToItem(0)
        // Re-sort every second while stats are still arriving, then every 5 s.
        var n = 0
        while (true) {
            kotlinx.coroutines.delay(if (n++ < 8) 1_000 else 5_000)
            // Keyed rows keep the old first row in view after a reorder; stay pinned to the top if we were there.
            val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            order = latest.map { it.marketId }
            if (atTop) listState.scrollToItem(0)
        }
    }
    val byId = live.associateBy { it.marketId }
    val rows = order.mapNotNull { byId[it] }.let { r -> if (r.size == live.size) r else live }
    val setSort = { k: SortKey ->
        sort = if (sort.first == k) k to !sort.second else k to (k != SortKey.NAME)
        repo.prefs.overviewSort = sort.first.name + ":" + if (sort.second) "desc" else "asc"
    }
    val fundingCol = sort.first == SortKey.FUND

    if (analysis) {
        var view by remember { mutableStateOf(repo.prefs.analysisView.takeIf { v -> ANALYSIS_TABS.any { it.key == v } } ?: "CHARTS") }
        val tab = ANALYSIS_TABS.first { it.key == view }
        Column(Modifier.fillMaxSize().background(C.bg)) {
            Text("Analysis", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = C.text, modifier = Modifier.padding(14.dp, 8.dp, 10.dp, 0.dp))
            AnalysisTabBar(view) { view = it; repo.prefs.analysisView = it }
            // One line on what this tab is for, so nobody has to guess.
            Text(tab.what, color = C.muted, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 14.dp).padding(bottom = 4.dp))
            when (view) {
                "CHARTS" -> MultiChart(repo, onOpenMarket)
                "SPECIAL" -> SpecialTrades(repo)
                "CAL" -> CalendarTab(repo, onOpenMarket)
                "OI" -> OiAnalysis(repo)
                "SCAN" -> AnalysisScreen(repo, onOpenMarket, scanOnly = true)
                else -> AnalysisScreen(repo, onOpenMarket)
            }
        }
        return
    }
    // Search: hiding the keyboard keeps the results; closing search clears them.
    var searching by remember { mutableStateOf(query.isNotEmpty()) }
    var searchFocused by remember { mutableStateOf(false) }
    // Bumped when search opens or is cleared, to put the cursor (and keyboard) back in the field.
    var focusTick by remember { mutableStateOf(0) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val searchFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val hideKeyboard: () -> Unit = { focusManager.clearFocus(); keyboard?.hide() }
    val closeSearch = { hideKeyboard(); searching = false; query = "" }
    LaunchedEffect(focusTick) {
        if (focusTick == 0) return@LaunchedEffect
        // Wait a frame so the field is laid out before asking for focus.
        androidx.compose.runtime.withFrameNanos { }
        runCatching { searchFocus.requestFocus() }
        keyboard?.show()
    }
    // Scrolling the list puts the keyboard away.
    LaunchedEffect(listState) {
        androidx.compose.runtime.snapshotFlow { listState.isScrollInProgress }
            .collect { if (it && searchFocused) hideKeyboard() }
    }
    // Back: the keyboard goes first (the system does that), then search itself; never leaves the screen.
    androidx.activity.compose.BackHandler(enabled = searching) { closeSearch() }
    // Tapping anything that isn't a button or a row (title, gaps, headers' padding) hides the keyboard.
    Column(Modifier.fillMaxSize().background(C.bg).pointerInput(Unit) { detectTapGestures { hideKeyboard() } }) {
        Row(Modifier.fillMaxWidth().padding(14.dp, 6.dp, 10.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Markets", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = C.text)
            Spacer(Modifier.width(6.dp))
            Text("${rows.size}", style = num.copy(fontSize = 12.sp, color = C.muted))
            Spacer(Modifier.weight(1f))
            androidx.compose.material3.Icon(
                if (searching) Icons.Filled.Close else Icons.Filled.Search, if (searching) "Close search" else "Search",
                tint = if (searching) C.accent else C.muted,
                modifier = Modifier.clip(CircleShape).clickable {
                    if (searching) closeSearch() else { searching = true; focusTick++ }
                }.padding(6.dp).size(20.dp),
            )
        }
        androidx.compose.animation.AnimatedVisibility(searching) {
            SearchField(
                query, { query = it },
                onClear = { query = ""; focusTick++ },
                onDone = hideKeyboard,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 2.dp)
                    .focusRequester(searchFocus).onFocusChanged { searchFocused = it.isFocused },
            )
        }
        // Watchlists, then asset classes, as underlined text tabs; "Lists" at the end edits them.
        LazyRow(contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            items(classList) { c ->
                val on = c == activeCls
                val n = when {
                    c == "All" -> markets.size
                    c.startsWith(LIST_TAB) -> lists.firstOrNull { LIST_TAB + it.id == c }?.ids?.count { id -> markets.any { it.marketId == id } } ?: 0
                    else -> markets.count { classOf(it) == c }
                }
                Column(
                    Modifier.clip(RoundedCornerShape(6.dp)).clickable {
                        cls = c; repo.prefs.overviewClass = c
                        // A list opens in its own order; a class keeps the chosen sort.
                        if (c.startsWith(LIST_TAB)) sort = SortKey.MINE to true
                    }.padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tabLabel(c), color = if (on) C.text else C.muted, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                        Text(" $n", style = num.copy(fontSize = 10.sp, color = C.muted))
                    }
                    Box(Modifier.padding(top = 4.dp).width(22.dp).height(2.dp).clip(CircleShape).background(if (on) C.accent else Color.Transparent))
                }
            }
            item {
                Text("✎ Lists", color = C.accent, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { editing = true }.padding(horizontal = 8.dp, vertical = 6.dp).padding(bottom = 6.dp))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(C.line))
        // Sort: plain text tokens; tap the active one again to flip direction.
        LazyRow(contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            item { Text("Sort", color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(end = 4.dp)) }
            items(SortKey.entries.filter { it != SortKey.MINE || listTab != null }) { k ->
                val on = eff.first == k
                Text(
                    k.label + if (on && k != SortKey.MINE) (if (eff.second) " ↓" else " ↑") else "",
                    fontSize = 12.sp, color = if (on) C.accent else C.text.copy(alpha = 0.75f), fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (on) C.accent.copy(alpha = 0.12f) else Color.Transparent)
                        .clickable { setSort(k) }.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        // Column headers double as sort shortcuts.
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 4.dp)) {
            HeaderCell("Market", Modifier.weight(1f), TextAlign.Start) { setSort(SortKey.NAME) }
            // "Day" is the change since today's 00:00 UTC open (rolling 24h until daily candles load).
            HeaderCell("Price · Day", Modifier.width(84.dp)) { setSort(SortKey.CHG) }
            HeaderCell("1h", Modifier.width(46.dp)) { setSort(SortKey.H1) }
            HeaderCell("7d", Modifier.width(48.dp)) { setSort(SortKey.WEEK) }
            HeaderCell(if (fundingCol) "Funding" else "OI 24h", Modifier.width(54.dp)) { setSort(if (fundingCol) SortKey.FUND else SortKey.OIC) }
        }
        if (listTab != null && rows.isEmpty() && q.isBlank()) Text(
            if (listTab == com.alex.mfppro.data.WatchList.FAV) "No favourites yet. Tap ☆ beside a market to add it, or long-press any market to add it to a list."
            else "This list is empty. Long-press any market (in All or a class tab) and pick this list.",
            color = C.muted, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(16.dp),
        )
        adding?.let { m -> AddToListSheet(repo, m) { adding = null } }
        if (editing) WatchlistsSheet(repo) { editing = false }
        LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 12.dp)) {
            // Not keyed: after a re-sort the list stays at the same index (the top), not on the old first row.
            items(rows) { m ->
                val s = stats[m.feedKey]
                val x = extras[m.marketId]
                val chg = dayChg(m)
                Row(
                    Modifier.fillMaxWidth().combinedClickable(onLongClick = { hideKeyboard(); adding = m }) { hideKeyboard(); onOpenMarket(m.marketId) }.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FavStar(repo, m.marketId, 16.dp)
                    Spacer(Modifier.width(2.dp))
                    MarketLogo(m, classOf(m), 30.dp)
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(m.symbol, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
                            Spacer(Modifier.width(5.dp))
                            VenueTag(m.provider)
                        }
                        Text(
                            "Vol " + fmtCompact(s?.dayNtlVlm) + (s?.openInterestUsd?.let { " · OI " + fmtCompact(it) } ?: ""),
                            style = num.copy(fontSize = 10.sp, color = C.muted), maxLines = 1,
                        )
                    }
                    Column(Modifier.width(84.dp), horizontalAlignment = Alignment.End) {
                        Text(fmtPrice(s?.markPx), style = num.copy(fontSize = 13.sp), maxLines = 1)
                        ChangePill(chg)
                    }
                    val h1 = chg1h[m.marketId]
                    Text(fmtPct(h1), style = num.copy(fontSize = 11.sp, color = pnlColor(h1)), textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(46.dp))
                    Text(fmtPct(x?.week), style = num.copy(fontSize = 11.sp, color = pnlColor(x?.week)), textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(48.dp))
                    if (fundingCol) Text(
                        fmtFunding(s?.fundingRate),
                        style = num.copy(fontSize = 10.sp, color = pnlColor(s?.fundingRate)), textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(54.dp),
                    ) else Text(fmtPct(x?.oi24h), style = num.copy(fontSize = 11.sp, color = pnlColor(x?.oi24h)), textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(54.dp))
                }
            }
        }
    }
}

/** The ticker search box: Search key on the keyboard, and an × inside that empties it (shown only with text). */
@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, onClear: () -> Unit, onDone: () -> Unit, modifier: Modifier) {
    Row(
        modifier.padding(top = 6.dp).height(44.dp).clip(RoundedCornerShape(10.dp)).background(C.bg)
            .border(1.dp, C.line, RoundedCornerShape(10.dp)).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Search, null, tint = C.muted, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text("Search ticker", color = C.muted.copy(alpha = 0.6f), fontSize = 14.sp)
            androidx.compose.foundation.text.BasicTextField(
                value, onChange, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = Inter, fontSize = 14.sp, color = C.text),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(C.accent),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Search,
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onDone() }, onDone = { onDone() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) Icon(
            Icons.Filled.Close, "Clear search", tint = C.muted,
            modifier = Modifier.clip(CircleShape).clickable(onClick = onClear).padding(8.dp).size(18.dp),
        )
    }
}

@Composable
private fun HeaderCell(label: String, modifier: Modifier, align: TextAlign = TextAlign.End, onClick: () -> Unit) {
    Text(label, color = C.muted, fontSize = 10.sp, textAlign = align, maxLines = 1, modifier = modifier.clickable(onClick = onClick).padding(vertical = 8.dp))
}

@Composable
private fun ChangePill(pct: Double?) {
    val col = pnlColor(pct)
    Text(
        fmtPct(pct), style = num.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (pct == null || pct == 0.0) C.muted else Color.White),
        modifier = Modifier.padding(top = 2.dp).clip(RoundedCornerShape(4.dp))
            .background(if (pct == null || pct == 0.0) C.panel2 else col.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** Ticker logo: image where one exists, a drawn tile for commodities/indices, else a letter. */
@Composable
fun MarketLogo(m: Market, cls: String, size: Dp = 34.dp) {
    val tile = Logos.tile(m.symbol)
    if (tile != null) {
        Box(Modifier.size(size).clip(CircleShape).background(Color(tile.bg)), contentAlignment = Alignment.Center) {
            Text(tile.text, color = Color(tile.fg), fontWeight = FontWeight.Bold, fontSize = (size.value * if (tile.text.length > 2) 0.3f else 0.4f).sp, maxLines = 1)
        }
        return
    }
    RoundImage(Logos.ticker(m.symbol, cls), m.symbol, size)
}

/** Ticker logo from a coin alone, for rows (positions) that have no Market at hand. */
@Composable
fun CoinLogo(coin: String, provider: String, size: Dp = 18.dp) {
    val tile = Logos.tile(coin)
    if (tile != null) {
        Box(Modifier.size(size).clip(CircleShape).background(Color(tile.bg)), contentAlignment = Alignment.Center) {
            Text(tile.text, color = Color(tile.fg), fontWeight = FontWeight.Bold, fontSize = (size.value * if (tile.text.length > 2) 0.3f else 0.4f).sp, maxLines = 1)
        }
        return
    }
    // Ostium lists stocks and FX; everything else here is crypto.
    RoundImage(Logos.ticker(coin, if (provider == "ostium") "Stocks" else "Crypto"), coin, size)
}

@Composable
private fun RoundImage(url: String?, name: String, size: Dp) {
    val fallback = @Composable {
        Box(Modifier.size(size).clip(CircleShape).background(letterColor(name)), contentAlignment = Alignment.Center) {
            Text(name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.45f).sp)
        }
    }
    if (url == null) { fallback(); return }
    SubcomposeAsyncImage(
        model = url, contentDescription = name,
        modifier = Modifier.size(size).clip(CircleShape),
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        loading = { fallback() }, error = { fallback() },
    )
}

private val palette = listOf(0xFF3B82F6, 0xFF8B5CF6, 0xFFEC4899, 0xFF14B8A6, 0xFFF59E0B, 0xFF6366F1, 0xFF10B981, 0xFFEF4444)
private fun letterColor(s: String) = Color(palette[(s.hashCode() and 0x7fffffff) % palette.size])

private class AnalysisTab(val key: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val color: Color, val what: String)

private val ANALYSIS_TABS = listOf(
    AnalysisTab("CHARTS", "Charts", androidx.compose.material.icons.Icons.Filled.GridView, Color(0xFF3B82F6),
        "Four markets side by side. Tap a name to swap it."),
    AnalysisTab("CORR", "Correlation", androidx.compose.material.icons.Icons.Filled.Hub, Color(0xFFF59E0B),
        "Which markets move together, how that stacks your risk, and how big to size each."),
    AnalysisTab("OI", "OI", androidx.compose.material.icons.Icons.Filled.StackedLineChart, Color(0xFFF0B90B),
        "Open interest under price from Binance or Bybit, each bar coloured by who is opening or closing."),
    AnalysisTab("SCAN", "Scanner", androidx.compose.material.icons.Icons.Filled.Radar, Color(0xFF22C55E),
        "Coins leading BTC, coiled ones about to move, and which to avoid. Then movers and crowded funding or OI."),
    AnalysisTab("SPECIAL", "Pairs", androidx.compose.material.icons.Icons.AutoMirrored.Filled.CompareArrows, Color(0xFFA78BFA),
        "Pair trades: long one, short the other when their spread is stretched."),
    AnalysisTab("CAL", "Calendar", androidx.compose.material.icons.Icons.Filled.Event, Color(0xFFF472B6),
        "Economic releases and earnings, and which ones put the funded-account news restriction on."),
)

/** Full-width tabs, icon over label, each in its own colour when selected. */
@Composable
private fun AnalysisTabBar(selected: String, onSelect: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).clip(RoundedCornerShape(12.dp)).background(C.panel2).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        ANALYSIS_TABS.forEach { t ->
            val on = t.key == selected
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(if (on) t.color.copy(alpha = 0.18f) else Color.Transparent)
                    .clickable { onSelect(t.key) }.padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                androidx.compose.material3.Icon(t.icon, null, tint = if (on) t.color else C.muted, modifier = Modifier.size(18.dp))
                // Five tabs: 10sp keeps "Correlation" on one line on a narrow phone.
                Text(t.label, color = if (on) t.color else C.muted, fontSize = 10.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
            }
        }
    }
}
