package com.whyfi.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

data class TableColumn(val label: String, val width: Dp)

data class TableBadge(val text: String, val color: Color)

/**
 * One pinned-left icon on a row ([DataTableRow.leadingIcons]): an action
 * (clickable — map, kick) or a passive mark (⚠ threat, 👣 co-traveller).
 * Exactly one of [glyph] (emoji/text) and [vector] (drawn, e.g.
 * [MapCardIcon]) is set; [tint] colors a vector mark. [spinner] replaces
 * the glyph with a small progress wheel — the running kick's ⚡ (user,
 * 2026-12-23): still clickable (tap stops), the description keeps the
 * semantics.
 */
data class LeadingIcon(
    val description: String,
    val glyph: String? = null,
    val vector: ImageVector? = null,
    val tint: Color? = null,
    val onClick: (() -> Unit)? = null,
    val spinner: Boolean = false,
    /** Glyph opacity: the dimmed 🔑 of a partial handshake (info, not
     *  clickable-different) renders faded like a dimmed row. */
    val alpha: Float = 1f,
)

data class DataTableRow(
    val key: String,
    val cells: List<String>,
    /** Optional per-cell SORT keys (same size as cells): when present the
     *  header sort orders by these, not the display strings (user
     *  2026-12-31: "Last seen" mixes clock times, dates and '—' — string
     *  sort is wrong). Empty string sorts first ascending. */
    val sortKeys: List<String>? = null,
    /** Cell indices rendered bold (favorites' name cell, user 2026-12-31). */
    val boldCells: Set<Int> = emptySet(),
    val badge: TableBadge? = null,
    /** Rendered faded, for rows describing something no longer present. */
    val dimmed: Boolean = false,
    /** Icons before the first cell, in their own pinned column (user
     * 2026-12-22: "icons in front in a separate column"). */
    val leadingIcons: List<LeadingIcon> = emptyList(),
    /** Set (with [onFavoriteToggle]) only for WiFi rows with a real SSID —
     * see ui/ScanDetailScreen.kt. Null on every other radio kind's rows,
     * which renders no star at all. */
    val isFavorite: Boolean = false,
    val onFavoriteToggle: (() -> Unit)? = null,
    /** Set (with [onRange]) only for WiFi rows that are both favorited and
     * 802.11mc-responder-capable — see ui/ScanDetailScreen.kt. Null on every
     * other row, which renders no range control at all. */
    val onRange: (() -> Unit)? = null,
    /** null = idle (show the 📡 prompt), "…" = ranging in flight, anything
     * else = the last result, shown in place of the prompt until the row is
     * ranged again. */
    val rangeStatus: String? = null,
    /** Optional row action, used to open an observed AP on the mission map. */
    val onClick: (() -> Unit)? = null,
    /** 📍 show this row's device on the Mission map; null renders nothing. */
    val onLocate: (() -> Unit)? = null,
    /** 🧭 hunt this row's device up close; null renders nothing. */
    val onHunt: (() -> Unit)? = null,
    /** ⊘ hide the row (blacklist); see FavoritesRepository.hidden. */
    val isHidden: Boolean = false,
    val onHideToggle: (() -> Unit)? = null,
)

private val BADGE_COLUMN_WIDTH = 62.dp
private val FAVORITE_COLUMN_WIDTH = 36.dp
private val ACTION_COLUMN_WIDTH = 34.dp
private val RANGE_COLUMN_WIDTH = 56.dp
private val LEADING_ICON_WIDTH = 30.dp

/** First number found anywhere in a cell — "Ch 6 (2.4GHz)" -> 6, "-72 dBm"
 * -> -72. Falls back to plain string comparison when either side has no
 * number, so a signal/channel/count column sorts by magnitude instead of
 * lexicographically (where "-90" < "-55" is backwards for dBm). */
private val LEADING_NUMBER = Regex("""-?\d+(\.\d+)?""")

private fun naturalCompare(a: String, b: String): Int {
    val an = LEADING_NUMBER.find(a)?.value?.toDoubleOrNull()
    val bn = LEADING_NUMBER.find(b)?.value?.toDoubleOrNull()
    return if (an != null && bn != null) an.compareTo(bn) else a.compareTo(b, ignoreCase = true)
}

private data class SortState(val columnIndex: Int, val ascending: Boolean)

/**
 * A scrolling table sized for a phone, with a search box and sortable column
 * headers above it.
 *
 * Three things here are load-bearing:
 *
 * 1. **The header and every body row share one [rememberScrollState]**, so
 *    dragging sideways moves them together and a value stays under its
 *    column name. A `horizontalScroll` on some outer container instead would
 *    fight [LazyColumn], which needs to own the vertical axis.
 * 2. **The badge column sits outside the horizontal scroll**, pinned left.
 *    New/gone is the thing worth seeing at a glance, and it would otherwise
 *    scroll off exactly when you're reading the columns that explain it.
 * 3. **Search and sort operate on [rows] as given**, not on some separately
 *    fetched superset — this table only ever shows one scan pass's worth of
 *    rows, so there's nothing to page through, just filter/reorder what's
 *    already here.
 */
