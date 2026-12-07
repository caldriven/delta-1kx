package com.alex.mfppro.data

import kotlinx.serialization.Serializable

/**
 * MFP's economic calendar (`GET /v1/economic-calendar`): macro releases, U.S. energy inventory
 * reports, events MFP schedules itself, and one stock's earnings when asked for. Times are Unix ms.
 */
@Serializable
data class EconCalendar(
    val generatedAt: Double = 0.0,
    val truncated: Boolean = false,
    val events: List<EconEvent> = emptyList(),
)

@Serializable
data class EconEvent(
    val id: String,
    val source: String = "",
    val title: String = "",
    /** macro_us, macro_eurozone, macro_japan, macro_korea, eia_petroleum, eia_natural_gas, earnings_us, admin; new ones can appear. */
    val scope: String = "",
    /** low, medium or high; null when the source does not rate it (earnings). */
    val impact: String? = null,
    /** The funded-account news restriction applies on the affected markets inside [windowStart, windowEnd). */
    val payoutRestricted: Boolean = false,
    val symbol: String? = null,
    val affectAllAssets: Boolean? = null,
    val affectedCategories: List<String> = emptyList(),
    val affectedSymbols: List<String> = emptyList(),
    val currency: String? = null,
    val scheduledAt: Double? = null,
    val windowStart: Double = 0.0,
    val windowEnd: Double = 0.0,
    /** exact, before_market, after_market or date_only. */
    val precision: String = "exact",
    val actual: String? = null,
    val forecast: String? = null,
    val previous: String? = null,
) {
    /** When it is released: the exact time, else the start of its window. */
    val time: Long get() = (scheduledAt ?: windowStart).toLong()
    val start: Long get() = windowStart.toLong()
    val end: Long get() = windowEnd.toLong()
    val exact: Boolean get() = scheduledAt != null && precision == "exact"

    /** 3 high, 2 medium, 1 low, 0 unrated. */
    val rank: Int get() = when (impact) { "high" -> 3; "medium" -> 2; "low" -> 1; else -> 0 }

    fun restrictedAt(now: Long) = payoutRestricted && now >= start && now < end

    /**
     * For an exact restricted release, all manual trades are blocked from 2 minutes before to the end
     * of the window; before that (from the window start) only opening, adding and reversing are.
     */
    val fullBlockFrom: Long get() = if (exact) maxOf(start, time - 2 * 60_000) else start

    /** Which markets it covers, in a few words. */
    val covers: String get() = when {
        scope == "macro_us" -> "All markets"
        scope == "macro_eurozone" -> "EUR and Eurozone index markets"
        scope == "macro_japan" -> "JPY and Japan index markets"
        scope == "macro_korea" -> "KRW and Korea index markets"
        scope == "eia_petroleum" -> "Oil markets"
        scope == "eia_natural_gas" -> "Natural gas markets"
        scope == "earnings_us" -> symbol ?: "One stock"
        scope == "admin" && affectAllAssets == true -> "All markets"
        scope == "admin" -> (affectedCategories.map { it.replaceFirstChar(Char::uppercase) } + affectedSymbols).joinToString(", ").ifBlank { "Selected markets" }
        else -> scope.replace('_', ' ')
    }

    /**
     * Whether a market with this [symbol] in this asset [cls] is covered. Regional and energy scopes
     * are matched on the symbol alone, so an index MFP counts as "matching" may be missed: a hint for
     * the position list, never a substitute for the rule itself.
     */
    fun affects(symbol: String, cls: String): Boolean {
        val s = symbol.uppercase()
        val c = cls.lowercase()
        return when (scope) {
            "macro_us" -> true
            "macro_eurozone" -> "EUR" in s
            "macro_japan" -> "JPY" in s || "NIKKEI" in s || "JP225" in s
            "macro_korea" -> "KRW" in s || "KOSPI" in s
            "eia_petroleum" -> s in OIL
            "eia_natural_gas" -> s in GAS
            "earnings_us" -> this.symbol.equals(s, true)
            "admin" -> affectAllAssets == true || affectedSymbols.any { it.equals(s, true) } ||
                affectedCategories.any { cat -> cat == c || (cat == "fx" && c == "forex") }
            else -> false
        }
    }

    private companion object {
        val OIL = setOf("CL", "WTI", "USOIL", "BRENTOIL", "BRENT", "UKOIL")
        val GAS = setOf("NG", "NATGAS", "NATURALGAS")
    }
}

/** The calendar as the app holds it: the events, when they were fetched, and the last failure if any. */
data class CalendarState(
    val events: List<EconEvent> = emptyList(),
    val loadedAt: Long = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val truncated: Boolean = false,
)
