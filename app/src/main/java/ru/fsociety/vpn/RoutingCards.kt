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


@Composable
internal fun SectionPage(label: Int, title: Int, back: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(BgDark).statusBarsPadding()
        .verticalScroll(rememberScrollState()).padding(Grid.edge),
        verticalArrangement = Arrangement.spacedBy(Grid.gap)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Grid.small), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) {
                IconButton(onClick = back) {
                    Icon(Icons.Rounded.ArrowBack, stringResource(R.string.privacy_screen_back), tint = Accent)
                }
            }
            Column(Modifier.weight(1f)) {
                SectionLabel(stringResource(label))
                Spacer(Modifier.height(4.dp))
                Text(stringResource(title).trimEnd('.') + ".", color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
        }
        content()
    }
}

@Composable
internal fun RoutingPage(content: @Composable ColumnScope.() -> Unit) =
    SectionPage(R.string.rules_section, R.string.rules_title, content = content)

@Composable
private fun RouteBadge(large: Boolean) {
    Box(Modifier.size(if (large) 72.dp else 40.dp).background(AccentSoft, if (large) RoundedCornerShape(20.dp) else Grid.corner),
        contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.AltRoute, null, tint = Accent, modifier = Modifier.size(if (large) 36.dp else 22.dp))
    }
}

@Composable
internal fun AutomaticRoutes() {
    val context = LocalContext.current
    val enabled = !ConnectionManager.isConnecting.value && !ConnectionManager.isDisconnecting.value &&
        ConnectionManager.pending.value == null
    RoutingPage {
        Column(Modifier.fillMaxWidth().card().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            RouteBadge(true)
            SectionLabel("RU-REGION")
            Text(stringResource(R.string.auto_heading), color = TextPrimary, fontWeight = FontWeight.Bold,
                fontSize = 18.sp, textAlign = TextAlign.Center)
            Text(stringResource(R.string.auto_region), color = TextMuted, fontSize = Grid.body, textAlign = TextAlign.Center)
            HorizontalDivider(color = Border)
            Text(stringResource(R.string.manual_help), color = TextMuted, fontSize = Grid.body, textAlign = TextAlign.Center)
            OutlinedButton(onClick = { changeRegion(context, false, ConnectionManager.connectedServer.value) },
                enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = Grid.row),
                border = BorderStroke(1.dp, AccentLine), shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Accent)) {
                Text(stringResource(R.string.go_global), Modifier.weight(1f), textAlign = TextAlign.Center)
                Icon(Icons.Rounded.ArrowForward, null, Modifier.size(Grid.arrow))
            }
        }
    }
}

@Composable
internal fun ManualOverview(s: SplitTunnelingSettings, change: (SplitTunnelingSettings) -> Unit) {
    Row(Modifier.fillMaxWidth().card().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Grid.gap)) {
        RouteBadge(false)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.rules_title), color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(stringResource(R.string.manual_heading), color = TextMuted, fontSize = Grid.caption)
        }
        Switch(checked = s.manualEnabled, onCheckedChange = { change(s.copy(manualEnabled = it)) },
            colors = SwitchDefaults.colors(checkedThumbColor = BgDark, checkedTrackColor = Accent,
                uncheckedThumbColor = TextMuted, uncheckedTrackColor = Surface))
    }
    Column(Modifier.fillMaxWidth().card().padding(16.dp), verticalArrangement = Arrangement.spacedBy(Grid.gap)) {
        Text(stringResource(R.string.how_routes), color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        if (!s.anyActive) {
            FlowLine(R.string.all_flow, true)
        } else {
            // Android selects apps first. Site rules only apply inside that selection.
            val appsOnly = s.appsActive && s.appsMode == SplitMode.INCLUDE
            val sitesOnly = s.sitesActive && s.sitesMode == SplitMode.INCLUDE
            when {
                appsOnly && sitesOnly -> FlowLine(R.string.selected_both, true)
                s.appsActive && s.sitesActive && appsOnly -> FlowLine(R.string.app_except_sites, true)
                s.appsActive && s.sitesActive && sitesOnly -> {
                    FlowLine(R.string.selected_apps, false)
                    HorizontalDivider(color = Border)
                    FlowLine(R.string.selected_sites, true)
                }
                appsOnly || sitesOnly -> FlowLine(R.string.selected_only, true)
                else -> FlowLine(R.string.selected_rules, false)
            }
            HorizontalDivider(color = Border)
            FlowLine(R.string.other_flow, (!s.appsActive || s.appsMode == SplitMode.EXCLUDE) &&
                (!s.sitesActive || s.sitesMode == SplitMode.EXCLUDE))
        }
    }
}

@Composable
private fun FlowLine(label: Int, vpn: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Grid.gap)) {
        Icon(if (vpn) Icons.Rounded.Shield else Icons.Rounded.Public, null, Modifier.size(20.dp), tint = Accent)
        Text(stringResource(label), Modifier.weight(1.3f), fontSize = Grid.caption, color = TextMuted)
        Text(stringResource(if (vpn) R.string.vpn_flow else R.string.direct_flow), Modifier.weight(1f),
            textAlign = TextAlign.End, color = TextPrimary, fontSize = Grid.caption)
    }
}
