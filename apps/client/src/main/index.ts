import { app, BrowserWindow, ipcMain, session } from 'electron'
import { invitationFromArgs } from '../shared/invite'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { hasPendingCaptureSelection, registerCaptureHandlers } from './capture'
import { registerClipboardHandlers } from './clipboard'
import { audioOutputPermission, displayCapturePermission, microphonePermission, trustedRendererUrl } from './permissions'
import { createAutoUpdates, type AutoUpdates } from './updater'
import { registerUpdateHandlers } from './update-ipc'
import { initializeDesktopTelemetry, reportDesktopError } from './telemetry'

declare const MAIN_WINDOW_VITE_DEV_SERVER_URL: string | undefined
declare const MAIN_WINDOW_VITE_NAME: string

// Keep shared media at its original volume while a communications stream is active.
// Chromium otherwise ducks playback (and other Windows applications) during calls.
const disabledFeatures = app.commandLine.getSwitchValue('disable-features').split(',').filter(Boolean)
app.commandLine.appendSwitch('disable-features', [...new Set([...disabledFeatures, 'AudioDucking', 'AudioDuckingWin'])].join(','))

let mainWindow: BrowserWindow | null = null
let disposeCaptureHandlers: (() => void) | null = null
let disposeClipboardHandlers: (() => void) | null = null
let updates: AutoUpdates
let disposeUpdateHandlers: (() => void) | null = null

function isTrustedRendererUrl(url: string): boolean {
  return trustedRendererUrl(url, rendererUrl())
}
function rendererUrl(): string {
  return MAIN_WINDOW_VITE_DEV_SERVER_URL || pathToFileURL(path.join(__dirname, `../renderer/${MAIN_WINDOW_VITE_NAME}/index.html`)).href
}

function createMainWindow(): void {
  mainWindow = new BrowserWindow({
    width: 1180,
    height: 780,
    minWidth: 900,
    minHeight: 640,
    show: false,
    icon: app.isPackaged
      ? path.join(process.resourcesPath, 'icon.png')
      : path.join(__dirname, '../../assets/icon.png'),
    backgroundColor: '#0b0d12',
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      nodeIntegration: false,
      contextIsolation: true,
      sandbox: true,
      webSecurity: true,
      // Screen capture, WebRTC, and presence timers must continue when the call window
      // is minimized while the user works in the window being shared.
      backgroundThrottling: false,
    },
  })

  mainWindow.webContents.on('did-start-loading', () => { listening = false })
  const appSession = mainWindow.webContents.session
  disposeCaptureHandlers = registerCaptureHandlers(mainWindow, appSession)
  disposeClipboardHandlers = registerClipboardHandlers(mainWindow)
  disposeUpdateHandlers = registerUpdateHandlers(mainWindow, updates)

  appSession.setPermissionRequestHandler((webContents, permission, callback, details) => {
    const mediaTypes = 'mediaTypes' in details ? details.mediaTypes ?? [] : []
    callback(webContents === mainWindow?.webContents && (
      microphonePermission(permission, details.isMainFrame, details.requestingUrl, rendererUrl(), mediaTypes) ||
      audioOutputPermission(permission, details.isMainFrame, details.requestingUrl, rendererUrl()) ||
      displayCapturePermission(permission, details.isMainFrame, details.requestingUrl, rendererUrl(),
        mediaTypes, mainWindow !== null && hasPendingCaptureSelection(mainWindow))
    ))
  })

  appSession.setPermissionCheckHandler((webContents, permission, _origin, details) =>
    webContents === mainWindow?.webContents && (microphonePermission(permission,
      details.isMainFrame, details.requestingUrl ?? '', rendererUrl(), [details.mediaType ?? 'unknown']) ||
      audioOutputPermission(permission, details.isMainFrame, details.requestingUrl ?? '', rendererUrl())))

  mainWindow.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
  mainWindow.webContents.on('will-navigate', (event, url) => {
    if (!isTrustedRendererUrl(url)) event.preventDefault()
  })
  mainWindow.webContents.on('render-process-gone', (_event, details) => {
    console.error('[error] desktop.renderer.gone', { reason: details.reason, exitCode: details.exitCode })
    if (details.reason !== 'clean-exit') void reportDesktopError('desktop.renderer.gone', undefined,
      `RENDERER_${details.reason.toUpperCase().replace(/-/g, '_')}`)
  })

  mainWindow.once('ready-to-show', () => mainWindow?.show())
  mainWindow.on('closed', () => {
    disposeCaptureHandlers?.()
    disposeCaptureHandlers = null
    disposeClipboardHandlers?.()
    disposeClipboardHandlers = null
    disposeUpdateHandlers?.()
    disposeUpdateHandlers = null
    mainWindow = null
  })

  if (MAIN_WINDOW_VITE_DEV_SERVER_URL) {
    void mainWindow.loadURL(MAIN_WINDOW_VITE_DEV_SERVER_URL).catch((error: unknown) => {
      console.error('[error] desktop.window.load_failed', error)
      void reportDesktopError('desktop.window.load_failed', error)
    })
  } else {
    void mainWindow.loadFile(
      path.join(__dirname, `../renderer/${MAIN_WINDOW_VITE_NAME}/index.html`),
    ).catch((error: unknown) => {
      console.error('[error] desktop.window.load_failed', error)
      void reportDesktopError('desktop.window.load_failed', error)
    })
  }
}

let pendingInvite = invitationFromArgs(process.argv.slice(1))
let listening = false

function deliverInvite(): void {
  if (!mainWindow || !listening || !pendingInvite) return
  mainWindow.webContents.send('invite:open', pendingInvite)
  pendingInvite = undefined
}

function activateInvite(args: string[]): void {
  pendingInvite = invitationFromArgs(args) ?? pendingInvite
  if (!mainWindow && updates) createMainWindow()
  if (mainWindow?.isMinimized()) mainWindow.restore()
  mainWindow?.show()
  mainWindow?.focus()
  deliverInvite()
}

if (!app.requestSingleInstanceLock()) {
  app.quit()
} else {
  app.on('second-instance', (_event, args) => activateInvite(args))
  app.on('open-url', (event, url) => {
    event.preventDefault()
    activateInvite([url])
  })
  ipcMain.on('invite:ready', (event) => {
    if (event.senderFrame !== mainWindow?.webContents.mainFrame) return
    listening = true
    deliverInvite()
  })
  void app.whenReady().then(startDesktop).catch((error: unknown) => {
    console.error('[error] desktop.startup.failed', error)
    void reportDesktopError('desktop.startup.failed', error).finally(() => app.exit(1))
  })
}

function startDesktop(): void {
  void initializeDesktopTelemetry(app.getVersion())
  session.defaultSession.webRequest.onHeadersReceived((details, callback) => {
    callback({
      responseHeaders: {
        ...details.responseHeaders,
        'Content-Security-Policy': [
          "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: https://api.dicebear.com; media-src 'self' blob:; connect-src 'self' http://localhost:* ws://localhost:* https: wss:; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'",
        ],
      },
    })
  })

  updates = createAutoUpdates()
  createMainWindow()
  updates.start()
  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createMainWindow()
  })
}

process.on('uncaughtException', (error) => {
  console.error('[error] desktop.uncaught', error)
  void reportDesktopError('desktop.uncaught', error).finally(() => app.exit(1))
})
process.on('unhandledRejection', (reason) => {
  console.error('[error] desktop.unhandled_rejection', reason)
  void reportDesktopError('desktop.unhandled_rejection', reason)
})

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit()
})
