<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CaptureResolution, CaptureSourceDTO } from '../shared/capture'
import type { AppError } from '../shared/errors'
import ConcordBrand from './components/ConcordBrand.vue'
import CallControls from './components/CallControls.vue'
import AudioMenu from './components/AudioMenu.vue'
import ChatPanel from './components/ChatPanel.vue'
import DesktopDownloadNotice from './components/DesktopDownloadNotice.vue'
import DesktopUpdates from './components/DesktopUpdates.vue'
import MediaTile from './components/MediaTile.vue'
import RemoteVoiceAudio from './components/RemoteVoiceAudio.vue'
import SiteFooter from './components/SiteFooter.vue'
import SourcePicker from './components/SourcePicker.vue'
import ToastStack from './components/ToastStack.vue'
import { useVoice } from './composables/useVoice'
import { useToasts } from './composables/useToasts'
import { stopMediaStream } from './domain/capture-cleanup'
import { avatarUrl } from './domain/avatar'
import { createRoomLink, roomCodeFromRoute } from './domain/room-link'
import { generateRoomCode, isValidRoomCode, normalizeRoomCode } from './domain/room-code'
import type { RoomState, ShareState } from './domain/state'
import { captureProvider } from './services/capture/provider'
import { writeClipboard } from './services/clipboard'
import { RoomSession } from './services/room-session'
import { emptyChat, type ChatSnapshot } from './services/room-chat'
import type { ParticipantView, RemoteShareView } from './services/cloudflare/types'
import { PresenceSoundNotifier, shouldPlayChatNotification, soundPlayer } from './services/sounds'
import { serverUrl } from './services/server'
import { logClient, traceClientOperation } from './services/telemetry'
import type { AudioLevel } from './services/audio-level'
import type { ReactionEmoji, ReplyReference } from '@concord/protocol'

const roomService = new RoomSession()
const presenceSounds = new PresenceSoundNotifier()
const voiceControls = useVoice(roomService)
const participantLevels = ref<Record<string, AudioLevel>>({})
const shareLevels = ref<Record<string, AudioLevel>>({})
const contextAudioMenu = ref<InstanceType<typeof AudioMenu> | null>(null)
const audioTarget = ref<{ kind: 'local' | 'participant' | 'share'; key: string; label: string } | null>(null)
const targetLevel = computed<AudioLevel>(() => {
  if (audioTarget.value?.kind === 'local') return { volume: voiceControls.microphoneVolume.value, muted: voiceControls.voice.value.muted }
  const levels = audioTarget.value?.kind === 'share' ? shareLevels.value : participantLevels.value
  return levels[audioTarget.value?.key ?? ''] ?? { volume: 100, muted: false }
})
function openAudioMenu(event: MouseEvent | KeyboardEvent, kind: 'local' | 'participant' | 'share', key: string, label: string): void {
  audioTarget.value = { kind, key, label }
  contextAudioMenu.value?.openAt(event)
}
function setTargetVolume(volume: number): void {
  if (!audioTarget.value) return
  if (audioTarget.value.kind === 'local') { voiceControls.setMicrophoneVolume(volume); return }
  const levels = audioTarget.value.kind === 'share' ? shareLevels : participantLevels
  levels.value = { ...levels.value, [audioTarget.value.key]: { ...targetLevel.value, volume } }
}
function toggleTargetMute(): void {
  if (!audioTarget.value) return
  if (audioTarget.value.kind === 'local') { voiceControls.toggleMicrophone(); return }
  const levels = audioTarget.value.kind === 'share' ? shareLevels : participantLevels
  levels.value = { ...levels.value, [audioTarget.value.key]: { ...targetLevel.value, muted: !targetLevel.value.muted } }
}
const route = useRoute()
const router = useRouter()
const displayName = ref(localStorage.getItem('displayName') ?? '')
const roomCodeInput = ref('')
const currentRoomCode = ref('')
const roomState = ref<RoomState>('idle')
const shareState = ref<ShareState>('idle')
const participants = ref<ParticipantView[]>([])
const shares = shallowRef<RemoteShareView[]>([])
const targetPlaybackBuffer = computed(() => audioTarget.value?.kind === 'share'
  ? shares.value.find(share => share.key === audioTarget.value?.key)?.playbackBuffer : undefined)
