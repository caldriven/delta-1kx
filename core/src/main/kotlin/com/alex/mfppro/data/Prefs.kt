package com.alex.mfppro.data

/** A named, ordered list of markets (ids), shown as a tab in Markets. */
@kotlinx.serialization.Serializable
data class WatchList(val id: String, val name: String, val ids: List<String>) {
    companion object { const val FAV = "fav" }
}

/** App settings. [secure] holds the API key and terms acceptance (encrypted on every platform); [plain] holds the rest. */
class Prefs(private val secure: KvStore, private val plain: KvStore) {

    var apiKey: String?
        get() = secure.getString("api_key", null)
        set(v) = secure.edit().putString("api_key", v).apply()

    /** Alpha terms version accepted with the key, and when; kept through a settings reset. */
    val termsAccepted: Int get() = secure.getInt("terms_version", 0)
    val termsAcceptedAt: Long get() = secure.getLong("terms_at", 0L)
    fun acceptTerms(version: Int) =
        secure.edit().putInt("terms_version", version).putLong("terms_at", System.currentTimeMillis()).apply()

    /** Empty means "all accounts". */
    var selectedAccounts: Set<String>
        get() = plain.getStringSet("selected_accounts", emptySet())!!.toSet()
        set(v) = plain.edit().putStringSet("selected_accounts", v).apply()

    /** Markets held on any account lately, "provider|coin|lastSeenMs" per line: their charts are fetched ahead. */
    var tradedMarkets: String
        get() = plain.getString("traded_markets", "")!!
        set(v) = plain.edit().putString("traded_markets", v).apply()

    var lastMarketId: String?
        get() = plain.getString("last_market", null)
        set(v) = plain.edit().putString("last_market", v).apply()

    var tradeAccountId: String?
        get() = plain.getString("trade_account", null)
        set(v) = plain.edit().putString("trade_account", v).apply()

    var confirmOrders: Boolean
        get() = plain.getBoolean("confirm_orders", true)
        set(v) = plain.edit().putBoolean("confirm_orders", v).apply()

    var slippageBps: Int
        get() = plain.getInt("slippage_bps", 20)
        set(v) = plain.edit().putInt("slippage_bps", v).apply()

    var quickSizes: List<Int>
        get() = plain.getString("quick_sizes", "250,500,1000")!!.split(",").mapNotNull { it.trim().toIntOrNull() }
        set(v) = plain.edit().putString("quick_sizes", v.joinToString(",")).apply()

    fun leverage(marketId: String, default: Int) = plain.getInt("lev_$marketId", default)
    fun setLeverage(marketId: String, v: Int) = plain.edit().putInt("lev_$marketId", v).apply()

    var marginMode: String
        get() = plain.getString("margin_mode", "cross")!!
        set(v) = plain.edit().putString("margin_mode", v).apply()

    /** Cross or isolated for new positions on this account; falls back to the last one used anywhere. */
    fun marginModeFor(accountId: String?): String =
        accountId?.let { plain.getString("margin_$it", null) } ?: marginMode
    fun setMarginModeFor(accountId: String, v: String) {
        plain.edit().putString("margin_$accountId", v).apply(); marginMode = v
    }

    /** What the app calls an account; MFP's own name is untouched. Blank clears it. */
    fun setNickname(accountId: String, v: String) {
        val t = v.trim()
        plain.edit().apply { if (t.isEmpty()) remove("nick_$accountId") else putString("nick_$accountId", t) }.apply()
        if (t.isEmpty()) Nicknames.map.remove(accountId) else Nicknames.map[accountId] = t
    }

    init {
        plain.all.forEach { (k, v) -> if (k.startsWith("nick_") && v is String) Nicknames.map[k.removePrefix("nick_")] = v }
    }

    var lockEnabled: Boolean
        get() = plain.getBoolean("lock_enabled", true)
        set(v) = plain.edit().putBoolean("lock_enabled", v).apply()

    /** No new trades from lockStart:00 until lockEnd:00, Oslo time. */
    var lockStart: Int
        get() = plain.getInt("lock_start", 0)
        set(v) = plain.edit().putInt("lock_start", v).apply()

    var lockEnd: Int
        get() = plain.getInt("lock_end", 7)
        set(v) = plain.edit().putInt("lock_end", v).apply()

