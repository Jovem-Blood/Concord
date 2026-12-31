import { AppError } from '../../../shared/errors'
import type { CaptureResolution } from '../../../shared/capture'
import { serverUrl, type JoinResponse } from '../server'
import type { MediaSource, PublishedTrack, RemoteShareView, RemoteVoiceTrack, RoomPresence, RoomSnapshot, SfuResponse } from './types'
import { logClient, startClientOperation, traceClientOperation, type ClientOperation } from '../telemetry'
import type { ClientOperationName } from '@concord/protocol'
import { waitForIceGathering } from './ice'
import { MediaDiagnostics } from './diagnostics'
import { screenDegradationPreference, screenEncodings } from './quality'

type ConnectionState = 'connected' | 'reconnecting' | 'disconnected'
type Subscription = { source: PublishedTrack; transceiver: RTCRtpTransceiver }
const trackKey = (track: PublishedTrack) => `${track.sessionId}:${track.trackName}`
const remoteShareKey = (track: PublishedTrack) => `${track.participantIdentity}:${track.sessionId}`
const SCREEN_PLAYOUT_TARGET_MS = 180

function setScreenBuffer(receiver: RTCRtpReceiver, enabled: boolean): void {
  if ('jitterBufferTarget' in receiver) receiver.jitterBufferTarget = enabled ? SCREEN_PLAYOUT_TARGET_MS : null
}

function receivingTrack({ transceiver }: Subscription): MediaStreamTrack | undefined {
  const { currentDirection, receiver } = transceiver
  if ((currentDirection === 'recvonly' || currentDirection === 'sendrecv') && receiver.track.readyState === 'live') return receiver.track
}

export class SignalingError extends Error {
  constructor(public readonly status: number) {
    super(`Room API responded with ${status}`)
    this.name = 'SignalingError'
  }
}

const ICE_SERVERS: RTCIceServer[] = [{ urls: 'stun:stun.cloudflare.com:3478' }]

export class CloudflareRoomService {
  private diagnostics = new MediaDiagnostics()
  getDiagnostics() { return this.diagnostics.snapshot(this.pc) }
  private credentials: JoinResponse | null = null
  private pc: RTCPeerConnection | null = null
  private transportChannel: RTCDataChannel | null = null
  private controller = new AbortController()
  private generation = 0
  private queue: Promise<unknown> = Promise.resolve()
  private timer: ReturnType<typeof setTimeout> | undefined
  private snapshotListener: ((snapshot: RoomSnapshot) => void) | null = null
  private connectionListener: ((state: ConnectionState) => void) | null = null
  private presence: RoomPresence = { participants: [], tracks: [] }
  private subscriptions = new Map<string, Subscription>()
  private localTransceivers = new Map<MediaSource, RTCRtpTransceiver>()
  private localStream: MediaStream | null = null
  private microphone: MediaStreamTrack | null = null
  private signalingAvailable = false
  private syncQueued = false
  private presenceRevision = 0
  private resolution: CaptureResolution = '720p'
  private needsReset = false
  private disconnectedAt = 0
  private failures = 0
  private connectionState: ConnectionState | null = null
  private pausedShares = new Set<string>()
  private bufferedShares = new Set<string>()
  private iceServers: RTCIceServer[] = ICE_SERVERS
  private operation?: ClientOperation

  private async observe<T>(name: ClientOperationName, action: () => Promise<T>, parent = this.operation?.traceparent): Promise<T> {
    const previous = this.operation
    const operation = startClientOperation(name, parent)
    const started = performance.now()
    this.operation = operation
    try { const result = await action(); operation.end(); this.diagnostics.record(name, performance.now() - started, 'success'); return result }
    catch (error) { operation.end(error); this.diagnostics.record(name, performance.now() - started, 'error'); throw error }
    finally { this.operation = previous }
  }

  private connection(state: ConnectionState, error?: unknown): void {
    if (this.connectionState !== state) {
      logClient(state === 'connected' ? 'info' : state === 'disconnected' ? 'error' : 'warn',
        `room.${state}`, { error, attempt: this.failures })
      this.connectionState = state
    }
    this.connectionListener?.(state)
  }