const localStream = ref<MediaStream | null>(null)
const localPreview = ref<HTMLVideoElement | null>(null)
const errorMessage = ref('')
const shareNotice = ref('')
const { toasts, notify } = useToasts()
const copied = ref(false)
const focusedShareKey = ref('')
const frozenFrames = ref<Record<string, string>>({})
const chatOpen = ref(false)
const chat = ref<ChatSnapshot>(emptyChat())
const chatDraft = ref('')
const chatError = ref('')
const stageCanvas = ref<HTMLElement | null>(null)
const mediaGrid = ref<HTMLElement | null>(null)
const gridSize = ref({ width: 1, height: 1 })
let gridObserver: ResizeObserver | undefined
const gridLayout = computed(() => {
  const count = participants.value.length + shares.value.length + (localStream.value ? 1 : 0)
  let columns = 1
  let best = 0
  for (let candidate = 1; candidate <= count; candidate++) {
    const rows = Math.ceil(count / candidate)
    const width = (gridSize.value.width - 12 * (candidate - 1)) / candidate
    const height = (gridSize.value.height - 12 * (rows - 1)) / rows
    const score = Math.min(width / 16, height / 9)
    if (score > best) { best = score; columns = candidate }
  }
  return { '--tile-columns': columns, '--tile-rows': Math.max(1, Math.ceil(count / columns)) }
})
watch(mediaGrid, (element) => {
  gridObserver?.disconnect()
  if (!element) return
  gridObserver = new ResizeObserver(([entry]) => {
    if (entry) gridSize.value = { width: entry.contentRect.width, height: entry.contentRect.height }
  })
  gridObserver.observe(element)
})
const controlsVisible = ref(true)
const fullscreen = ref(false)
const pingMs = ref<number | null>(null)
let cleanupPromise: Promise<void> | null = null
let captureGeneration = 0
let controlsTimer: ReturnType<typeof setTimeout> | undefined
let pingTimer: ReturnType<typeof setInterval> | undefined
let mediaDiagnosticsEnabled = false

// Sample each new publication early enough to distinguish the first share from a restart.
watch(() => [
  shareState.value === 'sharing' ? localStream.value?.getVideoTracks()[0]?.id : undefined,
  ...shares.value.map(share => share.videoTrack?.id),
].filter(Boolean).sort().join(','), (tracks, _previous, onCleanup) => {
  if (!tracks) return
  const timer = setTimeout(() => { if (mediaDiagnosticsEnabled) void roomService.sendMediaDiagnostics('share-change') }, 1000)
  onCleanup(() => clearTimeout(timer))
})

const captureEnvironment = captureProvider.capabilities.environment
const configuredWebAppUrl = String(import.meta.env.VITE_WEB_APP_URL ?? '').trim()
const publicWebAppUrl = configuredWebAppUrl || (captureEnvironment === 'web' ? window.location.origin : 'http://localhost:5173')
const invitedRoomCode = computed(() => roomCodeFromRoute(route.params.roomCode))
const canSubmit = computed(() => displayName.value.trim().length >= 1 && roomState.value !== 'joining')
const avatarPreviewUrl = computed(() => avatarUrl(displayName.value))
watch(
  () => route.params.roomCode,
  (roomCode) => {
    const normalizedCode = roomCodeFromRoute(roomCode)
    if (normalizedCode && !currentRoomCode.value) roomCodeInput.value = normalizedCode
  },
  { immediate: true },
)

watch(errorMessage, (message) => {
  if (message && currentRoomCode.value) { notify(message, 'error'); errorMessage.value = '' }
})
watch(shareNotice, (message) => {
  if (message) { notify(message); shareNotice.value = '' }
})
watch(voiceControls.notice, (message) => {
  if (message) { notify(message, 'error'); voiceControls.notice.value = '' }
})

roomService.onSnapshot((snapshot) => {
  if (currentRoomCode.value) presenceSounds.update(snapshot.participants)
  else presenceSounds.reset()
  participants.value = snapshot.participants
  shares.value = snapshot.shares
  const shareKeys = new Set(snapshot.shares.map((share) => share.key))
  const participantKeys = new Set(snapshot.participants.map((participant) => participant.identity))
  participantLevels.value = Object.fromEntries(Object.entries(participantLevels.value).filter(([key]) => participantKeys.has(key)))
  shareLevels.value = Object.fromEntries(Object.entries(shareLevels.value).filter(([key]) => shareKeys.has(key)))
  if (audioTarget.value && !(audioTarget.value.kind === 'share' ? shareKeys : participantKeys).has(audioTarget.value.key)) {
    contextAudioMenu.value?.close(); audioTarget.value = null
  }
  frozenFrames.value = Object.fromEntries(Object.entries(frozenFrames.value).filter(([key]) => shareKeys.has(key)))
  voiceControls.remoteTracks.value = snapshot.remoteVoiceTracks
  if (focusedShareKey.value && focusedShareKey.value !== 'local' && !snapshot.shares.some((share) => share.key === focusedShareKey.value)) {
    focusedShareKey.value = ''
  }
})
roomService.onChat((snapshot) => {
  if (currentRoomCode.value && shouldPlayChatNotification(chat.value, snapshot, {
    hidden: document.hidden,
    focused: document.hasFocus(),
  })) {
    soundPlayer.play('chat-notification')
  }
  chat.value = snapshot
})

