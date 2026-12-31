import type { CaptureResolution } from '../../../shared/capture'

export function screenEncodings(resolution: CaptureResolution): RTCRtpEncodingParameters[] {
  return [{ maxBitrate: resolution === '720p' ? 2_000_000 : 5_000_000, maxFramerate: 30 }]
}

export function screenDegradationPreference(resolution: CaptureResolution, userAgent: string): RTCDegradationPreference {
  // Chromium can stay below 720p for minutes when it prioritizes frame rate.
  return resolution === '720p' && /\b(?:Chrome|Chromium)\//.test(userAgent) ? 'maintain-resolution' : 'maintain-framerate'
}
