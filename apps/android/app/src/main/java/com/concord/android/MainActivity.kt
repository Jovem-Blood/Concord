package com.concord.android

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager
import android.os.Bundle
import android.content.Intent
import android.app.Activity
import android.media.projection.MediaProjectionManager
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.core.content.edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin

class MainActivity : ComponentActivity() {
    private val model by viewModels<RoomModel>()
    private var pendingInvite by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveInvite(intent)
    }

    private fun receiveInvite(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val code = inviteCode(intent.dataString.orEmpty()) ?: return
        if (model.room?.target != Destination(DEFAULT_HOST, code)) {
            pendingInvite = code
            if (model.room != null) android.widget.Toast.makeText(this,
                "Convite para $code recebido. Saia da sala atual para abrir.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingInvite", pendingInvite)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receiveInvite(intent)
        else pendingInvite = savedInstanceState.getString("pendingInvite")
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFFF4C84A), onPrimary = Color(0xFF241D08),
                background = Color(0xFF0B0D10), surface = Color(0xFF12151A),
                surfaceVariant = Color(0xFF20252E), onSurfaceVariant = Color(0xFFC3C7CE),
                onSurface = Color(0xFFF7F7F4), outline = Color(0xFF697383),
                outlineVariant = Color(0xFF2B313C)
            )) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center) {
                        val room = model.room
                        val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                        if (room == null) holder.SaveableStateProvider("join") {
                            Join(model, pendingInvite) { pendingInvite = null }
                        }
                        else key(room) { Call(room) { model.leave() } }
                    }
                }
            }
        }
    }
}

@Composable
private fun Join(model: RoomModel, invite: String?, consumed: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { context.getSharedPreferences("profile", 0) }
    var name by rememberSaveable { mutableStateOf(profile.getString("name", "").orEmpty()) }
    var input by rememberSaveable { mutableStateOf("") }
    var host by rememberSaveable { mutableStateOf(DEFAULT_HOST) }
    var edit by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(invite) {
        if (invite != null) {
            input = invite
            host = DEFAULT_HOST
            edit = false
            model.error = ""
            consumed()
        }
    }
    val target = remember(input, host) { runCatching { destination(input, host) }.getOrNull() }
    Column(Modifier.safeDrawingPadding().imePadding().widthIn(max = 480.dp)
        .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.concord), null, Modifier.size(48.dp))
            Text("Concord", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
        Text("Entrar na sala", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text("Use o convite que você recebeu. Seu microfone começa desligado.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        OutlinedTextField(name, { if (it.length <= 32) name = it }, Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium, singleLine = true, label = { Text("Seu nome") })
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
            shape = MaterialTheme.shapes.medium, label = { Text("Código ou link de convite") }, isError = input.isNotBlank() && target == null)
        if (edit && "://" !in input) {
            OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Servidor HTTPS") })
        } else {
            TextButton(onClick = { edit = true }, enabled = "://" !in input) {
                Text(target?.server ?: host, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
            }
        }
        if (model.error.isNotEmpty()) Text(model.error, color = MaterialTheme.colorScheme.error)
        Button({ target?.let {
            name = name.trim()
            profile.edit { putString("name", name) }
            model.join(it, name)
        } }, Modifier.fillMaxWidth().height(52.dp),
            enabled = name.isNotBlank() && target != null) { Text("Entrar na sala", fontWeight = FontWeight.Bold, fontSize = 16.sp) }
    }
}

@Composable
private fun Call(room: Room, leave: () -> Unit) {
    val context = LocalContext.current
    val capture = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val permission = result.data
        if (result.resultCode == Activity.RESULT_OK && permission != null) {
            room.startBroadcast(permission)
        }
    }
    var denied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { allowed ->
        denied = !allowed
        if (allowed && room.muted) room.toggle()
        if (!allowed) room.notice = "Permita o microfone para falar. Você ainda pode ouvir."
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val screen = room.screen
    BackHandler { if (expanded) expanded = false else leave() }
    LaunchedEffect(screen) { if (screen == null) expanded = false }
    var audioOpen by rememberSaveable { mutableStateOf(false) }
    if (audioOpen) room.audio?.let { AudioPanel(it) { audioOpen = false } }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val compact = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height <
        with(density) { 480.dp.roundToPx() } || WindowInsets.ime.getBottom(density) > 0
    Column(Modifier.fillMaxSize().then(if (expanded) Modifier else
        Modifier.safeDrawingPadding().imePadding().padding(horizontal = 14.dp)),
        verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 8.dp)) {
        if (!expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.concord), null, Modifier.size(32.dp))
                Text(room.target.code, Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = {
                    if (room.broadcasting) room.stopBroadcast()
                    else capture.launch(context.getSystemService(MediaProjectionManager::class.java)
                        .createScreenCaptureIntent())
                }, enabled = room.mediaReady && !room.shareBusy && (room.connected || room.broadcasting)) {
                    Text(when {
                        room.shareBusy -> "Aguarde…"
                        room.broadcasting -> "Parar"
                        else -> "Transmitir"
                    })
                }
                TextButton(onClick = leave) { Text("Sair", color = MaterialTheme.colorScheme.error) }
            }
            if (!room.connected) Text("Conectando à sala…")
            else if (!room.muted && !compact) Text("Microfone ativo também em segundo plano",
                color = Color(0xFF69DAB0), style = MaterialTheme.typography.labelMedium)
            if (!compact) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(room.participants) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(it, Modifier.padding(horizontal = 13.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        if (screen != null) key(screen) {
            Player(screen, expanded, Modifier.fillMaxWidth().weight(if (expanded) 1f else 1.6f)) {
                expanded = it
            }
        }
        if (!expanded) {
            if (!compact && screen == null) {
                HorizontalDivider()
                Text("Conversa", Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold)
            }
            val scroll = rememberLazyListState()
            LaunchedEffect(room.messages.lastOrNull()?.sequence) {
                if (room.messages.isNotEmpty()) scroll.scrollToItem(room.messages.lastIndex)
            }
            if (room.messages.isEmpty() && room.participants.size <= 1 && screen == null && !compact) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Invite(room.target)
                }
            } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)) {
                if (room.messages.isEmpty() && !compact) item {
                    Text("Envie a primeira mensagem da sala.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(room.messages, key = { it.sequence }) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(34.dp).background(Color(0xFF2A2413), CircleShape), Alignment.Center) {
                            Text(it.name.take(1).uppercase(), color = MaterialTheme.colorScheme.primary)
                        }
                        Column {
                            Text(it.name, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            Text(it.text)
                        }
                    }
                }
            }
            if (room.notice.isNotEmpty()) Text(room.notice, color = MaterialTheme.colorScheme.error)
            if (denied && context.checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                TextButton({
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        ("package:" + context.packageName).toUri()))
                }) { Text("Abrir permissões do aplicativo") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(room.draft, {
                    if (it.codePointCount(0, it.length) <= 2000) room.draft = it
                }, Modifier.weight(1f), shape = MaterialTheme.shapes.large, placeholder = { Text("Mensagem") }, maxLines = if (compact) 1 else 3)
                TextButton(room::send, enabled = room.connected && !room.sending && room.draft.isNotBlank()) {
                    Text("Enviar")
                }
            }
            if (room.mediaError) {
                OutlinedButton(room::startMedia, Modifier.fillMaxWidth(), enabled = room.connected) {
                    Text("Mídia indisponível · Tentar novamente")
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({
                        if (room.muted && context.checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                            permission.launch(RECORD_AUDIO)
                        else {
                            denied = false
                            room.toggle()
                        }
                    }, Modifier.weight(1f).heightIn(min = 50.dp),
                        colors = if (room.muted) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF14382E), contentColor = Color(0xFF86F2C9)),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        enabled = room.mediaReady && !room.micBusy && (room.connected || !room.muted)) {
                        Symbol(if (room.muted) MicOff else Mic)
                        Spacer(Modifier.width(8.dp))
                        Text(when {
                            !room.mediaReady -> "Conectando…"
                            room.micBusy -> "Aguarde…"
                            room.muted -> "Ativar microfone"
                            else -> "Silenciar microfone"
                        })
                    }
                    OutlinedButton({ audioOpen = true }, Modifier.heightIn(min = 50.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp), enabled = room.mediaReady) {
                        Symbol(Headset)
                        Spacer(Modifier.width(6.dp))
                        Text("Áudio")
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun Invite(target: Destination) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(2500)
            copied = false
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().height(98.dp)) {
            val unit = size.height / 2
            val gold = Color(0xFFF4C84A)
            for (i in -18..18) {
                val distance = kotlin.math.abs(i)
                val x = center.x + i * unit * .18f
                val half = unit * (.08f + .65f * kotlin.math.abs(kotlin.math.sin(i * .73f))) *
                    (1f - distance / 20f)
                drawLine(gold.copy(alpha = 1f - distance / 21f),
                    androidx.compose.ui.geometry.Offset(x, center.y - half),
                    androidx.compose.ui.geometry.Offset(x, center.y + half),
                    strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
            }
        }
        Text("Convide alguém para a sala", style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        OutlinedButton({
            val link = "${target.server}/${target.code}"
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("Convite do Concord", link))
            copied = true
        }) { Text(if (copied) "Link copiado" else "Copiar convite") }
    }
}