  onSnapshot(listener: (snapshot: RoomSnapshot) => void): void { this.snapshotListener = listener }
  onConnection(listener: (state: ConnectionState) => void): void { this.connectionListener = listener }
  updateCredentials(credentials: JoinResponse): void { this.credentials = credentials }
  setSignalingAvailable(available: boolean): void {
    this.signalingAvailable = available
    if (!available) clearTimeout(this.timer)
    else this.reconcile()
  }
  updatePresence(presence: RoomPresence): void {
    this.presenceRevision++
    this.presence = presence
    this.emitSnapshot()
    this.reconcile()
  }
  private reconcile(): void {
    if (!this.credentials || !this.signalingAvailable || this.syncQueued) return
    this.syncQueued = true
    const revision = this.presenceRevision
    const generation = this.generation
    void this.enqueue(() => this.synchronize()).catch((error: unknown) => {
      if (generation !== this.generation) return
      if (error instanceof SignalingError && error.status === 401) this.connection('disconnected', error)
      else this.signalReconnecting(false, error)
    }).finally(() => {
      if (generation !== this.generation) return
      this.syncQueued = false
      if (revision !== this.presenceRevision) this.reconcile()
      else if (this.needsReset || this.disconnectedAt) this.schedule()
    })
  }
  pauseShare(shareKey: string): Promise<void> {
    this.pausedShares.add(shareKey)
    return this.closeShareSubscriptions(shareKey)
  }

  resumeShare(shareKey: string): Promise<void> {
    this.pausedShares.delete(shareKey)
    return this.enqueue(() => this.synchronize())
  }

  private setShareBuffer(key: string, enabled: boolean): void {
    if (enabled) this.bufferedShares.add(key)
    else this.bufferedShares.delete(key)
    for (const { source, transceiver } of this.subscriptions.values()) {
      if (source.source !== 'microphone' && remoteShareKey(source) === key) setScreenBuffer(transceiver.receiver, enabled)
    }
    this.emitSnapshot()
  }
  async connect(credentials: JoinResponse): Promise<void> {
    await this.disconnect()
    this.diagnostics = new MediaDiagnostics()
    this.credentials = credentials
    this.controller = new AbortController()
    this.failures = 0
    this.syncQueued = false
  }

  async publishScreen(stream: MediaStream, resolution: CaptureResolution): Promise<void> {
    return this.enqueue(() => this.observe('screen.publish', async () => {
      if (!this.credentials) throw new AppError('NETWORK_DISCONNECTED', 'Você não está conectado a uma sala.')
      if (!stream.getVideoTracks().some((t) => t.readyState === 'live')) {
        throw new AppError('CAPTURE_SOURCE_GONE', 'A fonte selecionada não está mais disponível.')
      }
      try {
        await this.unpublish(['screen-video', 'screen-audio'])
        this.localStream = stream
        this.resolution = resolution
        await this.publish()
      } catch (error) {
        this.localStream = null
        stream.getTracks().forEach((track) => track.stop())
        this.disposePeer()
        // Restore another active source, but never retry the failed capture itself.
        this.signalReconnecting()
        logClient('error', 'screen.publish.failed', { error, code: 'TRACK_PUBLISH_FAILED' })
        throw new AppError('TRACK_PUBLISH_FAILED', 'A captura iniciou, mas não pôde ser transmitida.', { cause: error })
      }
    }))
  }

  unpublishScreen(): Promise<void> {
    // Stop capture immediately, even if negotiation is waiting for the network.
    this.localStream?.getTracks().forEach((track) => track.stop())
    this.localStream = null
    return this.enqueue(async () => {
      try { await this.unpublish(['screen-video', 'screen-audio']) } catch (error) {
        logClient('warn', 'screen.unpublish.failed', { error })
        this.needsReset = true
        this.signalReconnecting()
      }
    })
  }

