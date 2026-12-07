package com.alex.mfppro.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

@OptIn(ExperimentalSerializationApi::class)
val restJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

@Serializable
data class DataList<T>(val data: List<T>)

@Serializable
data class DataOne<T>(val data: T)

@Serializable
data class Account(
    val id: String,
    val accountNumber: String = "",
    val name: String = "",
    val stage: String = "",
    val status: String = "",
    val startingBalance: Double = 0.0,
    val balance: Double = 0.0,
    val risk: AccountRisk? = null,
)

@Serializable
data class AccountRisk(
    val equity: Double? = null,
    val unrealizedPnl: Double? = null,
    val marginUsed: Double = 0.0,
    val availableBalance: Double = 0.0,
    val dailyLossFloor: Double? = null,
    val maxDrawdownFloor: Double? = null,
    val remainingProfitEquity: Double? = null,
    val requirements: Requirements? = null,
)

@Serializable
data class Requirements(
    val dailyLossPct: Double? = null,
    val maxDrawdownPct: Double? = null,
    val profitTargetPct: Double? = null,
)

/** Rule percentages may arrive as 5 or 0.05; normalise to a fraction. */
fun pctToFraction(p: Double?) = p?.let { if (it > 1) it / 100 else it }

@Serializable
data class Position(
    val id: String,
    val accountId: String = "",
    val marketId: String = "",
    val provider: String = "",
    val symbol: String = "",
    val coin: String = "",
    val side: String = "long",
    val size: Double = 0.0,
    val entryPrice: Double = 0.0,
    val leverage: Double = 1.0,
    val marginMode: String = "cross",
    val liquidationPrice: Double? = null,
    val openedAt: Double = 0.0,
    // Running totals on the open position: PnL already banked by partial closes, fees paid, funding (swap) received (+) or paid (-).
    val realizedPnl: Double = 0.0,
    val fees: Double = 0.0,
    val funding: Double = 0.0,
) {
    val isLong get() = side == "long"

    /** Whole-trade result at [mark]: open PnL plus banked PnL, after fees and swap. */
    fun netAt(mark: Double) = pnlAt(mark) + realizedPnl - fees + funding

    /** Mark where [netAt] turns zero. */
    val breakeven get() = (entryPrice + (fees - funding - realizedPnl) / size.coerceAtLeast(1e-12) * (if (isLong) 1 else -1)).takeIf { it > 0 }

    /** Positions may carry a differently formatted market_id; venue + coin is the reliable match. */
    fun inMarket(m: Market) = marketId == m.marketId || (provider == m.provider && coin == m.coin)
    val feedKey get() = feedKey(provider, coin)

    fun pnlAt(mark: Double) = (mark - entryPrice) * size * (if (isLong) 1 else -1)
    fun marginAt() = entryPrice * size / leverage.coerceAtLeast(1.0)
}

