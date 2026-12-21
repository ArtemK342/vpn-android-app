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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.fsociety.vpn.ui.theme.*

import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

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