  publishMicrophone(track: MediaStreamTrack, parent?: string): Promise<void> {
    return this.enqueue(() => this.observe('microphone.publish', async () => {
      if (!this.credentials || track.kind !== 'audio' || track.readyState !== 'live') throw new Error('Microfone indisponível.')
      await this.unpublish(['microphone'])
      this.microphone = track
      try { await this.publish() } catch (error) {
        this.microphone = null
        track.stop()
        this.disposePeer()
        this.signalReconnecting()
        logClient('error', 'microphone.publish.failed', { error, code: 'TRACK_PUBLISH_FAILED' })
        throw new AppError('TRACK_PUBLISH_FAILED', 'Não foi possível transmitir o microfone. Tente novamente.', { cause: error })
      }
    }, parent))
  }
  unpublishMicrophone(): Promise<void> {
    this.microphone?.stop()
    this.microphone = null
    return this.enqueue(async () => {
      try { await this.unpublish(['microphone']) } catch (error) {
        logClient('warn', 'microphone.unpublish.failed', { error })
        this.needsReset = true; this.signalReconnecting()
      }
    })
  }

  async disconnect(): Promise<void> {
    this.credentials = null
    this.signalingAvailable = false
    this.generation++
    this.controller.abort()
    clearTimeout(this.timer)
    this.localStream?.getTracks().forEach((track) => track.stop())
    this.localStream = null
    this.microphone?.stop()
    this.microphone = null
    this.disposePeer()
    this.presence = { participants: [], tracks: [] }
    this.pausedShares.clear()
    this.iceServers = ICE_SERVERS
    this.emitSnapshot()
    await this.queue.catch((error: unknown) => {
      if (!(error instanceof DOMException && error.name === 'AbortError')) logClient('debug', 'room.queue.cancelled', { error })
    })
  }

  private enqueue<T>(operation: () => Promise<T>): Promise<T> {
    const generation = this.generation
    const queued = performance.now()
    const result = this.queue.then(async () => {
      if (generation !== this.generation) throw new DOMException('Session changed', 'AbortError')
      this.diagnostics.record('queue.wait', performance.now() - queued)
      const value = await operation()
      // A later SDP exchange can inactivate an existing receiver without ending its track.
      if ([...this.subscriptions.values()].some(subscription => !receivingTrack(subscription))) this.schedule()
      return value
    })
    this.queue = result.catch(() => undefined)
    return result
  }