    fun locked() = tradeLocked(lockEnabled, lockStart, lockEnd)
    /** "06:00": when the night lock ends. */
    fun lockUntil() = String.format(java.util.Locale.US, "%02d:00", lockEnd)
    /** The one night-lock message, everywhere it blocks something. */
    fun lockMessage() = "Night lock: no new trades until ${lockUntil()} Oslo. Closing still works."

    var assetClasses: String
        get() = plain.getString("asset_classes", "")!!
        set(v) = plain.edit().putString("asset_classes", v).apply()

    /** Today's daily opens per market, kept across restarts: "<day start>|<open setting>" then "id=open" lines. */
    var dayOpens: String
        get() = plain.getString("day_opens", "")!!
        set(v) = plain.edit().putString("day_opens", v).apply()

    /** The overview's 7-day references, last OI changes and last hourly bars per market, kept across restarts ([OverviewCache]). */
    var overviewCache: String
        get() = plain.getString("overview_cache", "")!!
        set(v) = plain.edit().putString("overview_cache", v).apply()

    var overviewSort: String
        get() = plain.getString("overview_sort", "vol:desc")!!
        set(v) = plain.edit().putString("overview_sort", v).apply()

    var overviewClass: String
        get() = plain.getString("overview_class", "All")!!
        set(v) = plain.edit().putString("overview_class", v).apply()

    /** Display-only payout share applied to positive PnL: 100, 90 or 80. */
    var profitSplit: Int
        get() = plain.getInt("profit_split", 100)
        set(v) = plain.edit().putInt("profit_split", v).apply()

    var alertsEnabled: Boolean
        get() = plain.getBoolean("alerts_enabled", true)
        set(v) = plain.edit().putBoolean("alerts_enabled", v).apply()

    /** Alert when drawdown left drops below this many dollars (0 = off). */
    var alertRoomUsd: Int
        get() = plain.getInt("alert_room_usd", 300)
        set(v) = plain.edit().putInt("alert_room_usd", v).apply()

    /** Alert when drawdown left drops below this share of the allowance (0 = off). */
    var alertRoomPct: Int
        get() = plain.getInt("alert_room_pct", 25)
        set(v) = plain.edit().putInt("alert_room_pct", v).apply()

    var monitorBackground: Boolean
        get() = plain.getBoolean("monitor_background", false)
        set(v) = plain.edit().putBoolean("monitor_background", v).apply()

    /** While the background monitor runs: one ongoing notification per open position, under the live summary. */
    var positionNotifs: Boolean
        get() = plain.getBoolean("position_notifs", true)
        set(v) = plain.edit().putBoolean("position_notifs", v).apply()
    /** How many positions get their own notification, largest first (1 = only the largest; Android caps updates, so at most 8). */
    var positionNotifCount: Int
        get() = plain.getInt("position_notif_count", 8)
        set(v) = plain.edit().putInt("position_notif_count", v).apply()
    /**
     * Distance to breach in each position notification: "position" = this position alone moving,
     * "account" = every open position on the account moving together (net exposure), "usd" = dollars only.
     */
    var breachBasis: String
        get() = plain.getString("breach_basis", "position")!!
        set(v) = plain.edit().putString("breach_basis", v).apply()
    /** What a position notification shows besides PnL: any of price, breach, entry, value, exits. */
    var positionNotifFields: Set<String>
        get() = plain.getString("position_notif_fields", null)?.split(',')?.filter { it.isNotBlank() }?.toSet()
            ?: setOf("price", "breach", "entry", "value", "exits")
        set(v) = plain.edit().putString("position_notif_fields", v.joinToString(",")).apply()

