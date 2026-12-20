package com.whyfi.app.mission

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One device in the [MapTargetBar] menu. [favorite] null = no star action. */
data class MapTargetOption(
    val id: String, val label: String, val detail: String, val favorite: Boolean? = null,
    /** Drawable for the radio kind (KindIcons), shown left of the name. */
    val icon: Int? = null,
)

/** The radio kind icons used in the bar and its menu. */
object KindIcons {
    val WIFI = com.whyfi.app.R.drawable.ic_kind_wifi
    val BLUETOOTH = com.whyfi.app.R.drawable.ic_kind_bluetooth
    val CELL = com.whyfi.app.R.drawable.ic_kind_cell

    fun of(kind: com.whyfi.app.scan.RadioKind): Int? = when (kind) {
        com.whyfi.app.scan.RadioKind.WIFI -> WIFI
        com.whyfi.app.scan.RadioKind.BLE -> BLUETOOTH
        com.whyfi.app.scan.RadioKind.CELLULAR -> CELL
        else -> null
    }
}

/** The line above the map, the same on the phone's Mission and the USB
 * adapter's Map (user, 2026-12-20: "make the views more similar"):
 * "Show <device> · <detail> ▾", then the Map | Hunt switch when given, then
 * the ⏱ Seen filter (left out when [onSeenWithin] is null, as in Hunt, where
 * [trailing] holds Hunt's own buttons instead). [allLabel] offers an "all devices" entry (USB); without
 * it the line asks to pick one (phone). */
@Composable
fun MapTargetBar(
    options: List<MapTargetOption>,
    selectedId: String?,
    selectedDetail: String?,
    onSelect: (String?) -> Unit,
    seenWithinMin: Int,
    seenCounts: String?,
    onSeenWithin: ((Int) -> Unit)?,
    modifier: Modifier = Modifier,
    allLabel: String? = null,
    allDetail: String = "",
    emptyHint: String = "",
    onToggleFavorite: ((String) -> Unit)? = null,
    huntSwitch: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.id == selectedId }
    Row(modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth().clickable { expanded = true }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                current?.icon?.let {
                    Icon(painterResource(it), contentDescription = null, tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 6.dp).size(20.dp))
                }
                if (current == null) Text("Show ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(current?.label ?: allLabel ?: "a device…", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Text((if (current != null) selectedDetail else allDetail.takeIf { allLabel != null })
                    ?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(if (expanded) " ▴" else " ▾", style = MaterialTheme.typography.bodyMedium)
            }
            DropdownMenu(expanded, { expanded = false }) {
                if (allLabel != null) DropdownMenuItem(
                    text = {
                        Column {
                            Text(allLabel + if (current == null) "  ✓" else "")
                            if (allDetail.isNotBlank()) Text(allDetail, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    onClick = { expanded = false; onSelect(null) },
                )
                options.forEach { option ->
                    DropdownMenuItem(
                        leadingIcon = option.icon?.let { res ->
                            { Icon(painterResource(res), contentDescription = null, modifier = Modifier.size(20.dp)) }
                        },
                        text = {
                            Column {
                                Text(option.label + if (option.id == current?.id) "  ✓" else "", maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(option.detail, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                        },
                        trailingIcon = option.favorite?.takeIf { onToggleFavorite != null }?.let { fav ->
                            {
                                // × removes the favorite, ☆ stars a device located from the results.
                                Text(if (fav) "×" else "☆", style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.clickable { onToggleFavorite?.invoke(option.id) }.padding(8.dp))
                            }
                        },
                        onClick = { expanded = false; onSelect(option.id) },
                    )
                }
                if (options.isEmpty() && emptyHint.isNotBlank()) DropdownMenuItem(
                    enabled = false,
                    text = { Text(emptyHint, style = MaterialTheme.typography.bodySmall) },
                    onClick = {},
                )
            }
        }
        huntSwitch?.let { Box(Modifier.padding(end = 4.dp)) { it() } }
        trailing?.invoke()
        if (onSeenWithin != null) SeenFilterChip(seenWithinMin, seenCounts, onSeenWithin)
    }
}