roomService.onConnection((state, message) => {
  if (state === 'reconnecting' && roomState.value !== 'reconnecting' && currentRoomCode.value) {
    notify('Reconectando à sala… Sua voz e tela continuam enquanto a conexão é recuperada.')
  }
  roomState.value = state
  if (state === 'connected') {
    void measurePing()
    if (!pingTimer) pingTimer = setInterval(() => void measurePing(), 15_000)
  } else if (state === 'disconnected') {
    mediaDiagnosticsEnabled = false
    pingMs.value = null
    if (pingTimer) { clearInterval(pingTimer); pingTimer = undefined }
  }
  if (state === 'disconnected' && currentRoomCode.value && message) {
    captureGeneration++
    errorMessage.value = message
    void stopSharing()
    voiceControls.reset()
  }
})

async function joinRoom(roomCode: string): Promise<void> {
  soundPlayer.prepare('chat-notification')
  const name = displayName.value.trim().normalize('NFC')
  if (!name || name.length > 32) {
    errorMessage.value = 'Use um nome entre 1 e 32 caracteres.'
    return
  }

  const normalizedCode = normalizeRoomCode(roomCode)
  if (!isValidRoomCode(normalizedCode)) {
    errorMessage.value = 'O código da sala deve ter entre 8 e 12 caracteres válidos.'
    return
  }

  roomState.value = 'joining'
  errorMessage.value = ''
  presenceSounds.reset()
  try {
    await roomService.join(normalizedCode, name)
    // Prepare a silent publication without delaying room entry or requiring permission to join.
    void voiceControls.prepareMicrophone()
    localStorage.setItem('displayName', name)
    currentRoomCode.value = normalizedCode
    roomCodeInput.value = normalizedCode
    await router.replace(`/${normalizedCode}`)
    presenceSounds.update(participants.value)
    soundPlayer.play('join')
  } catch (error) {
    logClient('error', 'room.join.failed', { error, code: 'ROOM_TOKEN_FAILED' })
    roomState.value = 'error'
    errorMessage.value = getErrorMessage(error)
    if (nextInvite) openInvite(nextInvite)
  }
}

function createRoom(): void {
  void joinRoom(generateRoomCode())
}

function enterRoom(): void {
  void joinRoom(roomCodeInput.value)
}

let nextInvite = ''
let unsubscribeInvite: (() => void) | undefined

function openInvite(code: string): void {
  if (currentRoomCode.value === code) return
  if (currentRoomCode.value || roomState.value === 'joining') {
    nextInvite = code
    notify(`Convite para ${code} recebido. Saia da sala atual para abrir.`)
    return
  }
  nextInvite = ''
  roomCodeInput.value = code
  errorMessage.value = ''
  void router.replace('/' + code)
}

async function leaveRoom(): Promise<void> {
  captureGeneration++
  soundPlayer.play('leave')
  presenceSounds.reset()
  voiceControls.reset()
  await Promise.all([roomService.disconnect(), stopSharing()])
  chatOpen.value = false
  chatDraft.value = ''
  currentRoomCode.value = ''
  roomState.value = 'idle'
  participants.value = []
  shares.value = []
  errorMessage.value = ''
  shareNotice.value = ''
  const invite = nextInvite
  nextInvite = ''
  await router.replace('/' + invite)
}
async function toggleChat(): Promise<void> {
  if (!chatOpen.value && document.fullscreenElement) await toggleFullscreen()
  chatOpen.value = !chatOpen.value
  roomService.setChatOpen(chatOpen.value)
  if (chatOpen.value) chatError.value = ''
}

