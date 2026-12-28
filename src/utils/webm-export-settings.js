const MIN_WEBM_BITRATE = 10_000_000
const MAX_WEBM_BITRATE = 80_000_000
const TARGET_BITS_PER_PIXEL_FRAME = 0.08

export function getWebMTargetBitrate(width, height, fps) {
  const frameWidth = Math.round(Number(width))
  const frameHeight = Math.round(Number(height))
  const frameRate = Math.round(Number(fps))
  if (!Number.isFinite(frameWidth) || !Number.isFinite(frameHeight) || !Number.isFinite(frameRate) ||
      frameWidth < 1 || frameHeight < 1 || frameRate < 1) {
    throw new Error('A valid resolution and frame rate are required for WebM export.')
  }

  const pixelRate = frameWidth * frameHeight * frameRate
  const target = Math.round(pixelRate * TARGET_BITS_PER_PIXEL_FRAME)
  return Math.min(MAX_WEBM_BITRATE, Math.max(MIN_WEBM_BITRATE, target))
}
