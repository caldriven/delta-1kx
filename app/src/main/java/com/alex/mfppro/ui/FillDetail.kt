package com.alex.mfppro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alex.mfppro.data.Fill
import com.alex.mfppro.data.FillDetails
import com.alex.mfppro.data.OSLO
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.fillDetails
import com.alex.mfppro.data.fullStamp
import com.alex.mfppro.data.isIdField
import com.alex.mfppro.data.timeField

/**
 * Everything MFP knows about one fill and the order behind it (see [fillDetails]): ids and any hash
 * first, then every fill and order field, times to the millisecond in Oslo time with UTC and the raw
 * value under it. Tap a value to copy it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FillDetailSheet(repo: Repo, fill: Fill, onOpenChart: (() -> Unit)?, onDismiss: () -> Unit) {
    var d by remember(fill.id) { mutableStateOf<FillDetails?>(null) }
    LaunchedEffect(fill.id) { d = repo.fillDetails(fill) }
    val clip = LocalClipboardManager.current
    var copied by remember { mutableStateOf<String?>(null) }
    fun copy(label: String, v: String) { clip.setText(AnnotatedString(v)); copied = label }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = C.panel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            val buy = fill.side == "buy"
            Row(verticalAlignment = Alignment.CenterVertically) {
                CoinLogo(fill.symbol, fill.provider, 20.dp)
                Spacer(Modifier.width(8.dp))
                Text(fill.symbol, color = C.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Tag((if (buy) "▲ Buy" else "▼ Sell") + (if (fill.reduceOnly) " · reduce" else ""), if (buy) C.up else C.down)
                Spacer(Modifier.weight(1f))
                VenueTag(fill.provider, 16.dp)
            }
            Text(
                "${plainSize(fill.size)} @ ${fmtPrice(fill.fillPrice)} · ${fmtUsd(fill.notional)}" +
                    (if (fill.realizedPnl != 0.0) " · PnL ${fmtUsd(fill.realizedPnl, true)} · net ${fmtUsd(fill.realizedPnl - fill.fee, true)}" else "") +
                    " · fee ${fmtUsd(fill.fee)}",
                style = num.copy(fontSize = 12.sp, color = C.text), modifier = Modifier.padding(top = 6.dp),
            )
            Text(fullStamp(fill.settledAt ?: fill.requestedAt, OSLO, "Oslo"), style = num.copy(fontSize = 11.sp, color = C.muted), modifier = Modifier.padding(top = 2.dp))
            if (onOpenChart != null) Text("Open chart →", color = C.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 6.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = onOpenChart).padding(vertical = 4.dp))

            val det = d
            if (det == null) {
                Text("Loading full details…", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp))
            } else {
                if (det.ids.isNotEmpty()) Section("IDs and hashes") { det.ids.forEach { (k, v) -> Field(k, v, mono = true) { copy(k, v) } } }
                Section("Fill") { det.fillRows.filterNot { isIdField(it.first) }.forEach { (k, v) -> Field(k, v) { copy(k, v) } } }
                if (det.orderRows.isNotEmpty()) Section("Order") { det.orderRows.filterNot { isIdField(it.first) }.forEach { (k, v) -> Field(k, v) { copy(k, v) } } }
                if (det.note.isNotEmpty()) Text(det.note, color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp))
                Text("Copy all as JSON", color = C.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 8.dp).clip(RoundedCornerShape(6.dp)).clickable { copy("all", det.json) }.padding(vertical = 4.dp))
            }
            Text(copied?.let { "Copied $it" } ?: "Tap a value to copy it. Times: Oslo, with UTC and the raw value underneath.",
                color = if (copied != null) C.accent else C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp))
        }
    }
}

@Composable
private fun Section(title: String, body: @Composable () -> Unit) {
    Text(title.uppercase(), color = C.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.bg).padding(horizontal = 10.dp, vertical = 4.dp)) { body() }
}

/** Name on the left, value on the right; a time also shows UTC and the raw value. */
@Composable
private fun Field(key: String, value: String, mono: Boolean = false, onCopy: () -> Unit) {
    val time = timeField(key, value, OSLO)
    Row(Modifier.fillMaxWidth().clickable(onClick = onCopy).padding(vertical = 5.dp), verticalAlignment = Alignment.Top) {
        Text(key, color = C.muted, fontSize = 11.sp, modifier = Modifier.width(130.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text(time?.first ?: value, style = num.copy(fontSize = if (mono) 11.sp else 12.sp, color = C.text))
            if (time != null) Text(time.second, style = num.copy(fontSize = 10.sp, color = C.muted))
        }
    }
}

/** Size without knowing the market: up to 8 decimals, trailing zeros dropped. */
private fun plainSize(v: Double) = java.math.BigDecimal.valueOf(v).setScale(8, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
