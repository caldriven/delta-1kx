package com.alex.mfppro.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alex.mfppro.data.Market
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.WatchList

private val GOLD = Color(0xFFF0B90B)

/**
 * The watchlists, state-backed so every tab, star and editor updates together. Each change is
 * saved and pushed to the home-screen widgets.
 */
object Lists {
    var all by mutableStateOf<List<WatchList>>(emptyList())
        private set
    private var loaded = false

    fun of(repo: Repo): List<WatchList> {
        if (!loaded) { all = repo.prefs.watchlists; loaded = true }
        return all
    }

    fun ids(repo: Repo, listId: String) = of(repo).firstOrNull { it.id == listId }?.ids.orEmpty()

    /** Tab label: Favourites carries the star. */
    fun label(l: WatchList) = if (l.id == WatchList.FAV) "★ Favourites" else l.name

    private fun set(ctx: Context, repo: Repo, v: List<WatchList>) {
        all = v
        repo.prefs.watchlists = v
        com.alex.mfppro.widget.Widgets.refresh(ctx, null)
    }

    private fun edit(ctx: Context, repo: Repo, listId: String, f: (List<String>) -> List<String>) =
        set(ctx, repo, of(repo).map { if (it.id == listId) it.copy(ids = f(it.ids)) else it })

    private fun <T> List<T>.shifted(i: Int, by: Int): List<T> {
        val j = i + by
        if (i < 0 || j !in indices) return this
        return toMutableList().apply { add(j, removeAt(i)) }
    }

    fun toggle(ctx: Context, repo: Repo, listId: String, marketId: String) =
        edit(ctx, repo, listId) { if (marketId in it) it - marketId else it + marketId }

    /** Moves a market one place up ([by] = -1) or down (+1) inside its list. */
    fun move(ctx: Context, repo: Repo, listId: String, marketId: String, by: Int) =
        edit(ctx, repo, listId) { it.shifted(it.indexOf(marketId), by) }

    /** Moves a whole list one place: the order of the tabs in Markets. */
    fun moveList(ctx: Context, repo: Repo, listId: String, by: Int) =
        set(ctx, repo, of(repo).let { l -> l.shifted(l.indexOfFirst { it.id == listId }, by) })

    fun create(ctx: Context, repo: Repo, name: String): String {
        val id = "l" + System.currentTimeMillis().toString(36)
        set(ctx, repo, of(repo) + WatchList(id, name.trim().take(24), emptyList()))
        return id
    }

    fun rename(ctx: Context, repo: Repo, listId: String, name: String) {
        if (listId == WatchList.FAV || name.isBlank()) return
        set(ctx, repo, of(repo).map { if (it.id == listId) it.copy(name = name.trim().take(24)) else it })
    }

    /** Favourites can't be deleted: the star needs it. */
    fun delete(ctx: Context, repo: Repo, listId: String) {
        if (listId == WatchList.FAV) return
        if (repo.prefs.widgetListId == listId) repo.prefs.widgetListId = WatchList.FAV
        set(ctx, repo, of(repo).filter { it.id != listId })
    }
}

/** The Favourites list, as the star, the Trade strip and the picker use it. */
object Favs {
    fun of(repo: Repo) = Lists.ids(repo, WatchList.FAV)
    fun toggle(ctx: Context, repo: Repo, marketId: String) = Lists.toggle(ctx, repo, WatchList.FAV, marketId)
}

/** The star beside a market: gold when it is in Favourites. Tapping it adds or removes it without opening the market. */
@Composable
fun FavStar(repo: Repo, marketId: String, size: Dp = 18.dp) {
    val ctx = LocalContext.current
    val on = marketId in Favs.of(repo)
    Icon(
        if (on) Icons.Filled.Star else Icons.Filled.StarBorder,
        if (on) "Remove from favourites" else "Add to favourites",
        tint = if (on) GOLD else C.muted.copy(alpha = 0.6f),
        modifier = Modifier.clip(CircleShape).clickable { Favs.toggle(ctx, repo, marketId) }.padding(4.dp).size(size),
    )
}

/** Which lists a market is in: tick to add or remove, or start a new list with it. Opened by a long press on a market. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToListSheet(repo: Repo, market: Market, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = C.panel) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Text("Add ${market.symbol} to…", color = C.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            for (l in Lists.of(repo)) {
                val on = market.marketId in l.ids
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { Lists.toggle(ctx, repo, l.id, market.marketId) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (on) Icons.Filled.Check else Icons.Filled.Add, null, tint = if (on) C.accent else C.muted, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(Lists.label(l), color = C.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("${l.ids.size}", color = C.muted, fontSize = 12.sp)
                }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                AppInput("", name, { name = it }, Modifier.weight(1f), placeholder = "New list, e.g. Majors")
                Spacer(Modifier.width(8.dp))
                Seg("Create", false, C.accent, enabled = name.isNotBlank()) {
                    val id = Lists.create(ctx, repo, name)
                    Lists.toggle(ctx, repo, id, market.marketId)
                    name = ""
                }
            }
        }
    }
}

/**
 * Every list in tab order: move lists up and down (that reorders the tabs in Markets), rename or
 * delete them, open one to reorder or remove its markets, and make new ones.
 */
