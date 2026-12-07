package com.alex.mfppro.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import com.alex.mfppro.data.Fill
import com.alex.mfppro.data.FillDetails
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.fillDetails
import com.alex.mfppro.data.fullStamp
import com.alex.mfppro.data.isIdField
import com.alex.mfppro.data.timeField
import com.alex.mfppro.ui.fmtPrice
import com.alex.mfppro.ui.fmtSize
import com.alex.mfppro.ui.fmtUsd
import com.alex.mfppro.ui.ticker
import java.time.ZoneId

/**
 * A fill's full details in its own window, like the phone's sheet: ids and any hash first, then every
 * fill and order field MFP sends, times to the millisecond in this PC's time zone with UTC and the raw
 * value. Click a value to copy it.
 */
@Composable
fun FillDetailDialog(repo: Repo, fill: Fill, onClose: () -> Unit) {
    var d by remember(fill.id) { mutableStateOf<FillDetails?>(null) }
    LaunchedEffect(fill.id) { d = repo.fillDetails(fill) }
    val clip = LocalClipboardManager.current
    var copied by remember { mutableStateOf<String?>(null) }
    fun copy(label: String, v: String) { clip.setText(AnnotatedString(v)); copied = label }
    val zone = ZoneId.systemDefault()
    val m = repo.market(fill.marketId)
    val buy = fill.side == "buy"

    DialogWindow(
        onCloseRequest = onClose,
        state = rememberDialogState(size = DpSize(640.dp, 760.dp)),
        title = "Fill · ${ticker(fill.symbol, fill.provider)} ${fill.side.uppercase()}",
    ) {
        DesktopTheme {
            Column(Modifier.fillMaxSize().background(D.panel).padding(20.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ticker(fill.symbol, fill.provider), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = D.text)
                    Text("   " + (if (buy) "▲ BUY" else "▼ SELL") + (if (fill.reduceOnly) " · reduce" else ""),
                        fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (buy) D.up else D.down)
                }
                Text(
                    "${fmtSize(fill.size)} @ ${fmtPrice(fill.fillPrice, m)} · ${fmtUsd(fill.notional)}" +
                        (if (fill.realizedPnl != 0.0) " · PnL ${fmtUsd(fill.realizedPnl, signed = true)} · net ${fmtUsd(fill.realizedPnl - fill.fee, signed = true)}" else "") +
                        " · fee ${fmtUsd(fill.fee)}",
                    style = num, modifier = Modifier.padding(top = 6.dp),
                )
                Text(fullStamp(fill.settledAt ?: fill.requestedAt, zone, zone.id), style = label, modifier = Modifier.padding(top = 2.dp))

                val det = d
                if (det == null) Text("Loading full details…", style = label, modifier = Modifier.padding(top = 14.dp))
                else {
                    if (det.ids.isNotEmpty()) Block("IDs and hashes") { det.ids.forEach { (k, v) -> Line(k, v, zone) { copy(k, v) } } }
                    Block("Fill") { det.fillRows.filterNot { isIdField(it.first) }.forEach { (k, v) -> Line(k, v, zone) { copy(k, v) } } }
                    if (det.orderRows.isNotEmpty()) Block("Order") { det.orderRows.filterNot { isIdField(it.first) }.forEach { (k, v) -> Line(k, v, zone) { copy(k, v) } } }
                    if (det.note.isNotEmpty()) Text(det.note, style = label, modifier = Modifier.padding(top = 10.dp))
                    Text("Copy all as JSON", color = D.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 10.dp).clip(RoundedCornerShape(6.dp)).pointerHoverIcon(PointerIcon.Hand)
                            .clickable { copy("all", det.json) }.padding(vertical = 4.dp))
                }
                Text(copied?.let { "Copied $it" } ?: "Click a value to copy it. Times: ${zone.id}, with UTC and the raw value underneath.",
                    color = if (copied != null) D.accent else D.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
            }
        }
    }
}

@Composable
private fun Block(title: String, body: @Composable () -> Unit) {
    Text(title.uppercase(), color = D.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(D.bg).padding(horizontal = 12.dp, vertical = 4.dp)) { body() }
}

@Composable
private fun Line(key: String, value: String, zone: ZoneId, onCopy: () -> Unit) {
    val time = timeField(key, value, zone)
    Row(Modifier.fillMaxWidth().pointerHoverIcon(PointerIcon.Hand).clickable(onClick = onCopy).padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Text(key, color = D.muted, fontSize = 12.sp, modifier = Modifier.width(200.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text(time?.first ?: value, style = num)
            if (time != null) Text(time.second, style = label)
        }
    }
}
