// Run from apps/android with Vitest --globals. Keep all network traffic on loopback.
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { buildApp } from '../server/src/app.ts'

test('Kotlin ↔ desktop RoomSession', async () => {
  const app = await buildApp({ host: '127.0.0.1', port: 0, allowedOrigins: [] })
  const url = await app.listen({ host: '127.0.0.1', port: 0 })
  vi.stubEnv('VITE_SERVER_URL', url)
  const { RoomSession } = await import('../client/src/renderer/services/room-session.ts')
  const media = {
    connect() {}, disconnect() {}, onConnection() {}, setSignalingAvailable() {},
    updateCredentials() {}, updatePresence: vi.fn(),
  }
  const desktop = new RoomSession(media)
  let received = false
  desktop.onChat(({ messages }) => {
    if (!received && messages.some(m => m.senderName === 'Android' && m.content === 'Olá do Android')) {
      received = true
      desktop.sendChat('Olá do desktop')
    }
  })
  try {
    await desktop.join('ABCD2345', 'Desktop')
    const windows = process.platform === 'win32'
    const args = ['testDebugUnitTest', '--tests', '*.ProtocolTest', '--rerun']
    await promisify(execFile)(windows ? 'cmd.exe' : 'bash',
      windows ? ['/d', '/c', 'gradlew.bat', ...args] : ['gradlew', ...args],
      { env: { ...process.env, CONCORD_INTEROP: url } })
    expect(received).toBe(true)
    expect(media.updatePresence.mock.calls.some(([p]) =>
      p.participants.some(m => m.name === 'Android' && m.voice.muted === true))).toBe(true)
  } finally {
    await desktop.disconnect()
    await app.close()
    vi.unstubAllEnvs()
  }
}, 180000)
