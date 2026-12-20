package ru.fsociety.vpn

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.fsociety.vpn.ui.theme.*
import ru.fsociety.vpn.ui.theme.Surface

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun ServerFilter(selected: Int, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Surface)
        .selectableGroup().padding(4.dp).height(IntrinsicSize.Min)) {
        listOf(R.string.home_tab_all, R.string.home_tab_favorites).forEachIndexed { index, label ->
            val active = selected == index
            val color = if (active) Accent else TextMuted
            Row(Modifier.weight(1f).fillMaxHeight().heightIn(min = 40.dp).clip(Grid.corner)
                .background(if (active) AccentSoft else Color.Transparent)
                .selectable(active, role = Role.Tab) { select(index) }
                .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(if (index == 0) Icons.Rounded.Public else Icons.Rounded.Star, null,
                    Modifier.size(16.dp), tint = color)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(label), color = color, fontSize = Grid.caption,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
internal fun FavoriteDialog(server: ServerResponse, lang: String, favorite: Boolean,
                            close: () -> Unit, toggle: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(20.dp)
        Column(Modifier.width((androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp - 48.dp).coerceIn(1.dp, 420.dp))
            .clip(shape).background(Bg2).border(1.dp, Border, shape)
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Flag(server.country, bypass = server.server_type == "bypass")
                Column(Modifier.weight(1f)) {
                    Text(server.displayName(lang), color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(protocolLabel(server), color = TextMuted, fontSize = Grid.caption)
                }
            }
            HorizontalDivider(color = Border)
            Button(onClick = toggle, modifier = Modifier.fillMaxWidth().heightIn(min = Grid.row),
                shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentSoft, contentColor = Accent)) {
                Icon(if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (favorite) R.string.home_menu_unfavorite else R.string.home_menu_favorite),
                    textAlign = TextAlign.Center, fontSize = Grid.body)
            }
        }
    }
}