async function measurePing(): Promise<void> {
  const generation = captureGeneration
  const startedAt = performance.now()
  try {
    const response = await fetch(`${serverUrl}/health`, { cache: 'no-store', signal: AbortSignal.timeout(5_000) })
    if (generation !== captureGeneration || roomState.value !== 'connected') return
    if (!response.ok) throw new Error(`Health check failed (${response.status})`)
    pingMs.value = Math.max(0, Math.round(performance.now() - startedAt))
    const health = await response.json()
    if (generation !== captureGeneration || roomState.value !== 'connected') return
    mediaDiagnosticsEnabled = health?.mediaDiagnostics === true
    if (mediaDiagnosticsEnabled && (shareState.value === 'sharing' || shares.value.length > 0)) void roomService.sendMediaDiagnostics()
  } catch {
    if (generation === captureGeneration && roomState.value === 'connected') pingMs.value = null
  }
}

function participantConnection(participant: ParticipantView): 'connected' | 'reconnecting' | 'disconnected' {
  if (!participant.isLocal) return participant.connection ?? 'connected'
  if (roomState.value === 'reconnecting' || roomState.value === 'joining') return 'reconnecting'
  if (roomState.value === 'disconnected' || roomState.value === 'error') return 'disconnected'
  return 'connected'
}

function connectionLabel(state: 'connected' | 'reconnecting' | 'disconnected'): string {
  return state === 'connected' ? 'Conectado' : state === 'reconnecting' ? 'Reconectando' : 'Desconectado'
}

function focusShare(key: string): void {
  focusedShareKey.value = focusedShareKey.value === key ? '' : key
  wakeControls()
}
let diagnosticsPending = false
function onDiagnosticsShortcut(event: KeyboardEvent): void {
  if (!currentRoomCode.value || !event.ctrlKey || !event.shiftKey || event.altKey || event.metaKey || event.code !== 'KeyD') return
  event.preventDefault()
  if (!event.repeat) void downloadDiagnostics()
}