@Serializable
data class Order(
    val id: String,
    val clientOrderId: String? = null,
    val accountId: String = "",
    val marketId: String = "",
    val symbol: String = "",
    val type: String = "",
    val mode: String? = null,
    val side: String = "",
    val size: Double = 0.0,
    val triggerPrice: Double? = null,
    val limitPrice: Double? = null,
    val chaseOffset: Double? = null,
    val chaseCapPrice: Double? = null,
    val reduceOnly: Boolean = false,
    val status: String = "",
    val bracketRole: String? = null,
    val leverage: Double? = null,
    val timeInForce: String? = null,
    /** On a filled order, the price [size] executed at. */
    val fillPrice: Double? = null,
    /** Quantity filled by earlier fragments only: 0 on an order that filled in one go (then [size] is what executed). */
    val filledSize: Double? = null,
    val cancelReason: String? = null,
    val rejectReason: String? = null,
    /** When a stop-limit's trigger fired and its limit went to the book (ISO time or epoch number, as MFP sends it). */
    val stopTriggeredAt: kotlinx.serialization.json.JsonElement? = null,
    val triggeredAt: kotlinx.serialization.json.JsonElement? = null,
    /** Bracket links: the entry this exit belongs to, and an entry's TP and SL children. */
    val parentOrderId: String? = null,
    val takeProfitOrderId: String? = null,
    val stopLossOrderId: String? = null,
    /** Set by Repo.exitsOf when this resting limit covers the whole position: it is the position's TP. */
    @kotlinx.serialization.Transient val restingTp: Boolean = false,
) {
    /** When MFP armed this stop (its trigger fired, the limit now works), epoch ms; null while it still waits. */
    val armedAt: Long?
        get() = listOfNotNull(stopTriggeredAt, triggeredAt).firstNotNullOfOrNull { e ->
            val c = (e as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
                ?: return@firstNotNullOfOrNull null
            c.toDoubleOrNull()?.let { if (it < 1e11) (it * 1000).toLong() else it.toLong() }
                ?: runCatching { java.time.Instant.parse(c).toEpochMilli() }.getOrNull()
        }

    /**
     * A plain reduce-only limit resting on the book (no trigger, not a chase). Repo.exitsOf treats a
     * full-size one as the position's take profit; it lives outside MFP's TP/SL batch.
     */
    val isRestingExit get() = reduceOnly && bracketRole == null && type == "limit" && (mode == null || mode == "limit") && chaseOffset == null

    /** Protective exit group for TP/SL batches, or null for an ordinary order. */
    val exitGroup: String?
        get() = when {
            bracketRole == "take_profit" -> "tp"
            bracketRole == "stop_loss" -> "sl"
            !reduceOnly -> null
            type.startsWith("take") -> "tp"
            type.startsWith("stop") -> "sl"
            restingTp -> "tp"
            else -> null
        }
    /** "market" (trigger, then market), "limit" (trigger, then limit) or "rest" (resting limit, no trigger). */
    val exitExecution get() = if (isRestingExit) "rest" else if (type.endsWith("_limit")) "limit" else "market"
    /**
     * The exit's own price. A limit TP/SL rests at its limit; MFP arms it with a trigger a little
     * before that, which is not the price you set.
     */
    val exitPrice get() = if (exitExecution == "limit") limitPrice ?: triggerPrice else triggerPrice ?: limitPrice
}

@Serializable
data class Market(
    val marketId: String,
    val provider: String,
    val symbol: String,
    val coin: String,
    val sizeDecimals: Int = 0,
    val maxLeverage: Double = 1.0,
    val tickSize: Double = 0.0,
    val minSize: Double = 0.0,
    val minNotional: Double = 0.0,
    val category: String? = null,
    val tradingEnabled: Boolean = true,
) {
    val feedKey get() = feedKey(provider, coin)
}

fun feedKey(provider: String, coin: String) = "$provider|$coin"

// Market stream values (parsed by hand from the public socket).
data class Level(val px: Double, val sz: Double)
data class Book(val bids: List<Level>, val asks: List<Level>, val time: Long)
data class Trade(val id: String, val buy: Boolean, val price: Double, val size: Double, val time: Long)
data class Candle(val openTime: Long, val o: Double, val h: Double, val l: Double, val c: Double, val v: Double)
data class Stats(
    val markPx: Double? = null,
    val change24hPct: Double? = null,
    val fundingRate: Double? = null,
    val fundingIntervalHours: Double? = null,
    val nextFundingTime: Long? = null,
    val openInterestUsd: Double? = null,
    val dayNtlVlm: Double? = null,
    /** Funding per hour, whatever the venue's interval (decimal, 0.0001 = 0.01%). */
    val fundingHourly: Double? = null,
    /** The venue's last settled funding, when MFP publishes it. */
    val fundingSnapshot: FundingSnapshot? = null,
) {
    data class FundingSnapshot(
        val fundingRate: Double? = null,
        val fundingPrice: Double? = null,
        val fundingIntervalHours: Double? = null,
        val nextFundingTime: Long? = null,
        val observedAt: Long? = null,
        /** "mark", "index", "oracle"…: which price the rate was set against. */
        val fundingPriceKind: String? = null,
    )
}
data class OiPoint(val time: Long, val oi: Double)

/** One execution from GET /v1/fills; realized PnL is non-zero on fills that reduced or closed a position. */
@Serializable
data class Fill(
    val id: String,
    val accountId: String = "",
    val marketId: String = "",
    val type: String = "",
    val reduceOnly: Boolean = false,
    val liquidityRole: String? = null,
    val settledAt: Long? = null,
    val provider: String = "",
    val symbol: String = "",
    val side: String = "",
    val size: Double = 0.0,
    val fillPrice: Double = 0.0,
    val notional: Double = 0.0,
    val fee: Double = 0.0,
    val realizedPnl: Double = 0.0,
    val requestedAt: Long = 0,
)

@Serializable
data class FillPage(val data: List<Fill> = emptyList(), val hasMore: Boolean = false, val nextCursor: String? = null)

/** Exposure caps from GET /v1/accounts/{id}/trading-policy (advisory). */
@Serializable
data class PolicyLimits(
    val maxPositionValueUsd: Double? = null, val maxOpenPositions: Double? = null,
    /** Shortest gap MFP allows between two orders on the account, if any. */
    val orderCooldownMs: Double? = null,
)

/** The slippage tolerance MFP accepts on market orders, in basis points. */
@Serializable
data class SlippageBounds(val min: Double? = null, val max: Double? = null)

@Serializable
data class PolicyRule(val id: String = "")

@Serializable
data class PolicyCompetition(val openingExposureRestricted: Boolean = false)

@Serializable
data class TradingPolicy(
    val limits: PolicyLimits? = null,
    val maximumTotalNotionalUsd: Double? = null,
    val slippageToleranceBps: SlippageBounds? = null,
    val accountRules: List<PolicyRule> = emptyList(),
    /** Present only on competition accounts. */
    val competition: PolicyCompetition? = null,
)

/** A closed position from GET /v1/positions?status=closed: one whole trade with its fees and funding. */
@Serializable
data class ClosedPosition(
    val id: String,
    val accountId: String = "",
    val marketId: String = "",
    val provider: String = "",
    val symbol: String = "",
    val side: String = "",
    val size: Double = 0.0,
    val entryPrice: Double = 0.0,
    val exitPrice: Double? = null,
    val leverage: Double = 1.0,
    val openedAt: Long = 0,
    val closedAt: Long? = null,
    val realizedPnl: Double = 0.0,
    val realizedMarginBasis: Double? = null,
    val fees: Double = 0.0,
    val funding: Double = 0.0,
    val closeReason: String? = null,
) {
    val isLong get() = side == "long"
}

@Serializable
data class ClosedPage(val data: List<ClosedPosition> = emptyList(), val hasMore: Boolean = false, val nextCursor: String? = null)
