package com.concord.android

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager
import android.os.Bundle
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import livekit.org.webrtc.RendererCommon
import livekit.org.webrtc.SurfaceViewRenderer

class MainActivity : ComponentActivity() {
    private val model by viewModels<RoomModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFFFBC437), onPrimary = Color(0xFF302300),
                background = Color(0xFF101418), surface = Color(0xFF1B2229)
            )) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()
                        .safeDrawingPadding().imePadding().padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center) {
                        val room = model.room
                        val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                        if (room == null) holder.SaveableStateProvider("join") { Join(model) }
                        else key(room) { Call(room) { model.leave() } }
                    }
                }
            }
        }
    }
}

@Composable
private fun Join(model: RoomModel) {
    var name by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var host by rememberSaveable { mutableStateOf(DEFAULT_HOST) }
    var edit by rememberSaveable { mutableStateOf(false) }
    val target = remember(input, host) { runCatching { destination(input, host) }.getOrNull() }
    Column(Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Concord", style = MaterialTheme.typography.displayMedium,
            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Text("Entrar em uma sala", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(name, { if (it.length <= 32) name = it }, Modifier.fillMaxWidth(),
            singleLine = true, label = { Text("Seu nome") })
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Código ou link de convite") }, isError = input.isNotBlank() && target == null)
        if (edit && "://" !in input) {
            OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Servidor HTTPS") })
        } else {
            TextButton(onClick = { edit = true }, enabled = "://" !in input) {
                Text(target?.server ?: host)
            }
        }
        if (model.error.isNotEmpty()) Text(model.error, color = MaterialTheme.colorScheme.error)
        Button({ target?.let { model.join(it, name) } }, Modifier.fillMaxWidth().height(52.dp),
            enabled = name.isNotBlank() && target != null) { Text("Entrar com microfone desligado") }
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
    val permission = rememberLauncherForActivityResult(RequestPermission()) { allowed ->
        if (allowed && room.muted) room.toggle()
        if (!allowed) room.notice = "Permita o microfone para falar. Você ainda pode ouvir."
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val screen = room.screen
    BackHandler { if (expanded) expanded = false else leave() }
    LaunchedEffect(screen) { if (screen == null) expanded = false }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(room.target.code, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = {
                    if (room.broadcasting) room.stopBroadcast()
                    else capture.launch(context.getSystemService(MediaProjectionManager::class.java)
                        .createScreenCaptureIntent())
                }, enabled = room.mediaReady && !room.shareBusy && (room.connected || room.broadcasting)) {
                    Text(when {
                        room.shareBusy -> "Aguarde…"
                        room.broadcasting -> "Parar transmissão"
                        else -> "Transmitir tela"
                    })
                }
                TextButton(onClick = leave) { Text("Sair", color = MaterialTheme.colorScheme.error) }
            }
            if (!room.connected) Text("Conectando à sala…")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(room.participants) {
                    Surface(shape = RoundedCornerShape(12.dp)) {
                        Text(it, Modifier.padding(10.dp), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        if (screen != null) key(screen) {
            Box(Modifier.fillMaxWidth().weight(if (expanded) 1f else 0.85f)
                .background(Color.Black).clickable { expanded = !expanded }) {
                AndroidView(factory = {
                    SurfaceViewRenderer(it).apply {
                        screen.show(this)
                        setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    }
                }, modifier = Modifier.fillMaxSize().wrapContentSize(), onRelease = {
                    screen.clear()
                    it.release()
                })
            }
        }
        if (expanded) {
            TextButton({ expanded = false }) { Text("Voltar à conversa") }
        } else {
            val scroll = rememberLazyListState()
            LaunchedEffect(room.messages.lastOrNull()?.sequence) {
                if (room.messages.isNotEmpty()) scroll.scrollToItem(room.messages.lastIndex)
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)) {
                items(room.messages, key = { it.sequence }) {
                    Column {
                        Text(it.name, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text(it.text)
                    }
                }
            }
            if (room.notice.isNotEmpty()) Text(room.notice, color = MaterialTheme.colorScheme.error)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(room.draft, {
                    if (it.codePointCount(0, it.length) <= 2000) room.draft = it
                }, Modifier.weight(1f), placeholder = { Text("Mensagem") }, maxLines = 3)
                TextButton(room::send, enabled = room.connected && !room.sending && room.draft.isNotBlank()) {
                    Text("Enviar")
                }
            }
            if (room.mediaError) {
                OutlinedButton(room::startMedia, Modifier.fillMaxWidth(), enabled = room.connected) {
                    Text("Mídia indisponível · Tentar novamente")
                }
            } else {
                Button({
                    if (room.muted && context.checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                        permission.launch(RECORD_AUDIO)
                    else room.toggle()
                }, Modifier.fillMaxWidth(), enabled = room.mediaReady && !room.micBusy && (room.connected || !room.muted)) {
                    Text(when {
                        !room.mediaReady -> "Conectando áudio e vídeo…"
                        room.muted -> "Ativar microfone"
                        else -> "Silenciar microfone"
                    })
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}