@Composable
fun WatchlistsEditor(repo: Repo, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val lists = Lists.of(repo)
    var open by remember { mutableStateOf<String?>(lists.firstOrNull()?.id) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<WatchList?>(null) }
    var newName by remember { mutableStateOf("") }

    @Composable
    fun Btn(icon: ImageVector, what: String, enabled: Boolean = true, tint: Color = C.text, onClick: () -> Unit) = Icon(
        icon, what, tint = if (enabled) tint else C.muted.copy(alpha = 0.3f),
        modifier = Modifier.clip(CircleShape).clickable(enabled = enabled, onClick = onClick).padding(6.dp).size(20.dp),
    )

    Column(modifier) {
        lists.forEachIndexed { li, l ->
            val expanded = open == l.id
            Column(
                Modifier.padding(vertical = 3.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(if (expanded) C.bg else Color.Transparent).padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (renaming == l.id) {
                        AppInput("", draft, { draft = it }, Modifier.weight(1f).padding(bottom = 4.dp), placeholder = "List name")
                        Btn(Icons.Filled.Check, "Save name", enabled = draft.isNotBlank(), tint = C.accent) { Lists.rename(ctx, repo, l.id, draft); renaming = null }
                        Btn(Icons.Filled.Close, "Cancel") { renaming = null }
                    } else {
                        Row(Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).clickable { open = if (expanded) null else l.id }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(Lists.label(l), color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("  ${l.ids.size}", color = C.muted, fontSize = 12.sp)
                        }
                        Btn(Icons.Filled.KeyboardArrowUp, "Move list up", enabled = li > 0) { Lists.moveList(ctx, repo, l.id, -1) }
                        Btn(Icons.Filled.KeyboardArrowDown, "Move list down", enabled = li < lists.lastIndex) { Lists.moveList(ctx, repo, l.id, 1) }
                        if (l.id != WatchList.FAV) {
                            Btn(Icons.Filled.Edit, "Rename") { draft = l.name; renaming = l.id }
                            Btn(Icons.Filled.DeleteOutline, "Delete list", tint = C.down) { deleting = l }
                        }
                    }
                }
                if (expanded) {
                    if (l.ids.isEmpty()) Text("Empty. Long-press a market in Markets to add it here" +
                        (if (l.id == WatchList.FAV) ", or tap its ☆." else "."), color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
                    l.ids.forEachIndexed { i, id ->
                        val m = repo.market(id)
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", color = C.muted, fontSize = 12.sp, modifier = Modifier.width(22.dp))
                            Text(m?.symbol ?: "Delisted market", color = if (m != null) C.text else C.muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            Btn(Icons.Filled.KeyboardArrowUp, "Move up", enabled = i > 0) { Lists.move(ctx, repo, l.id, id, -1) }
                            Btn(Icons.Filled.KeyboardArrowDown, "Move down", enabled = i < l.ids.lastIndex) { Lists.move(ctx, repo, l.id, id, 1) }
                            Btn(Icons.Filled.Close, "Remove from list", tint = C.muted) { Lists.toggle(ctx, repo, l.id, id) }
                        }
                    }
                }
            }
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.Bottom) {
            AppInput("", newName, { newName = it }, Modifier.weight(1f), placeholder = "New list, e.g. Majors")
            Spacer(Modifier.width(8.dp))
            Seg("Create", false, C.accent, enabled = newName.isNotBlank()) { open = Lists.create(ctx, repo, newName); newName = "" }
        }
    }
    deleting?.let { l ->
        ConfirmDialog("Delete ${l.name}?", "${l.ids.size} market${if (l.ids.size == 1) "" else "s"} in it", C.down,
            note = "Only the list goes: the markets stay in Markets and in any other list.",
            confirm = "Delete", onDismiss = { deleting = null }) {
            Lists.delete(ctx, repo, l.id)
            if (open == l.id) open = null
            deleting = null
        }
    }
}

/** The editor in a sheet, opened from the Markets tabs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchlistsSheet(repo: Repo, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = C.panel) {
        Column(Modifier.padding(horizontal = 14.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState())) {
            Text("Watchlists", color = C.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 2.dp))
            Text("Each list is a tab in Markets, in this order. Long-press any market to add it to a list.",
                color = C.muted, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(bottom = 6.dp))
            WatchlistsEditor(repo)
        }
    }
}