  private async api<T>(path: string, body?: unknown): Promise<T> {
    const started = performance.now()
    try { return await traceClientOperation('sfu.signal', async (operation) => {
      const credentials = this.credentials
      const generation = this.generation
      if (!credentials) throw new SignalingError(401)
      const response = await fetch(`${serverUrl}/v1/${path}`, {
        method: path === 'ice-servers' ? 'GET' : 'POST',
        headers: {
          authorization: `Bearer ${credentials.participantToken}`,
          ...(operation.traceparent ? { traceparent: operation.traceparent } : {}),
          ...(body === undefined ? {} : { 'content-type': 'application/json' }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
        cache: 'no-store', signal: AbortSignal.any([this.controller.signal, AbortSignal.timeout(25_000)]),
      })
      if (!response.ok) throw new SignalingError(response.status)
      const result = await response.json() as T
      if (generation !== this.generation) throw new DOMException('Session changed', 'AbortError')
      return result
    }, this.operation?.traceparent) } finally {
      this.diagnostics.record(`signal.${path}`, performance.now() - started)
    }
  }

  private ensurePeer(): Promise<RTCPeerConnection> {
    return this.pc ? Promise.resolve(this.pc) : this.observe('media.prepare', () => this.createPeer())
  }

  private async createPeer(): Promise<RTCPeerConnection> {
    const [, ice] = await Promise.all([this.api('session'), this.api<{ iceServers?: RTCIceServer[] }>('ice-servers')])
    if (ice.iceServers?.length) this.iceServers = ice.iceServers
    const pc = new RTCPeerConnection({ iceServers: this.iceServers, bundlePolicy: 'max-bundle' })
    this.pc = pc
    this.needsReset = false
    pc.ondatachannel = (event) => {
      if (this.pc !== pc) { event.channel.close(); return }
      this.transportChannel = event.channel
    }
    pc.ontrack = (event) => {
      if (this.pc !== pc) return
      event.track.onended = () => {
        if (this.pc !== pc) return
        this.emitSnapshot()
        if ([...this.subscriptions.values()].some((subscription) => subscription.transceiver === event.transceiver &&
          this.presence.tracks.some((source) => trackKey(source) === trackKey(subscription.source)))) {
          logClient('warn', 'media.remote_track.ended')
          this.schedule()
        }
      }
    }
    pc.onconnectionstatechange = () => {
      if (this.pc !== pc) return
      if (pc.connectionState === 'connected') {
        this.disconnectedAt = 0
        this.connection('connected')
      } else if (pc.connectionState === 'disconnected') {
        logClient('warn', 'media.connection.lost', { code: 'WEBRTC_DISCONNECTED' })
        this.disconnectedAt ||= Date.now()
        // ICE can report a short-lived disconnect while changing routes or recovering
        // packets. Keep the current tracks alive and only rebuild after the grace period.
        this.signalReconnecting(false, new Error('WebRTC disconnected'))
      } else if (pc.connectionState === 'failed') {
        logClient('error', 'media.connection.failed', { code: 'WEBRTC_FAILED' })
        this.disconnectedAt ||= Date.now()
        this.signalReconnecting(true, new Error('WebRTC failed'))
      }
    }
    try {
      const result = await this.api<SfuResponse>('media/prepare')
      if (!Number.isInteger(result.dataChannel?.id) || result.dataChannel?.errorCode || !result.sessionDescription) {
        throw new Error('Incomplete media transport response')
      }
      await this.negotiate(result, pc)
      await this.waitConnected(pc)
    } catch (error) {
      this.needsReset = true
      throw error
    }
    return pc
  }

  private async negotiate(result: SfuResponse, pc: RTCPeerConnection): Promise<void> {
    const failures = result.tracks?.filter((track) => track.errorCode)
    if (failures?.length) {
      throw new Error(`SFU could not process tracks: ${failures.map((track) => track.errorCode).join(', ')}`)
    }
    if (result.sessionDescription) {
      await pc.setRemoteDescription(result.sessionDescription)
      if (result.sessionDescription.type === 'offer') {
        await pc.setLocalDescription(await pc.createAnswer())
        await waitForIceGathering(pc, this.controller.signal)
        await this.api('renegotiate', { sessionDescription: pc.localDescription!.toJSON() })
      }
    } else if (result.requiresImmediateRenegotiation) {
      throw new Error('SFU requested renegotiation without an SDP offer')
    }
  }

  private async publish(): Promise<void> {
    const stream = this.localStream
    const wanted: { source: MediaSource; track: MediaStreamTrack; stream?: MediaStream }[] = []
    if (this.microphone?.readyState === 'live') wanted.push({ source: 'microphone', track: this.microphone })
    if (stream?.getVideoTracks().some((t) => t.readyState === 'live')) {
      for (const track of stream.getTracks().filter((t) => t.readyState === 'live')) {
        const source = track.kind === 'video' ? 'screen-video' : 'screen-audio'
        if (!wanted.some((t) => t.source === source)) wanted.push({ source, track, stream })
      }
    }
    const tracks = wanted.filter((t) => !this.localTransceivers.has(t.source))
    if (!tracks.length) return
    const pc = await this.ensurePeer()
    for (const { track, source, stream: mediaStream } of tracks) {
      const transceiver = pc.addTransceiver(track, {
      direction: 'sendonly', ...(mediaStream ? { streams: [mediaStream] } : {}),
      sendEncodings: track.kind === 'video' ? screenEncodings(this.resolution) : [{ maxBitrate: source === 'microphone' ? 64_000 : 128_000 }],
      })
      this.localTransceivers.set(source, transceiver)
      if (source === 'screen-video') {
        // Concord shares moving video, not just static slides. Apply the policy
        // here so native capture, browser capture and the audit use the same hint.
        track.contentHint = 'motion'
        const parameters = transceiver.sender.getParameters()
        parameters.degradationPreference = screenDegradationPreference(this.resolution, navigator.userAgent)
        await transceiver.sender.setParameters(parameters)
      }
      // Prefer Opus for speech without rewriting negotiated SDP.
      if (source === 'microphone' && typeof RTCRtpSender !== 'undefined') {
        const codecs = RTCRtpSender.getCapabilities('audio')?.codecs
        if (codecs?.some((c) => c.mimeType.toLowerCase() === 'audio/opus')) {
          transceiver.setCodecPreferences([...codecs].sort((a, b) => Number(b.mimeType.toLowerCase() === 'audio/opus') - Number(a.mimeType.toLowerCase() === 'audio/opus')))
        }
      }
    }
    await pc.setLocalDescription(await pc.createOffer())
    // This HTTP signaling flow has no trickle ICE: include gathered candidates in SDP.
    await waitForIceGathering(pc, this.controller.signal)
    // Browser track IDs are opaque; use our own portable names in the signaling API.
    const publications = tracks.map(({ source }) => {
      const transceiver = this.localTransceivers.get(source)!
      return {
      location: 'local', mid: transceiver.mid, trackName: crypto.randomUUID(),
      kind: transceiver.sender.track!.kind, source,
    } })
    const result = await this.api<SfuResponse>('tracks', {
      sessionDescription: pc.localDescription!.toJSON(),
      tracks: publications,
    })
    await this.negotiate(result, pc)
    if (result.tracks?.length !== tracks.length || !result.sessionDescription ||
        publications.some((track) => !result.tracks?.some((published) => published.trackName === track.trackName && published.mid))) {
      throw new Error('Incomplete publication response')
    }
    await this.waitConnected(pc)
  }

  private async unpublish(sources: MediaSource[]): Promise<void> {
    const transceivers = sources.flatMap((source) => {
      const transceiver = this.localTransceivers.get(source)
      return transceiver ? [transceiver] : []
    })
    await this.closeTransceivers(transceivers)
    sources.forEach((source) => this.localTransceivers.delete(source))
  }

  private async closeTransceivers(transceivers: RTCRtpTransceiver[]): Promise<void> {
    if (!transceivers.length || !this.pc || !this.credentials) return
    const pc = this.pc
    const mids = transceivers.map((t) => t.mid).filter((mid): mid is string => mid !== null)
    try {
      for (const transceiver of transceivers) {
        if (transceiver.sender.track) await transceiver.sender.replaceTrack(null)
        transceiver.stop()
      }
      if (!mids.length) return
      // Retire m-lines on both sides. Forced SFU closure alone leaves SDP out of sync.
      await pc.setLocalDescription(await pc.createOffer())
      await waitForIceGathering(pc, this.controller.signal)
      const result = await this.api<SfuResponse>('tracks/close', { mids, sessionDescription: pc.localDescription!.toJSON() })
      // Even a partial closure can return a valid answer that must be applied.
      await this.negotiate({ ...result, tracks: undefined }, pc)
      if (!result.sessionDescription) throw new Error('Missing track closure answer')
      if (result.tracks?.some((track) => track.errorCode && track.errorCode !== 'close_track_error')) throw new Error('Could not close tracks')
    } catch (error) {
      this.needsReset = true
      throw error
    }
  }

  private async synchronize(): Promise<void> {
    if (!this.signalingAvailable || !this.credentials) return
    this.emitSnapshot()
    if (this.disconnectedAt && Date.now() - this.disconnectedAt > 8_000) this.needsReset = true
    if (this.needsReset) {
      this.disposePeer()
      // Reset even an idle session to withdraw any partially published tracks.
      try {
        await this.ensurePeer()
        await this.publish()
      } catch (error) {
        // A connected replacement transport can still have no accepted publications.
        if (this.credentials) this.needsReset = true
        throw error
      }
    }
    // Warm the transport as soon as room signaling is ready, even for a muted viewer.
    await this.ensurePeer()
    const wanted = this.presence.tracks.filter((t) => t.participantIdentity !== this.credentials!.identity &&
      (t.source === 'microphone' || !this.pausedShares.has(remoteShareKey(t))))
    const keys = new Set(wanted.map(trackKey))
    // Retire withdrawn or unusable receivers. Still-advertised tracks are pulled again below.
    const removed = [...this.subscriptions.values()].filter(subscription =>
      !keys.has(trackKey(subscription.source)) || !receivingTrack(subscription))
    await this.closeSubscriptions(removed)
    const added = wanted.filter((t) => !this.subscriptions.has(trackKey(t)))
    for (let offset = 0; offset < added.length; offset += 32) {
      const batch = added.slice(offset, offset + 32)
      const pc = await this.ensurePeer()
      await this.observe('media.subscribe', async () => {
        let receivedResponse = false
        try {
          const result = await this.api<SfuResponse>('tracks', {
            tracks: batch.map((t) => ({ location: 'remote', sessionId: t.sessionId, trackName: t.trackName })),
          })
          receivedResponse = true
          // ontrack can precede the SFU accepting our answer. Only expose confirmed receivers.
          await this.negotiate({ ...result, tracks: undefined }, pc)
          await this.waitConnected(pc)
          const transceivers = pc.getTransceivers()
          for (const track of result.tracks ?? []) {
            const source = batch.find(t => t.sessionId === track.sessionId && t.trackName === track.trackName)
            if (!source || !track.mid || track.errorCode) continue
            const transceiver = transceivers.find(t => t.mid === track.mid)
            if (!transceiver || transceiver.receiver.track.kind !== source.kind) throw new Error('Subscription MID does not match the negotiated receiver')
            this.subscriptions.set(trackKey(source), { source, transceiver })
            if (source.source !== 'microphone' && this.bufferedShares.has(remoteShareKey(source))) setScreenBuffer(transceiver.receiver, true)
          }
        } catch (error) {
          const refusedBeforeOffer = !receivedResponse && error instanceof SignalingError && [403, 409, 429].includes(error.status)
          if (this.pc === pc && !refusedBeforeOffer) {
            this.disposePeer()
            this.needsReset = true
          }
          throw error
        }
        // Preserve healthy tracks from a partial offer; back off if a requested receiver is still unusable.
        this.emitSnapshot()
        for (const source of batch) {
          const subscription = this.subscriptions.get(trackKey(source))
          if (!subscription || !receivingTrack(subscription)) throw new Error('Incomplete subscription response')
        }
      })
    }
  }

  private closeShareSubscriptions(shareKey: string): Promise<void> {
    if (!this.signalingAvailable) return Promise.resolve()
    return this.enqueue(async () => {
      const removed = [...this.subscriptions.values()].filter(subscription =>
        subscription.source.source !== 'microphone' &&
        remoteShareKey(subscription.source) === shareKey)
      await this.closeSubscriptions(removed)
    })
  }

  private async closeSubscriptions(removed: Subscription[]): Promise<void> {
    if (!removed.length || !this.credentials) return
    await this.closeTransceivers(removed.map(s => s.transceiver))
    for (const { source, transceiver } of removed) {
      transceiver.receiver.track.stop()
      this.subscriptions.delete(trackKey(source))
    }
    this.emitSnapshot()
  }

  private schedule(): void {
    clearTimeout(this.timer)
    if (!this.signalingAvailable || !this.credentials) return
    const generation = this.generation
    this.timer = setTimeout(() => {
      void this.enqueue(() => this.observe('media.recover', () => this.synchronize())).then(() => {
        this.failures = 0
        if (!this.needsReset && (!this.pc || this.pc.connectionState === 'connected' || this.pc.connectionState === 'new')) {
          this.connection('connected')
        }
      }).catch((error: unknown) => {
        if (generation !== this.generation) return
        this.failures++
        if (error instanceof SignalingError && error.status === 401) {
          logClient('error', 'room.session.expired', { error, attempt: this.failures })
          this.connection('disconnected', error)
          return
        }
        // Signaling and media use separate paths. A temporary API outage must not tear
        // down a healthy WebRTC connection (or stop capture); keep retrying in place.
        logClient(this.failures === 1 ? 'warn' : 'debug', 'media.recovery.failed', { error, attempt: this.failures })
        this.signalReconnecting(false, error)
      }).finally(() => {
        if (generation === this.generation && this.credentials && (this.needsReset || this.disconnectedAt || this.failures)) this.schedule()
      })
    }, Math.min(3_000 * 2 ** this.failures, 15_000))
  }

  private waitConnected(pc: RTCPeerConnection): Promise<void> {
    if (pc.connectionState === 'connected') return Promise.resolve()
    const signal = this.controller.signal
    return new Promise((resolve, reject) => {
      const finish = (error?: Error) => {
        clearTimeout(timeout)
        pc.removeEventListener('connectionstatechange', check)
        signal.removeEventListener('abort', abort)
        if (error) reject(error); else resolve()
      }
      const check = () => {
        if (pc.connectionState === 'connected') finish()
        else if (pc.connectionState === 'failed' || pc.connectionState === 'closed') finish(new Error('WebRTC connection failed'))
      }
      const abort = () => finish(new DOMException('Session closed', 'AbortError'))
      const timeout = setTimeout(() => finish(new DOMException(
        `WebRTC connection timed out (connection=${pc.connectionState}, ice=${pc.iceConnectionState}, gathering=${pc.iceGatheringState})`,
        'TimeoutError',
      )), 20_000)
      pc.addEventListener('connectionstatechange', check)
      signal.addEventListener('abort', abort, { once: true })
      if (signal.aborted) abort(); else check()
    })
  }

  private disposePeer(): void {
    const pc = this.pc
    if (pc) this.diagnostics.record('peer.dispose')
    this.pc = null
    this.transportChannel?.close()
    this.transportChannel = null
    if (pc) {
      pc.ontrack = null
      pc.ondatachannel = null
      pc.onconnectionstatechange = null
      pc.close()
    }
    this.localTransceivers.clear()
    this.subscriptions.clear()
    this.needsReset = false
    this.disconnectedAt = 0
    this.emitSnapshot()
  }

  private signalReconnecting(resetPeer = true, error?: unknown): void {
    if (resetPeer) this.needsReset = true
    this.connection('reconnecting', error)
    this.schedule()
  }

  private emitSnapshot(): void {
    const shares = new Map<string, RemoteShareView>()
    const remoteVoiceTracks: RemoteVoiceTrack[] = []
    for (const source of this.presence.tracks) {
      if (source.participantIdentity === this.credentials?.identity || source.source === 'microphone') continue
      const key = remoteShareKey(source)
      if (!shares.has(key)) shares.set(key, {
        key, participantIdentity: source.participantIdentity, participantName: source.participantName,
        streamName: source.sessionId,
      })
    }
    for (const subscription of this.subscriptions.values()) {
      const { source } = subscription
      if (!this.presence.tracks.some((track) => trackKey(track) === trackKey(source))) continue
      const track = receivingTrack(subscription)
      if (!track) continue
      if (source.source === 'microphone') {
        remoteVoiceTracks.push({ key: trackKey(source), participantIdentity: source.participantIdentity,
          participantName: source.participantName, track })
        continue
      }
      const key = remoteShareKey(source)
      const share = shares.get(key) ?? {
        key, participantIdentity: source.participantIdentity, participantName: source.participantName,
        streamName: source.sessionId,
      }
      if (source.source === 'screen-video') {
        share.videoTrack = track
        if ('jitterBufferTarget' in subscription.transceiver.receiver) {
          share.playbackBuffer = { enabled: this.bufferedShares.has(key), setEnabled: enabled => this.setShareBuffer(key, enabled) }
        }
      } else if (source.source === 'screen-audio') share.audioTrack = track
      shares.set(key, share)
    }
    for (const key of this.bufferedShares) if (!shares.has(key)) this.bufferedShares.delete(key)
    this.snapshotListener?.({
      participants: this.presence.participants.map((p) => ({ ...p, voice: p.voice ?? { available: false }, isLocal: p.identity === this.credentials?.identity })),
      shares: [...shares.values()],
      remoteVoiceTracks,
    })
  }
}