    /**
     * Watchlists in tab order: Favourites (id [WatchList.FAV], always there, the star's list) and the
     * user's own. Lists, not settings: a reset keeps them.
     */
    var watchlists: List<WatchList>
        get() {
            val saved = plain.getString("watchlists", null)?.let {
                runCatching { notifyJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(WatchList.serializer()), it) }.getOrNull()
            }.orEmpty()
            return if (saved.any { it.id == WatchList.FAV }) saved else listOf(WatchList(WatchList.FAV, "Favourites", emptyList())) + saved
        }
        set(v) = plain.edit().putString("watchlists", notifyJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(WatchList.serializer()), v)).apply()

    /** The watchlist the Markets home-screen widget shows. */
    var widgetListId: String
        get() = plain.getString("widget_list", WatchList.FAV)!!
        set(v) = plain.edit().putString("widget_list", v).apply()

    /** The account the home-screen widgets show; null = every active account. */
    var widgetAccountId: String?
        get() = plain.getString("widget_account", null)
        set(v) = plain.edit().putString("widget_account", v).apply()
    /** Chart widget candle size: 5m, 15m or 1h. */
    var widgetTf: String
        get() = plain.getString("widget_tf", "5m")!!
        set(v) = plain.edit().putString("widget_tf", v).apply()
    /** What the chart widget draws over the candles: any of ema20, ema50, vwap, bb, volume, levels (entry/TP/SL). */
    var widgetIndicators: Set<String>
        get() = plain.getString("widget_ind", null)?.split(',')?.filter { it.isNotBlank() }?.toSet()
            ?: setOf("ema20", "volume", "levels")
        set(v) = plain.edit().putString("widget_ind", v.joinToString(",")).apply()

    var colorBlind: Boolean
        get() = plain.getBoolean("color_blind", false)
        set(v) = plain.edit().putBoolean("color_blind", v).apply()

    var lastInterval: String
        get() = plain.getString("last_interval", "15m")!!
        set(v) = plain.edit().putString("last_interval", v).apply()

    var showOpens: Boolean
        get() = plain.getBoolean("show_opens", true)
        set(v) = plain.edit().putBoolean("show_opens", v).apply()

    var showVp: Boolean
        get() = plain.getBoolean("show_vp", false)
        set(v) = plain.edit().putBoolean("show_vp", v).apply()

    /** Volume bars under the candles (on by default, as they always were). */
    var showVol: Boolean
        get() = plain.getBoolean("show_vol", true)
        set(v) = plain.edit().putBoolean("show_vol", v).apply()

    /** Trade screen: show positions from every active account instead of just the trading one. */
    var tradeShowAll: Boolean
        get() = plain.getBoolean("trade_show_all", false)
        set(v) = plain.edit().putBoolean("trade_show_all", v).apply()

    /** Alpha: the order-flow bubble chart on the Trade screen. Hidden by default. */
    var showFlowChart: Boolean
        get() = plain.getBoolean("show_flow", false)
        set(v) = plain.edit().putBoolean("show_flow", v).apply()

    var realtimePnl: Boolean
        get() = plain.getBoolean("realtime_pnl", true)
        set(v) = plain.edit().putBoolean("realtime_pnl", v).apply()

    var showPoc: Boolean
        get() = plain.getBoolean("show_poc", true)
        set(v) = plain.edit().putBoolean("show_poc", v).apply()

    var hideComp: Boolean
        get() = plain.getBoolean("hide_comp", false)
        set(v) = plain.edit().putBoolean("hide_comp", v).apply()
    /**
     * Post only for limit orders: a limit at or through the book is refused instead of filling at
     * market. MFP has no post-only flag; it's leaving out marketable_limit_acknowledged.
     */
    /** Market orders go out as a smart market order (see SmartMarket): small pieces, never past the candle. */
    var smartMarket: Boolean
        get() = plain.getBoolean("smart_market", false)
        set(v) = plain.edit().putBoolean("smart_market", v).apply()
    /** How many pieces a smart market order is cut into (fewer when the size is near the minimum). */
    var smartPieces: Int
        get() = plain.getInt("smart_pieces", 5)
        set(v) = plain.edit().putInt("smart_pieces", v).apply()
    var postOnly: Boolean
        get() = plain.getBoolean("post_only", true)
        set(v) = plain.edit().putBoolean("post_only", v).apply()

    var confirmCloseAll: Boolean
        get() = plain.getBoolean("confirm_close_all", true)
        set(v) = plain.edit().putBoolean("confirm_close_all", v).apply()

    /**
     * The one confirm rule, as Settings words it: "Confirm orders" covers new orders, partial closes,
     * reversals and cancels; "Confirm full closes" covers closing a whole position or everything.
     */
    fun needsConfirm(kind: Confirm) = when (kind) {
        Confirm.Order -> confirmOrders
        Confirm.Full -> confirmCloseAll
    }

    var showSessions: Boolean
        get() = plain.getBoolean("show_sessions", true)
        set(v) = plain.edit().putBoolean("show_sessions", v).apply()
    var sessionEu: Boolean
        get() = plain.getBoolean("session_eu", false)
        set(v) = plain.edit().putBoolean("session_eu", v).apply()

    /** Liquidation overlay: untouched liquidity pools at the right edge plus the sweep target each side. */
    var showLiq: Boolean
        get() = plain.getBoolean("show_liq", true)
        set(v) = plain.edit().putBoolean("show_liq", v).apply()
    var chipLiq: Boolean
        get() = plain.getBoolean("chip_liq", true)
        set(v) = plain.edit().putBoolean("chip_liq", v).apply()
    /** Liquidation levels also from forced moves (long flushes and pumps), not only compressed ranges. */
    var liqEvents: Boolean
        get() = plain.getBoolean("liq_events", true)
        set(v) = plain.edit().putBoolean("liq_events", v).apply()
    /** How many past sources of each kind the chart keeps. */
    var liqHistory: Int
        get() = plain.getInt("liq_history", 2)
        set(v) = plain.edit().putInt("liq_history", v).apply()
    /** Post-only limit close: how far past the touch, in basis points, so the order rests instead of being refused. */
    var closeMarginBps: Float
        get() = plain.getFloat("close_margin_bps", 2f)
        set(v) = plain.edit().putFloat("close_margin_bps", v).apply()
    /** Untouched liquidity pools as heat along the chart's right edge, with the pivots. */
    var liqHeat: Boolean
        get() = plain.getBoolean("liq_heat", false)
        set(v) = plain.edit().putBoolean("liq_heat", v).apply()
    /** Leverage bands (long/short liquidation lines around the average price) with the pools. */
    var liqBands: Boolean
        get() = plain.getBoolean("liq_bands", false)
        set(v) = plain.edit().putBoolean("liq_bands", v).apply()
    /** Leverage tiers for the liquidation overlay, e.g. "25,50,100". */
    var liqTiers: List<Int>
        get() = (plain.getString("liq_tiers", null) ?: "25,50,100").split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 2..500 }.distinct().sorted()
        set(v) = plain.edit().putString("liq_tiers", v.distinct().sorted().joinToString(",")).apply()
    var liqBase: String
        get() = plain.getString("liq_base", null) ?: Liquidity.Base.VWMA.name
        set(v) = plain.edit().putString("liq_base", v).apply()

    /** Bars for the leverage bands' VWMA / rolling VWAP. */
    var liqLength: Int
        get() = plain.getInt("liq_length", 20).coerceIn(2, 500)
        set(v) = plain.edit().putInt("liq_length", v).apply()
    /** Maintenance margin rate for the liquidation prices: liquidated with this much margin left. */
    var liqMmr: Float
        get() = plain.getFloat("liq_mmr", 0.005f)
        set(v) = plain.edit().putFloat("liq_mmr", v).apply()

    fun liqSettings() = Liquidity.Settings(
        tiers = liqTiers.ifEmpty { listOf(25, 50, 100) },
        base = runCatching { Liquidity.Base.valueOf(liqBase) }.getOrDefault(Liquidity.Base.VWMA),
        length = liqLength,
        mmr = liqMmr.toDouble(),
    )

    /** Volume profile range: "auto" (today on 1h and under, else the bars on screen), "visible" or "session" (today). */
    var vpRange: String
        get() = plain.getString("vp_range", null) ?: "auto"
        set(v) = plain.edit().putString("vp_range", v).apply()
    /** Naked POCs (earlier days' POCs price hasn't traded through) with the POC lines. */
    var nakedPocs: Boolean
        get() = plain.getBoolean("naked_pocs", true)
        set(v) = plain.edit().putBoolean("naked_pocs", v).apply()
    // Which lines the opens toggle draws.
    var opensDay: Boolean
        get() = plain.getBoolean("opens_day", true)
        set(v) = plain.edit().putBoolean("opens_day", v).apply()
    var opensWeek: Boolean
        get() = plain.getBoolean("opens_week", true)
        set(v) = plain.edit().putBoolean("opens_week", v).apply()
    var opensMonth: Boolean
        get() = plain.getBoolean("opens_month", true)
        set(v) = plain.edit().putBoolean("opens_month", v).apply()
    /** The New York midnight open (on 1h and under). */
    var opensNyMid: Boolean
        get() = plain.getBoolean("opens_ny_mid", false)
        set(v) = plain.edit().putBoolean("opens_ny_mid", v).apply()
    /** Previous day's high and low (UTC days). */
    var prevDay: Boolean
        get() = plain.getBoolean("prev_day", false)
        set(v) = plain.edit().putBoolean("prev_day", v).apply()
    /** Opens further than this (%) from the price are drawn faint; 100 = never. */
    var fadePct: Float
        get() = plain.getFloat("fade_pct", 100f)
        set(v) = plain.edit().putFloat("fade_pct", v).apply()

    /** Puts every indicator fine-tuning setting back to its default (not which indicators are on). */
    fun resetIndicatorTuning() = plain.edit().apply {
        listOf("liq_tiers", "liq_base", "liq_length", "liq_mmr", "liq_history", "liq_events", "liq_heat", "liq_bands",
            "vp_range", "naked_pocs", "opens_day", "opens_week", "opens_month", "opens_ny_mid", "prev_day", "fade_pct",
            "sess_off", "sess_band", "sess_labels", "sess_liqs", "sess_liq_src", "sess_liq_keep", "sess_liq_taken").forEach(::remove)
    }.apply()
    var killzones: Boolean
        get() = plain.getBoolean("killzones", true)
        set(v) = plain.edit().putBoolean("killzones", v).apply()

    // Session and killzone tuning (see Killzones.Settings). Defaults draw what the chart always drew.
    /** Ids of the killzones and market sessions switched off one by one. */
    var sessOff: Set<String>
        get() = (plain.getString("sess_off", null) ?: "").split(',').filter { it.isNotBlank() }.toSet()
        set(v) = plain.edit().putString("sess_off", v.sorted().joinToString(",")).apply()
    /** A faint band down the whole chart instead of the thin strip. */
    var sessBand: Boolean
        get() = plain.getBoolean("sess_band", false)
        set(v) = plain.edit().putBoolean("sess_band", v).apply()
    var sessLabels: Boolean
        get() = plain.getBoolean("sess_labels", true)
        set(v) = plain.edit().putBoolean("sess_labels", v).apply()
    /** Session highs and lows: each finished window's high and low until price takes them. */
    var sessLiqs: Boolean
        get() = plain.getBoolean("sess_liqs", false)
        set(v) = plain.edit().putBoolean("sess_liqs", v).apply()
    /** Which windows give session highs and lows: "kz", "mkt" or "both". */
    var sessLiqSource: String
        get() = plain.getString("sess_liq_src", null) ?: "kz"
        set(v) = plain.edit().putString("sess_liq_src", v).apply()
    var sessLiqKeep: Int
        get() = plain.getInt("sess_liq_keep", 2).coerceIn(1, 10)
        set(v) = plain.edit().putInt("sess_liq_keep", v).apply()
    /** Keep taken session highs and lows, faint, ending where they were taken. */
    var sessLiqTaken: Boolean
        get() = plain.getBoolean("sess_liq_taken", false)
        set(v) = plain.edit().putBoolean("sess_liq_taken", v).apply()

    fun sessionSettings() = Killzones.Settings(sessOff, sessBand, sessLabels, sessLiqs, sessLiqSource, sessLiqKeep, sessLiqTaken)

    var largeOnly: Boolean
        get() = plain.getBoolean("large_only", false)
        set(v) = plain.edit().putBoolean("large_only", v).apply()
    var largeTradeMin: Int
        get() = plain.getInt("large_trade_min", 250_000)
        set(v) = plain.edit().putInt("large_trade_min", v).apply()

    var ordersAllMarkets: Boolean
        get() = plain.getBoolean("orders_all_markets", true)
        set(v) = plain.edit().putBoolean("orders_all_markets", v).apply()

    var dashAll: Boolean
        get() = plain.getBoolean("dash_all", false)
        set(v) = plain.edit().putBoolean("dash_all", v).apply()

    // Which indicator toggles appear above the chart, and whether that bar is open.
    var chipOpens: Boolean
        get() = plain.getBoolean("chip_opens", true)
        set(v) = plain.edit().putBoolean("chip_opens", v).apply()
    var chipPivots: Boolean
        get() = plain.getBoolean("chip_pivots", true)
        set(v) = plain.edit().putBoolean("chip_pivots", v).apply()
    /** Daily open: an hour in a time zone (summer time follows the zone). Default 00:00 UTC. */
    var dayOpenZone: String
        get() = plain.getString("day_open_zone", "UTC")!!
        set(v) = plain.edit().putString("day_open_zone", v).apply()
    var dayOpenHour: Int
        get() = plain.getInt("day_open_hour", 0)
        set(v) = plain.edit().putInt("day_open_hour", v).apply()


    var showPivots: Boolean
        get() = plain.getBoolean("show_pivots", false)
        set(v) = plain.edit().putBoolean("show_pivots", v).apply()
    var chipVp: Boolean
        get() = plain.getBoolean("chip_vp", true)
        set(v) = plain.edit().putBoolean("chip_vp", v).apply()
    var chipVol: Boolean
        get() = plain.getBoolean("chip_vol", true)
        set(v) = plain.edit().putBoolean("chip_vol", v).apply()
    var chipPoc: Boolean
        get() = plain.getBoolean("chip_poc", true)
        set(v) = plain.edit().putBoolean("chip_poc", v).apply()
    var chipSess: Boolean
        get() = plain.getBoolean("chip_sess", true)
        set(v) = plain.edit().putBoolean("chip_sess", v).apply()
    var chipKz: Boolean
        get() = plain.getBoolean("chip_kz", true)
        set(v) = plain.edit().putBoolean("chip_kz", v).apply()
    var indBarOpen: Boolean
        get() = plain.getBoolean("ind_bar_open", true)
        set(v) = plain.edit().putBoolean("ind_bar_open", v).apply()

    // Trade notifications.
    var notifyFills: Boolean
        get() = plain.getBoolean("notify_fills", true)
        set(v) = plain.edit().putBoolean("notify_fills", v).apply()
    var notifyStops: Boolean
        get() = plain.getBoolean("notify_stops", true)
        set(v) = plain.edit().putBoolean("notify_stops", v).apply()
    var notifyBreach: Boolean
        get() = plain.getBoolean("notify_breach", true)
        set(v) = plain.edit().putBoolean("notify_breach", v).apply()
    var notifyMargin: Boolean
        get() = plain.getBoolean("notify_margin", true)
        set(v) = plain.edit().putBoolean("notify_margin", v).apply()
    var marginAlertPct: Int
        get() = plain.getInt("margin_alert_pct", 90)
        set(v) = plain.edit().putInt("margin_alert_pct", v).apply()
    var notifyPnl: Boolean
        get() = plain.getBoolean("notify_pnl", false)
        set(v) = plain.edit().putBoolean("notify_pnl", v).apply()
    var pnlStepUsd: Int
        get() = plain.getInt("pnl_step_usd", 100)
        set(v) = plain.edit().putInt("pnl_step_usd", v).apply()
    var pnlStepPct: Float
        get() = plain.getFloat("pnl_step_pct", 1f)
        set(v) = plain.edit().putFloat("pnl_step_pct", v).apply()
    /** PnL step as % of account equity (0 = off). */
    var pnlStepEq: Float
        get() = plain.getFloat("pnl_step_eq", 0f)
        set(v) = plain.edit().putFloat("pnl_step_eq", v).apply()
    /** PnL step as % of the binding loss allowance, daily or max DD (0 = off). */
    var pnlStepRisk: Float
        get() = plain.getFloat("pnl_step_risk", 0f)
        set(v) = plain.edit().putFloat("pnl_step_risk", v).apply()
    /** "both", "loss" or "profit". */
    var pnlSide: String
        get() = plain.getString("pnl_side", "both") ?: "both"
        set(v) = plain.edit().putString("pnl_side", v).apply()
    /** Count PnL after fees and swap instead of price PnL. */
    var pnlNet: Boolean
        get() = plain.getBoolean("pnl_net", false)
        set(v) = plain.edit().putBoolean("pnl_net", v).apply()
    var pnlPreset: String
        get() = plain.getString("pnl_preset", "custom") ?: "custom"
        set(v) = plain.edit().putString("pnl_preset", v).apply()

    /** Notification rules every account uses unless it has its own. The first read carries the old single settings over. */
    var notifyDefaults: NotifyRules
        get() = plain.getString("notify_rules", null)?.let { runCatching { notifyJson.decodeFromString(NotifyRules.serializer(), it) }.getOrNull() }
            ?: NotifyRules(
                fills = notifyFills, stops = notifyStops, breach = notifyBreach,
                room = alertsEnabled, roomUsd = alertRoomUsd, roomPct = alertRoomPct,
                margin = notifyMargin, marginPct = marginAlertPct,
                pnl = notifyPnl, pnlUsd = if (plain.contains("pnl_step_usd")) pnlStepUsd else 0,
                pnlPct = if (plain.contains("pnl_step_pct")) pnlStepPct else 0f,
                pnlEq = if (plain.contains("pnl_step_eq")) pnlStepEq else 1f,
                pnlRisk = if (plain.contains("pnl_step_risk")) pnlStepRisk else 25f,
                pnlSide = pnlSide, pnlNet = pnlNet,
                pnlPreset = if (plain.contains("pnl_preset")) pnlPreset else "Calm",
            )
        set(v) = plain.edit().putString("notify_rules", notifyJson.encodeToString(NotifyRules.serializer(), v)).apply()

    /** An account's own rules, or null when it follows the defaults. */
    fun notifyOverride(accountId: String): NotifyRules? =
        plain.getString("notify_rules_$accountId", null)?.let { runCatching { notifyJson.decodeFromString(NotifyRules.serializer(), it) }.getOrNull() }

    fun setNotifyOverride(accountId: String, v: NotifyRules?) = plain.edit().apply {
        if (v == null) remove("notify_rules_$accountId") else putString("notify_rules_$accountId", notifyJson.encodeToString(NotifyRules.serializer(), v))
    }.apply()

    fun notifyFor(accountId: String): NotifyRules = notifyOverride(accountId) ?: notifyDefaults

    var pickerSort: String
        get() = plain.getString("picker_sort", "24h") ?: "24h"
        set(v) = plain.edit().putString("picker_sort", v).apply()

    var marketsAnalysis: Boolean
        get() = plain.getBoolean("markets_analysis", false)
        set(v) = plain.edit().putBoolean("markets_analysis", v).apply()
    var corrSet: String
        get() = plain.getString("corr_set", "POS") ?: "POS"
        set(v) = plain.edit().putString("corr_set", v).apply()
    var corrWindow: String
        get() = plain.getString("corr_window", "H1") ?: "H1"
        set(v) = plain.edit().putString("corr_window", v).apply()

    /** Price decimals for limit prices in one market (fewer than its tick allows); null = the tick. */
    /** How new TP and SL exits execute: "market" (trigger, then market) or "limit" (resting reduce-only limit). */
    var tpExecution: String
        get() = plain.getString("tp_exec", "market") ?: "market"
        set(v) = plain.edit().putString("tp_exec", v).apply()
    var slExecution: String
        get() = plain.getString("sl_exec", "market") ?: "market"
        set(v) = plain.edit().putString("sl_exec", v).apply()

    /**
     * Breakeven on a losing position: a resting reduce-only limit at entry (a sell for a long, a buy
     * for a short) instead of being unavailable. In profit, Breakeven is always a stop at entry.
     */
    var breakevenLimit: Boolean
        get() = plain.getBoolean("breakeven_limit", false)
        set(v) = plain.edit().putBoolean("breakeven_limit", v).apply()

    fun priceDecimals(marketId: String): Int? = plain.getInt("dec_$marketId", -1).takeIf { it >= 0 }
    fun setPriceDecimals(marketId: String, v: Int?) = plain.edit().apply { if (v == null) remove("dec_$marketId") else putInt("dec_$marketId", v) }.apply()

    /** Chart layers turned off: pnl (position box), exits (TP/SL), floors (DLL/DD), target, orders, fills. */
    var chartHidden: Set<String>
        get() = plain.getString("chart_hidden", "")!!.split(',').filter { it.isNotBlank() }.toSet()
        set(v) = plain.edit().putString("chart_hidden", v.joinToString(",")).apply()

    /** Trade view account card unfolded (rule lines shown). */
    var accountOpen: Boolean
        get() = plain.getBoolean("account_open", false)
        set(v) = plain.edit().putBoolean("account_open", v).apply()

    /** Analysis view: correlation or special trades. */
    var analysisView: String
        get() = plain.getString("analysis_view", "CORR") ?: "CORR"
        set(v) = plain.edit().putString("analysis_view", v).apply()

    /** The OI tab's market (symbol), venue and bar length. Binance on its own unless picked otherwise. */
    var oiSymbol: String?
        get() = plain.getString("oi_symbol", null)
        set(v) = plain.edit().putString("oi_symbol", v).apply()
    var oiVenue: String
        get() = plain.getString("oi_venue", "BINANCE") ?: "BINANCE"
        set(v) = plain.edit().putString("oi_venue", v).apply()
    var oiTf: String
        get() = plain.getString("oi_tf", "H1") ?: "H1"
        set(v) = plain.edit().putString("oi_tf", v).apply()
    var oiShowVol: Boolean
        get() = plain.getBoolean("oi_show_vol", true)
        set(v) = plain.edit().putBoolean("oi_show_vol", v).apply()
    /** Calendar: lowest impact listed (3 high, 2 medium, 0 all) and "restricted releases only". */
    var calImpact: Int
        get() = plain.getInt("cal_impact", 2)
        set(v) = plain.edit().putInt("cal_impact", v).apply()
    var calRestricted: Boolean
        get() = plain.getBoolean("cal_restricted", false)
        set(v) = plain.edit().putBoolean("cal_restricted", v).apply()
    var pairScan: String
        get() = plain.getString("pair_scan", "T20") ?: "T20"
        set(v) = plain.edit().putString("pair_scan", v).apply()
    var pairWindow: String
        get() = plain.getString("pair_window", "H4") ?: "H4"
        set(v) = plain.edit().putString("pair_window", v).apply()

    var fillsAllMarkets: Boolean
        get() = plain.getBoolean("fills_all_markets", true)
        set(v) = plain.edit().putBoolean("fills_all_markets", v).apply()

    var theme: String
        get() = plain.getString("theme", "STANDARD") ?: "STANDARD"
        set(v) = plain.edit().putString("theme", v).apply()

    /** Back to default settings. The API key lives in the encrypted store and is kept. */
    fun resetUi() {
        // Keep what you trade on: account, selection, market and per-market leverage.
        val keep = setOf("trade_account", "selected_accounts", "last_market", "watchlists")
        val e = plain.edit()
        // Nicknames are names, not settings: they stay.
        plain.all.keys.filter { it !in keep && !it.startsWith("lev_") && !it.startsWith("nick_") }.forEach { e.remove(it) }
        e.commit()
    }

    /** Extra markets added to every correlation preset. */
    /** Multi-chart slots, as market ids; blank slots fall back to the defaults. */
    var multiCharts: List<String>
        get() = plain.getString("multi_charts", "")!!.split(',')
        set(v) = plain.edit().putString("multi_charts", v.joinToString(",")).apply()
    var multiInterval: String
        get() = plain.getString("multi_interval", "15m") ?: "15m"
        set(v) = plain.edit().putString("multi_interval", v).apply()

    var corrExtra: List<String>
        get() = plain.getString("corr_extra", "")!!.split(',').filter { it.isNotBlank() }
        set(v) = plain.edit().putString("corr_extra", v.joinToString(",")).apply()

    var showPosLines: Boolean
        get() = plain.getBoolean("show_pos_lines", true)
        set(v) = plain.edit().putBoolean("show_pos_lines", v).apply()
    var chipPos: Boolean
        get() = plain.getBoolean("chip_pos", true)
        set(v) = plain.edit().putBoolean("chip_pos", v).apply()

    /** Last fill id the account stream processed, per account: a reconnect catches up fills missed since. */
    var lastFillIds: Map<String, String>
        get() = plain.getString("last_fill_ids", null)?.let { s ->
            runCatching {
                (restJson.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject).mapNotNull { (k, v) ->
                    (v as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { k to it }
                }.toMap()
            }.getOrNull()
        } ?: emptyMap()
        set(v) = plain.edit().putString("last_fill_ids",
            kotlinx.serialization.json.JsonObject(v.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }).toString()).apply()
}

/** What a confirm guards: an order-like action, or a full close (see [Prefs.needsConfirm]). */
enum class Confirm { Order, Full }
