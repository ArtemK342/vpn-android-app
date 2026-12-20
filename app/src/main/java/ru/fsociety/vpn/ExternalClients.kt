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

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun happ(context: Context, link: String): Intent? {
    for (pkg in listOf("com.happproxy", "com.happ.vpnproxy")) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("happ://add/" + link)).setPackage(pkg)
        if (intent.resolveActivity(context.packageManager) != null) return intent
    }
    return null
}

@Composable
internal fun ExternalClients(token: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember(token) { mutableStateOf<ExternalOverview?>(null) }
    var busy by remember(token) { mutableStateOf(true) }
    var error by remember(token) { mutableStateOf(false) }
    var visible by remember(token) { mutableStateOf(false) }
    suspend fun load(create: Boolean) {
        busy = true
        error = false
        visible = false
        try {
            val api = ApiClient.service
            val auth = "Bearer " + token
            if (create) api.createExternalSub(auth)
            info = api.getExternal(auth)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            info = null
            error = true
        } finally { busy = false }
    }
    LaunchedEffect(token) { load(false) }
    SectionPage(R.string.home_card_label, R.string.external_title, onBack) {
        Column(Modifier.fillMaxWidth().card().padding(16.dp), verticalArrangement = Arrangement.spacedBy(Grid.gap)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Grid.gap)) {
                Icon(Icons.Rounded.Link, null, tint = Accent, modifier = Modifier.size(24.dp))
                Text(stringResource(R.string.external_link), color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }
            Text(stringResource(R.string.external_description), color = TextMuted, fontSize = Grid.body)
            val data = info
            val url = data?.sub_url
            val button = Modifier.fillMaxWidth().heightIn(min = Grid.row)
            val shape = RoundedCornerShape(12.dp)
            val colors = ButtonDefaults.buttonColors(containerColor = AccentFill, contentColor = Color.Black)
            when {
                busy -> CircularProgressIndicator(Modifier.size(24.dp).align(Alignment.CenterHorizontally), color = Accent)
                error || data == null -> {
                    Text(stringResource(R.string.external_fail), color = TextMuted)
                    OutlinedButton({ scope.launch { load(false) } }, modifier = button, shape = shape) {
                        Text(stringResource(R.string.home_refresh), color = Accent)
                    }
                }
                !data.entitled -> Text(stringResource(R.string.external_denied), color = TextMuted)
                data.vless_servers.isEmpty() -> Text(stringResource(R.string.external_empty), color = TextMuted)
                url.isNullOrBlank() -> {
                    val full = data.slots.used >= data.slots.max
                    Text(if (full) stringResource(R.string.ext_slots, data.slots.used, data.slots.max)
                        else stringResource(R.string.external_slot), color = TextMuted, fontSize = Grid.caption)
                    Button(onClick = { if (!busy) scope.launch { load(true) } }, enabled = !full,
                        modifier = button, shape = shape, colors = colors) { Text(stringResource(R.string.external_issue)) }
                }
                else -> {
                    Row(Modifier.fillMaxWidth().clip(Grid.corner).background(Surface).padding(start = Grid.gap),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (visible) url else "••••••••••••••••", Modifier.weight(1f).padding(vertical = Grid.small),
                            color = TextPrimary, fontSize = Grid.caption)
                        IconButton({ visible = !visible }) {
                            Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                stringResource(if (visible) R.string.external_hide else R.string.external_show), tint = TextMuted)
                        }
                    }
                    Button(onClick = {
                        copySecret(context, "VLESS", url)
                        Toast.makeText(context, R.string.ext_copied, Toast.LENGTH_SHORT).show()
                    }, modifier = button, shape = shape, colors = colors) {
                        Text(stringResource(R.string.external_copy), fontWeight = FontWeight.SemiBold)
                    }
                    val intent = remember(url, context) { happ(context, url) }
                    if (intent != null) OutlinedButton(onClick = {
                        try { context.startActivity(intent) }
                        catch (_: RuntimeException) { Toast.makeText(context, R.string.external_no_happ, Toast.LENGTH_LONG).show() }
                    }, modifier = button, shape = shape, border = BorderStroke(1.dp, AccentLine)) {
                        Text(stringResource(R.string.external_happ), color = Accent)
                    }
                }
            }
        }
        Text(stringResource(R.string.external_warning), Modifier.padding(horizontal = Grid.small), color = TextMuted,
            fontSize = Grid.caption, lineHeight = 17.sp)
    }
}