@Composable
fun DataTable(
    columns: List<TableColumn>,
    rows: List<DataTableRow>,
    modifier: Modifier = Modifier,
    showBadgeColumn: Boolean = true,
    /** Rows this predicate reports stay at the top even under a header
     *  column sort (Net ops favorites, user 2026-12-31). */
    isPinned: (DataTableRow) -> Boolean = { false },
    /** Off for short lists (cellular) where a search box only takes room. */
    showSearch: Boolean = true,
) {
    val scrollState = rememberScrollState()
    val leadingWidth = if (showBadgeColumn) BADGE_COLUMN_WIDTH else 0.dp
    // Table-level, not per-row: whether *any* row carries a favorite toggle
    // decides if the column exists at all, same reasoning as showBadgeColumn.
    val showFavoriteColumn = rows.any { it.onFavoriteToggle != null }
    val favoriteWidth = if (showFavoriteColumn) FAVORITE_COLUMN_WIDTH else 0.dp
    // Locate and hide sit left of the star, the same order as the USB
    // adapter's device cards (📍 ⊘ ★).
    val showLocateColumn = rows.any { it.onLocate != null }
    val showHuntColumn = rows.any { it.onHunt != null }
    val showHideColumn = rows.any { it.onHideToggle != null }
    val showRangeColumn = rows.any { it.onRange != null }
    val rangeWidth = if (showRangeColumn) RANGE_COLUMN_WIDTH else 0.dp
    // Leading icons (map / kick / alert marks), widest row decides the
    // column, like the other pinned columns.
    val leadingIconCount = rows.maxOfOrNull { it.leadingIcons.size } ?: 0
    val leadingIconsWidth = LEADING_ICON_WIDTH * leadingIconCount

    // rememberSaveable, not remember: rotating the phone shouldn't silently
    // clear a search you were mid-typing.
    var query by rememberSaveable { mutableStateOf("") }
    var sort by remember { mutableStateOf<SortState?>(null) }

    val visibleRows = rows
        .filter { row -> query.isBlank() || row.cells.any { it.contains(query, ignoreCase = true) } }
        .let { filtered ->
            val active = sort ?: return@let filtered
            fun keyOf(r: DataTableRow): String {
                // A column's key wins only when non-empty (the user: "ALL
                // columns are not sortable" — empty keys compared equal and
                // nothing visibly moved); otherwise the display text sorts.
                val k = r.sortKeys?.getOrElse(active.columnIndex) { "" }.orEmpty()
                return if (k.isNotEmpty()) k
                else r.cells.getOrElse(active.columnIndex) { "" }
            }
            val compared = filtered.sortedWith { a, b ->
                val pin = (if (isPinned(b)) 1 else 0) - (if (isPinned(a)) 1 else 0)
                if (pin != 0) pin
                else naturalCompare(keyOf(a), keyOf(b))
            }
            if (active.ascending) compared else compared.asReversed()
        }

    Column(modifier = modifier.fillMaxWidth()) {
        if (showSearch) OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            placeholder = { Text("Search…") },
            singleLine = true,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIconCount > 0) Box(Modifier.width(leadingIconsWidth))
            if (showLocateColumn) Box(Modifier.width(ACTION_COLUMN_WIDTH))
            if (showHuntColumn) Box(Modifier.width(ACTION_COLUMN_WIDTH))
            if (showHideColumn) Box(Modifier.width(ACTION_COLUMN_WIDTH))
            if (showFavoriteColumn) Box(Modifier.width(favoriteWidth))
            if (showRangeColumn) Box(Modifier.width(rangeWidth))
            if (showBadgeColumn) Box(Modifier.width(leadingWidth))
            Row(Modifier.horizontalScroll(scrollState)) {
                columns.forEachIndexed { index, column ->
                    val active = sort?.takeIf { it.columnIndex == index }
                    Text(
                        column.label + (active?.let { if (it.ascending) " ▲" else " ▼" } ?: ""),
                        modifier = Modifier
                            .width(column.width)
                            .clickable {
                                sort = when {
                                    active == null -> SortState(index, ascending = true)
                                    active.ascending -> SortState(index, ascending = false)
                                    else -> null
                                }
                            }
                            .padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider()

        if (visibleRows.isEmpty()) {
            Text(
                "No rows match \"$query\".",
                modifier = Modifier.padding(vertical = 12.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            // Keyed by position as well as identity. LazyColumn throws on a
            // duplicate key, and radio hardware does hand back rows that look
            // identical — neighbour cells with no cell ID are the common case.
            // A crash is a much worse answer than two indistinguishable rows.
            itemsIndexed(visibleRows, key = { index, row -> "$index:${row.key}" }) { _, row ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .then(row.onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier)
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (leadingIconCount > 0) {
                        Row(Modifier.width(leadingIconsWidth), verticalAlignment = Alignment.CenterVertically) {
                            row.leadingIcons.forEach { icon -> LeadingIconButton(icon) }
                        }
                    }
                    if (showLocateColumn) {
                        Box(Modifier.width(ACTION_COLUMN_WIDTH), contentAlignment = Alignment.Center) {
                            row.onLocate?.let { ActionGlyph("📍", "Show on Track map", it) }
                        }
                    }
                    if (showHuntColumn) {
                        Box(Modifier.width(ACTION_COLUMN_WIDTH), contentAlignment = Alignment.Center) {
                            row.onHunt?.let { ActionGlyph("🧭", "Hunt this device", it) }
                        }
                    }
                    if (showHideColumn) {
                        Box(Modifier.width(ACTION_COLUMN_WIDTH), contentAlignment = Alignment.Center) {
                            row.onHideToggle?.let { ActionGlyph(if (row.isHidden) "↩" else "⊘", if (row.isHidden) "Show again" else "Hide", it) }
                        }
                    }
                    if (showFavoriteColumn) {
                        Box(Modifier.width(favoriteWidth), contentAlignment = Alignment.Center) {
                            row.onFavoriteToggle?.let { toggle -> FavoriteStar(row.isFavorite, toggle) }
                        }
                    }
                    if (showRangeColumn) {
                        Box(Modifier.width(rangeWidth), contentAlignment = Alignment.Center) {
                            row.onRange?.let { onRange -> RangeButton(row.rangeStatus, onRange) }
                        }
                    }
                    if (showBadgeColumn) {
                        Box(Modifier.width(leadingWidth).padding(start = 4.dp)) {
                            row.badge?.let { Badge(it) }
                        }
                    }
                    Row(Modifier.horizontalScroll(scrollState)) {
                        row.cells.forEachIndexed { index, cell ->
                            Text(
                                cell,
                                modifier = Modifier
                                    .width(columns.getOrNull(index)?.width ?: 100.dp)
                                    .padding(horizontal = 6.dp),
                                fontWeight = if (index in row.boldCells) FontWeight.Bold else null,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (row.dimmed) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun LeadingIconButton(icon: LeadingIcon) {
    val modifier = Modifier
        .clickable(enabled = icon.onClick != null, onClick = icon.onClick ?: {})
        .padding(4.dp)
        .semantics { contentDescription = icon.description }
    if (icon.spinner) {
        // The running-kick wheel: same slot, same tap target — only the
        // glyph is replaced (see LeadingIcon.spinner).
        CircularProgressIndicator(strokeWidth = 2.dp, modifier = modifier.size(18.dp))
    } else if (icon.vector != null) {
        Image(
            imageVector = icon.vector,
            contentDescription = null,  // on the semantics wrapper
            modifier = modifier.size(20.dp),
            colorFilter = ColorFilter.tint(icon.tint ?: MaterialTheme.colorScheme.onSurfaceVariant),
        )
    } else {
        Text(
            icon.glyph.orEmpty(),
            modifier = modifier.alpha(icon.alpha),
            style = MaterialTheme.typography.titleMedium,
            color = icon.tint ?: MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ActionGlyph(glyph: String, description: String, onClick: () -> Unit) {
    Text(
        glyph,
        modifier = Modifier.clickable(onClick = onClick).padding(4.dp)
            .semantics { contentDescription = description },
        // Same glyph style as whyfi USB's card buttons (📍 ⊘ ★).
        style = MaterialTheme.typography.titleMedium,
    )
}

@Composable
private fun FavoriteStar(isFavorite: Boolean, onToggle: () -> Unit) {
    // Emoji glyph, not an icon-library asset — matches this app's existing
    // no-icon-library convention (see MainActivity's tab icon constants).
    Text(
        if (isFavorite) "★" else "☆",
        modifier = Modifier.clickable(onClick = onToggle).padding(4.dp),
        fontSize = 18.sp,
        color = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 📡 prompt for a one-off Wi-Fi RTT/FTM ranging measurement — see
 * ui/ScanDetailScreen.kt. Disabled (no click) while [status] is "…", so a
 * slow ranging call can't be re-triggered mid-flight. */
@Composable
private fun RangeButton(status: String?, onRange: () -> Unit) {
    val inFlight = status == "…"
    Text(
        status ?: "📡",
        modifier = Modifier
            .clickable(enabled = !inFlight, onClick = onRange)
            .padding(4.dp),
        fontSize = if (status == null) 18.sp else 11.sp,
        color = if (inFlight) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun Badge(badge: TableBadge) {
    Text(
        badge.text,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(badge.color.copy(alpha = 0.18f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = badge.color,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
    )
}