private const val Mic = "M9 5a3 3 0 0 1 6 0v7a3 3 0 0 1 -6 0z M5 10v2a7 7 0 0 0 14 0v-2 M12 19v3"
private const val MicOff = "M3 3L21 21 M9 5a3 3 0 0 1 6 0v6 M9 9v3a3 3 0 0 0 5 2 M5 10v2a7 7 0 0 0 11 6 M19 10v2l-.4 2 M12 19v3"
private const val Headset = "M3 15v-3a9 9 0 0 1 18 0v3 M3 14h4v7H5a2 2 0 0 1 -2 -2z M21 14h-4v7h2a2 2 0 0 0 2 -2z"

@Composable
private fun Symbol(data: String) {
    val path = remember(data) { PathParser().parsePathString(data).toPath() }
    val ink = LocalContentColor.current
    Canvas(Modifier.size(20.dp)) {
        scale(size.width / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(path, ink, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioPanel(audio: CallAudio, dismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            Text("Áudio da sala", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("O modo automático prioriza fones. Alguns aparelhos usam a mesma rota para ouvir e falar.",
                Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Devices("Saída", audio.outputs, audio.output, audio::selectOutput)
            if (audio.warning.isNotBlank()) Text(audio.warning, color = MaterialTheme.colorScheme.error)
            HorizontalDivider()
            Devices("Microfone", audio.inputs, audio.input, audio::selectInput)
            Button(dismiss, Modifier.fillMaxWidth().padding(vertical = 12.dp)) { Text("Concluir") }
        }
    }
}

@Composable
private fun Devices(title: String, options: List<Device>, choice: Int?, select: (Int?) -> Unit) {
    Text(title, Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold)
    for (option in listOf(null) + options) {
        Row(Modifier.fillMaxWidth().clickable { select(option?.id) }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton(choice == option?.id, onClick = null)
            Text(option?.label ?: "Automático", Modifier.padding(start = 12.dp))
        }
    }
}