async function downloadDiagnostics(): Promise<void> {
  if (diagnosticsPending) return
  diagnosticsPending = true
  try {
    const first = await roomService.getDiagnostics()
    await new Promise((resolve) => setTimeout(resolve, 2000))
    const second = await roomService.getDiagnostics()
    const url = URL.createObjectURL(new Blob([JSON.stringify({ samples: [first, second] }, null, 2)], { type: 'application/json' }))
    const link = document.createElement('a'); link.href = url; link.download = 'concord-media-diagnostics.json'; link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch { notify('Não foi possível coletar o diagnóstico de mídia.', 'error') }
  finally { diagnosticsPending = false }
}

function freezeShare(shareKey: string, dataUrl: string): void {
  if (!frozenFrames.value[shareKey]) frozenFrames.value = { ...frozenFrames.value, [shareKey]: dataUrl }
}

function wakeControls(): void {
  controlsVisible.value = true
  if (controlsTimer) clearTimeout(controlsTimer)
  controlsTimer = setTimeout(() => { controlsVisible.value = false }, 3_000)
}

async function toggleFullscreen(): Promise<void> {
  try {
    if (document.fullscreenElement) await document.exitFullscreen()
    else await stageCanvas.value?.requestFullscreen()
  } catch (error) {
    logClient('warn', 'fullscreen.toggle.failed', { error })
  }
}

function onFullscreenChange(): void { fullscreen.value = Boolean(document.fullscreenElement) }
function sendChat(content: string, replyTo?: ReplyReference): void {
  chatError.value = ''
  if (roomService.sendChat(content, replyTo)) { if (chatDraft.value === content) chatDraft.value = '' }
  else chatError.value = 'A mensagem não foi enviada. Aguarde a conexão do chat e tente novamente.'
}
function reactChat(messageId: string, emoji: ReactionEmoji): void {
  chatError.value = roomService.reactChat(messageId, emoji) ? '' : 'A reação não foi enviada. Aguarde a conexão do chat e tente novamente.'
}

async function copyLink(): Promise<void> {
  try {
    await writeClipboard(createRoomLink(publicWebAppUrl, currentRoomCode.value))
    copied.value = true
    window.setTimeout(() => (copied.value = false), 1500)
  } catch (error) {
    logClient('warn', 'clipboard.write.failed', { error })
    errorMessage.value = 'Não foi possível copiar o link desta sala.'
  }
}

async function openPicker(): Promise<void> {
  if (document.fullscreenElement) await toggleFullscreen()
  errorMessage.value = ''
  shareState.value = 'selecting'
}

async function cancelPicker(): Promise<void> {
  await captureProvider.cancel()
  shareState.value = 'idle'
}

async function startSharing(
  source: CaptureSourceDTO | undefined,
  includeSystemAudio: boolean,
  resolution: CaptureResolution,
): Promise<void> {
  shareState.value = 'starting'
  errorMessage.value = ''
  shareNotice.value = ''
  const generation = captureGeneration

  try {
    const stream = await traceClientOperation('screen.capture', () => captureProvider.capture({ source, includeSystemAudio, resolution }))
    if (generation !== captureGeneration || roomState.value !== 'connected') { stopMediaStream(stream); return }

    localStream.value = stream
    const videoTrack = stream.getVideoTracks()[0]
    if (!videoTrack) throw new Error('Missing video track')
    videoTrack.onended = () => {
      logClient('warn', 'screen.capture.ended')
      void stopSharing()
    }
    for (const audioTrack of stream.getAudioTracks()) audioTrack.contentHint = 'music'

    if (includeSystemAudio && stream.getAudioTracks().length === 0 && captureEnvironment === 'web') {
      shareNotice.value = 'A tela está sendo transmitida sem áudio. O navegador ou a fonte escolhida não ofereceu áudio.'
    }
    if (includeSystemAudio && voiceControls.voice.value.joined) {
      shareNotice.value = 'O áudio do sistema pode incluir a própria conversa da sala.'
    }

    if (localPreview.value) localPreview.value.srcObject = stream
    await roomService.publishScreen(stream, resolution)
    if (generation !== captureGeneration) { stopMediaStream(stream); return }
    shareState.value = 'sharing'
    soundPlayer.play('screen-open')
  } catch (error) {
    if (generation !== captureGeneration) return
    logClient('error', 'screen.start.failed', { error })
    await captureProvider.cancel()
    await stopSharing()
    if (error instanceof DOMException && error.name === 'NotAllowedError') {
      shareState.value = 'idle'
      if (captureEnvironment === 'electron') {
        errorMessage.value = 'O aplicativo não conseguiu iniciar a captura da fonte selecionada.'
      }
      return
    }
    shareState.value = 'error'
    errorMessage.value = getErrorMessage(error)
  }
}

function stopSharing(): Promise<void> {
  if (cleanupPromise) return cleanupPromise
  if (!localStream.value && shareState.value === 'idle') return Promise.resolve()

  const wasSharing = shareState.value === 'sharing'
  cleanupPromise = (async () => {
    shareState.value = 'stopping'
    if (focusedShareKey.value === 'local') focusedShareKey.value = ''
    const stream = localStream.value
    localStream.value = null

    stopMediaStream(stream)
    if (localPreview.value) localPreview.value.srcObject = null
    await roomService.unpublishScreen()
    shareState.value = 'idle'
    if (wasSharing) soundPlayer.play('screen-close')
  })().finally(() => {
    cleanupPromise = null
  })

  return cleanupPromise
}

function getErrorMessage(error: unknown): string {
  if (error && typeof error === 'object' && 'message' in error) return String((error as AppError).message)
  return 'Algo deu errado. Tente novamente.'
}

function onPageHide(): void {
  captureGeneration++
  presenceSounds.reset()
  if (pingTimer) { clearInterval(pingTimer); pingTimer = undefined }
  pingMs.value = null
  void roomService.disconnect(true)
  stopMediaStream(localStream.value)
  localStream.value = null
  focusedShareKey.value = ''
  currentRoomCode.value = ''
  roomState.value = 'idle'
  shareState.value = 'idle'
  voiceControls.reset()
}

onBeforeUnmount(() => {
  unsubscribeInvite?.()
  gridObserver?.disconnect()
  window.removeEventListener('pagehide', onPageHide)
  window.removeEventListener('keydown', onDiagnosticsShortcut)
  if (controlsTimer) clearTimeout(controlsTimer)
  if (pingTimer) clearInterval(pingTimer)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  presenceSounds.reset()
  void stopSharing()
  void roomService.disconnect()
  voiceControls.reset()
})

onMounted(() => {
  unsubscribeInvite = window.onInvite?.(openInvite)
  window.addEventListener('pagehide', onPageHide)
  window.addEventListener('keydown', onDiagnosticsShortcut)
  document.addEventListener('fullscreenchange', onFullscreenChange)
  wakeControls()
})
</script>

<template>
  <main v-if="!currentRoomCode" class="welcome-shell">
    <section class="welcome-frame">
      <div class="welcome-intro">
        <div class="brand-lockup">
          <ConcordBrand />
          <span>voz, chat e tela privados</span>
        </div>
        <div class="welcome-message">
          <p class="eyebrow">Direto ao ponto</p>
          <h1>Mostre sua tela.<br /><span>Continue a conversa.</span></h1>
          <p>Converse por voz, troque mensagens efêmeras e compartilhe sua tela, sem contas ou configuração demorada.</p>
        </div>
        <div class="welcome-details">
          <DesktopDownloadNotice v-if="captureEnvironment === 'web'" />
          <p class="privacy-note">Acesso somente por código ou link</p>
        </div>
      </div>

      <section class="welcome-card" aria-labelledby="access-title">
        <header class="access-header">
          <p class="eyebrow">Acessar o Concord</p>
          <h2 id="access-title">{{ invitedRoomCode ? 'Seu convite está pronto' : 'Comece uma sala privada' }}</h2>
          <p>{{ invitedRoomCode ? 'Informe seu nome para entrar.' : 'Informe seu nome para começar.' }}</p>
        </header>

        <div v-if="invitedRoomCode" class="invite-banner">
          <span>Sala do convite</span>
          <strong>{{ invitedRoomCode }}</strong>
        </div>

        <div class="identity-field">
          <img class="avatar-preview" :src="avatarPreviewUrl" :alt="displayName.trim() ? `Avatar de ${displayName.trim()}` : 'Prévia do seu avatar'" />
          <label class="field">
            <span>Como devemos chamar você?</span>
            <input v-model="displayName" maxlength="32" placeholder="Seu nome" autocomplete="name" autofocus />
          </label>
        </div>

        <button v-if="invitedRoomCode" class="button primary full" :disabled="!canSubmit" @click="joinRoom(invitedRoomCode)">
          Entrar na sala
        </button>
        <button v-else class="button primary full" :disabled="!canSubmit" @click="createRoom" @keydown.enter="createRoom">Criar sala agora</button>

        <a
          v-if="invitedRoomCode && captureEnvironment === 'web' && publicWebAppUrl.replace(/\/$/, '') === 'https://concord.opeixoto.com'"
          :href="`concord://${invitedRoomCode}`" class="button secondary full"
        >Abrir no aplicativo</a>

        <div class="divider"><span>{{ invitedRoomCode ? 'Entrar com outro código' : 'Já tem um código?' }}</span></div>
        <div class="join-row">
          <input
            v-model="roomCodeInput"
            maxlength="14"
            placeholder="CÓDIGO DA SALA"
            aria-label="Código da sala"
            @keyup.enter="enterRoom"
          />
          <button class="button secondary" :disabled="!canSubmit" @click="enterRoom">Entrar</button>
        </div>

        <button v-if="invitedRoomCode" class="create-alternate" :disabled="!canSubmit" @click="createRoom">Prefiro criar uma nova sala</button>

        <div class="access-feedback">
          <p class="status-note">Ao entrar, prepararemos seu microfone. Você começa silenciado e pode entrar mesmo sem permitir o acesso.</p>
          <p class="status-note">Durante um compartilhamento de tela, o servidor pode registrar estatísticas de qualidade da transmissão.</p>
          <p v-if="roomState === 'joining'" class="status-note" aria-live="polite">Conectando à sala…</p>
          <p v-if="errorMessage" class="error-banner" role="alert">{{ errorMessage }}</p>
        </div>
      </section>
    </section>
    <SiteFooter v-if="captureEnvironment === 'web'" />
  </main>

  <div v-else class="app-shell" :inert="shareState === 'selecting'">
    <header class="topbar">
      <ConcordBrand compact />
      <div class="room-context">
        <span>Sala privada</span>
        <button class="room-code" :data-copied="copied" :aria-label="copied ? 'Link copiado' : `Copiar link da sala ${currentRoomCode}`" @click="copyLink">
          <strong>{{ currentRoomCode }}</strong><small aria-live="polite">{{ copied ? 'Copiado' : 'Copiar link' }}</small>
        </button>
      </div>
    </header>

    <div class="workspace" :class="{ 'chat-open': chatOpen }">
      <section class="stage">
        <header class="stage-header">
          <div>
            <p class="eyebrow">Sala ao vivo</p>
            <h1>Palco da sala</h1>
          </div>
        </header>

        <div
          ref="stageCanvas"
          class="stage-canvas"
          :class="{ 'is-fullscreen': fullscreen }"
          @pointermove="wakeControls"
          @pointerdown="wakeControls"
          @touchstart="wakeControls"
          @keydown="wakeControls"
        >
          <div v-if="roomState === 'disconnected' || roomState === 'error'" class="stage-banners">
            <button v-if="roomState === 'disconnected' || roomState === 'error'" class="button secondary" @click="joinRoom(currentRoomCode)">Entrar novamente</button>
          </div>
          <ToastStack :toasts="toasts" />
          <RemoteVoiceAudio :voices="voiceControls.remoteTracks.value" :deafened="voiceControls.voice.value.deafened" :volume="voiceControls.outputVolume.value" :levels="participantLevels" :output-device-id="voiceControls.outputDeviceId.value" @audio-error="notify($event, 'error')" @click="voiceControls.resumeAudio" />
          <AudioMenu
            ref="contextAudioMenu" :label="audioTarget?.label ?? 'Áudio'" :volume="targetLevel.volume" :muted="targetLevel.muted"
            :mute-label="audioTarget?.kind === 'local' ? 'Silenciar microfone' : 'Silenciar para mim'"
            :disabled="audioTarget?.kind === 'local' && (voiceControls.busy.value || (roomState !== 'connected' && !voiceControls.voice.value.joined))"
            @volume="setTargetVolume" @toggle="toggleTargetMute"
          >
            <template #options>
              <label v-if="targetPlaybackBuffer" class="audio-menu-toggle" title="Acrescenta um pequeno atraso ao som e à imagem desta tela para absorver variações da rede.">
                <span>Suavizar reprodução</span>
                <span class="switch"><input type="checkbox" :checked="targetPlaybackBuffer.enabled" @change="targetPlaybackBuffer.setEnabled(($event.target as HTMLInputElement).checked)"><span /></span>
              </label>
            </template>
          </AudioMenu>

          <div v-if="participants.length === 0 && shares.length === 0 && !localStream" class="empty-stage">
            <p class="eyebrow">Nenhuma transmissão</p>
            <h2>O palco está livre</h2>
            <p>Compartilhe uma janela ou monitor quando estiver pronto.</p>
            <button class="button primary" :disabled="roomState !== 'connected' || shareState !== 'idle'" @click="openPicker">Compartilhar minha tela</button>
          </div>

          <div v-else ref="mediaGrid" class="media-grid" :style="gridLayout" :class="{ 'has-focus': focusedShareKey }">
            <article
              v-for="participant in participants"
              :key="participant.identity"
              class="participant-tile"
              tabindex="0" aria-haspopup="dialog" :aria-label="`Opções de áudio de ${participant.name}`"
              :class="{ speaking: voiceControls.speaking.value[participant.isLocal ? 'local' : participant.identity], hidden: focusedShareKey }"
              @contextmenu="openAudioMenu($event, participant.isLocal ? 'local' : 'participant', participant.identity, participant.isLocal ? 'Seu microfone' : participant.name)"
              @keydown.shift.f10.prevent="openAudioMenu($event, participant.isLocal ? 'local' : 'participant', participant.identity, participant.isLocal ? 'Seu microfone' : participant.name)"
            >
              <img class="participant-avatar" :src="avatarUrl(participant.name)" :alt="`Avatar de ${participant.name}`" />
              <strong>{{ participant.name }}{{ participant.isLocal ? ' · Você' : '' }}</strong>
              <span class="participant-mic" :class="{ muted: participant.isLocal ? voiceControls.voice.value.muted : (!participant.voice.available || participant.voice.muted === true) }" :data-tooltip="participant.isLocal ? (voiceControls.voice.value.muted ? 'Microfone silenciado' : 'Microfone ativo') : ((!participant.voice.available || participant.voice.muted === true) ? 'Microfone silenciado' : 'Microfone ativo')" aria-hidden="true">
                <svg viewBox="0 0 24 24"><rect x="9" y="3" width="6" height="12" rx="3" /><path d="M5 10v2a7 7 0 0 0 14 0v-2M12 19v3m-4 0h8" /><path v-if="participant.isLocal ? voiceControls.voice.value.muted : participant.voice.muted" d="m3 3 18 18" /></svg>
              </span>
              <span v-if="!participant.isLocal" class="participant-connection" :class="participantConnection(participant)" :data-tooltip="`${connectionLabel(participantConnection(participant))}${pingMs === null ? '' : ` · Ping da sala: ${pingMs} ms`}`" :aria-label="`${connectionLabel(participantConnection(participant))}${pingMs === null ? '' : `, ping da sala ${pingMs} milissegundos`}`">
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 5.5a14 14 0 0 1 18 0M6.5 9.5a9 9 0 0 1 11 0M10 13.5a4 4 0 0 1 4 0M12 18h.01" /></svg>
              </span>
              <small>{{ participantLevels[participant.identity]?.muted ? 'Silenciado para você' : participantConnection(participant) === 'reconnecting' ? 'Reconectando…' : voiceControls.speaking.value[participant.isLocal ? 'local' : participant.identity] ? 'Falando' : 'Na conversa' }}</small>
            </article>
            <article v-if="localStream" class="media-tile local" :class="{ hidden: focusedShareKey && focusedShareKey !== 'local', focused: focusedShareKey === 'local' }" role="button" tabindex="0" aria-label="Focar sua tela" @click="focusShare('local')" @keydown.enter.prevent="focusShare('local')" @keydown.space.prevent="focusShare('local')">
              <video ref="localPreview" autoplay playsinline muted :srcObject="localStream" aria-label="Prévia da sua tela" />
              <footer><span class="live-label"><span class="live-dot" aria-hidden="true" />{{ shareState === 'sharing' ? 'Ao vivo' : 'Iniciando…' }}</span><strong>Sua tela</strong><span class="audio-badge">Prévia local · {{ localStream.getAudioTracks().length ? 'Com áudio' : 'Sem áudio' }}</span></footer>
            </article>
            <MediaTile
              v-for="share in shares"
              :key="share.key"
              :share="share"
              :deafened="voiceControls.voice.value.deafened"
              :volume="voiceControls.outputVolume.value"
              :level="shareLevels[share.key]"
              :output-device-id="voiceControls.outputDeviceId.value"
              :focused="focusedShareKey === share.key"
              :hidden="Boolean(focusedShareKey && focusedShareKey !== share.key)"
              :placeholder="frozenFrames[share.key]"
              :class="{ hidden: focusedShareKey && focusedShareKey !== share.key }"
              @focus="focusShare(share.key)"
              @frame="freezeShare(share.key, $event)"
              @audio-error="notify($event, 'error')"
              @contextmenu="openAudioMenu($event, 'share', share.key, `Transmissão de ${share.participantName}`)"
              @keydown.shift.f10.prevent="openAudioMenu($event, 'share', share.key, `Transmissão de ${share.participantName}`)"
            />
          </div>
          <button class="toolbar-icon fullscreen-control" :class="{ hidden: !controlsVisible }" :data-tooltip="fullscreen ? 'Sair do fullscreen' : 'Abrir em fullscreen'" :aria-label="fullscreen ? 'Sair do fullscreen' : 'Abrir em fullscreen'" @click.stop="toggleFullscreen">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 9V4h5m6 0h5v5M20 15v5h-5M9 20H4v-5" /></svg>
          </button>
          <div class="controls-dock" :class="{ hidden: !controlsVisible }" @pointermove.stop="wakeControls" @touchstart.stop="wakeControls" @focusin="wakeControls">
            <CallControls
              :focused="Boolean(focusedShareKey)"
              :voice="voiceControls.voice.value" :voice-busy="voiceControls.busy.value" :share-state="shareState"
              :connected="roomState === 'connected'" :chat-open="chatOpen" :unread="chat.unread"
              :microphone-volume="voiceControls.microphoneVolume.value" :output-volume="voiceControls.outputVolume.value"
              :input-device-id="voiceControls.inputDeviceId.value" :output-device-id="voiceControls.outputDeviceId.value"
              :input-devices="voiceControls.inputDevices.value" :output-devices="voiceControls.outputDevices.value" :output-selection-supported="voiceControls.outputSelectionSupported"
              @devices="voiceControls.refreshDevices" @input-device="voiceControls.setInputDevice" @output-device="voiceControls.setOutputDevice"
              @microphone-volume="voiceControls.setMicrophoneVolume" @output-volume="voiceControls.outputVolume.value = $event"
              @microphone="voiceControls.toggleMicrophone" @deafen="voiceControls.toggleDeafen" @share="openPicker"
              @stop-share="stopSharing" @chat="toggleChat" @leave="leaveRoom" @grid="focusShare('')"
            />
          </div>
        </div>
      </section>
      <ChatPanel v-if="chatOpen" v-model:draft="chatDraft" :chat="chat" :error="chatError" :reconnecting="roomState === 'reconnecting' || roomState === 'joining'" @close="toggleChat" @send="sendChat" @react="reactChat" @typing="roomService.setTyping($event)" @retry="roomService.retryChat($event)" @dismiss-draft="roomService.dismissDraft($event)" />
    </div>
  </div>

  <SourcePicker v-if="shareState === 'selecting'" :voice-active="voiceControls.voice.value.joined" @cancel="cancelPicker" @share="startSharing" />
  <DesktopUpdates :in-room="Boolean(currentRoomCode) || roomState === 'joining'" :inert="shareState === 'selecting'" />
</template>
