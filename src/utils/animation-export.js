import JSZip from 'jszip'
import { Output, WebMOutputFormat, BufferTarget, CanvasSource, AudioBufferSource, Quality, canEncodeVideo } from 'mediabunny'
import { GIFEncoder, quantize, applyPalette } from 'gifenc'
import { getWebMTargetBitrate } from './webm-export-settings.js'

const GIF_BAYER_8 = [
  0, 48, 12, 60, 3, 51, 15, 63,
  32, 16, 44, 28, 35, 19, 47, 31,
  8, 56, 4, 52, 11, 59, 7, 55,
  40, 24, 36, 20, 43, 27, 39, 23,
  2, 50, 14, 62, 1, 49, 13, 61,
  34, 18, 46, 30, 33, 17, 45, 29,
  10, 58, 6, 54, 9, 57, 5, 53,
  42, 26, 38, 22, 41, 25, 37, 21,
]

function applyGifDithering(rgba, width, height, transparent) {
  // gifenc intentionally does not dither. A low-amplitude, fixed 8x8
  // ordered pattern breaks up visible color bands without temporal noise.
  for (let y = 0; y < height; y++) {
    const row = y * width * 4
    const matrixRow = (y & 7) * 8
    for (let x = 0; x < width; x++) {
      const offset = row + x * 4
      if (transparent && rgba[offset + 3] < 128) continue
      const threshold = GIF_BAYER_8[matrixRow + (x & 7)]
      const adjustment = ((threshold + 0.5) / 64 - 0.5) * 8
      rgba[offset] = Math.max(0, Math.min(255, rgba[offset] + adjustment))
      rgba[offset + 1] = Math.max(0, Math.min(255, rgba[offset + 1] + adjustment * 0.5))
      rgba[offset + 2] = Math.max(0, Math.min(255, rgba[offset + 2] + adjustment))
    }
  }
}

function downloadBlob(blob, filename) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 60000)
}

export async function exportRenderedAnimation(options) {
  const { renderFrame, format = 'webm', transparent = false, filename = 'BD2_Animation', onProgress } = options
  const width = Math.round(Number(options.width) || 1280)
  const height = Math.round(Number(options.height) || 720)
  const requestedFps = Math.round(Number(options.fps) || (format === 'gif' ? 30 : 60))
  const allowedFps = format === 'gif' ? [24, 30, 50] : [24, 30, 60]
  const fps = allowedFps.includes(requestedFps) ? requestedFps : (format === 'gif' ? 30 : 60)
  const fullDuration = Number(options.duration)
  if (!Number.isFinite(fullDuration) || fullDuration <= 0) throw new Error('The selected animation has no exportable duration.')
  if (!['frames', 'webm', 'gif'].includes(format)) throw new Error('Unsupported animation export format.')
  if (width < 1 || height < 1 || width > 12000 || height > 12000 || width * height > 40000000) throw new Error('Animation resolution must not exceed 12000 px per side or 40 megapixels.')

  const requestedStart = Number(options.startTime)
  const requestedEnd = Number(options.endTime)
  const startTime = Math.max(0, Math.min(fullDuration, Number.isFinite(requestedStart) ? requestedStart : 0))
  const endTime = Math.max(startTime, Math.min(fullDuration, Number.isFinite(requestedEnd) ? requestedEnd : fullDuration))
  const duration = endTime - startTime
  if (duration < 1 / fps - 1e-7) throw new Error('Select an export range of at least one frame.')
  const totalFrames = format === 'gif'
    ? Math.max(1, Math.round(duration * fps))
    : Math.max(1, Math.ceil(duration * fps - 1e-7))
  const canvas = document.createElement('canvas')
  canvas.width = width
  canvas.height = height
  const context = canvas.getContext('2d', { willReadFrequently: format === 'gif' })
  if (!context) throw new Error('Could not create an animation export canvas.')

  const draw = async (frame, time = startTime + frame / fps) => {
    const source = await renderFrame(Math.min(endTime, time))
    if (!source || !source.width || !source.height) throw new Error('The animation renderer returned an empty frame.')

    context.clearRect(0, 0, width, height)
    if (!transparent) {
      context.fillStyle = '#171720'
      context.fillRect(0, 0, width, height)
    }
    const scale = Math.min(width / source.width, height / source.height)
    const w = source.width * scale
    const h = source.height * scale
    context.imageSmoothingEnabled = true
    context.imageSmoothingQuality = 'high'
    context.drawImage(source, (width - w) / 2, (height - h) / 2, w, h)
  }

  try {
    if (format === 'frames') {
      const zip = new JSZip()
      for (let frame = 0; frame < totalFrames; frame++) {
        await draw(frame)
        const blob = await new Promise((resolve, reject) => canvas.toBlob(value => value ? resolve(value) : reject(new Error('Could not encode animation frame.')), 'image/png'))
        zip.file('frame_' + String(frame).padStart(4, '0') + '.png', blob)
        onProgress?.((frame + 1) / totalFrames)
        if (frame % 4 === 3) await new Promise(resolve => requestAnimationFrame(resolve))
      }
      downloadBlob(await zip.generateAsync({ type: 'blob' }), filename + '_frames.zip')
    } else if (format === 'webm') {
      const targetBitrate = getWebMTargetBitrate(width, height, fps)
      const quality = new Quality({ bitrate: targetBitrate })
      const alpha = transparent ? 'keep' : 'discard'
      const encoding = { quality, alpha, latencyMode: 'quality' }
      let codec = null
      for (const candidate of ['vp9', 'vp8']) {
        if (await canEncodeVideo(candidate, { width, height, frameRate: fps, ...encoding })) {
          codec = candidate
          break
        }
      }
      if (!codec) throw new Error('This browser cannot encode WebM at the selected resolution and frame rate.')

      const directCanvas = options.directCanvas === true
      const firstCanvas = directCanvas ? await renderFrame(startTime) : canvas
      if (!firstCanvas || !firstCanvas.width || !firstCanvas.height) throw new Error('The animation renderer returned an empty export canvas.')
      if (directCanvas && (firstCanvas.width !== width || firstCanvas.height !== height)) throw new Error('The export renderer returned a canvas with an unexpected resolution.')
      const target = new BufferTarget()
      const output = new Output({ format: new WebMOutputFormat(), target })
      try {
        const source = new CanvasSource(firstCanvas, { codec, ...encoding })
        output.addVideoTrack(source, { frameRate: fps })
        const audioSource = options.audioBuffer
          ? new AudioBufferSource({ codec: 'opus', quality: new Quality({ bitrate: 128_000 }) })
          : null
        if (audioSource) output.addAudioTrack(audioSource)
        await output.start()
        for (let frame = 0; frame < totalFrames; frame++) {
          if (directCanvas) {
            if (frame > 0) await renderFrame(Math.min(endTime, startTime + frame / fps))
          } else {
            await draw(frame)
          }
          await source.add(frame / fps, 1 / fps)
          onProgress?.((frame + 1) / totalFrames)
          if (frame % 5 === 4) await new Promise(resolve => requestAnimationFrame(resolve))
        }
        if (audioSource) {
          await audioSource.add(options.audioBuffer)
          audioSource.close()
        }
        await output.finalize()
        if (!target.buffer) throw new Error('WebM encoding did not produce a video file.')
        downloadBlob(new Blob([target.buffer], { type: 'video/webm' }), filename + '.webm')
      } finally {
        if (output.state !== 'finalized' && output.state !== 'canceled') {
          await output.cancel().catch(() => {})
        }
      }
    } else {
      // GIF stores at most 256 opaque colors and has no partial alpha. Build
      // one shared palette from a bounded set of frames to prevent temporal
      // color shifts, then render the animation again for final encoding.
      const sampleCanvas = document.createElement('canvas')
      // A very small palette sample misses much of the fine color variation
      // in character artwork. Sample at up to 320 px while keeping total sample
      // memory bounded for large output resolutions and long animations.
      const sampleScale = Math.min(1, 480 / Math.max(width, height))
      const sampleWidth = Math.max(1, Math.round(width * sampleScale))
      const sampleHeight = Math.max(1, Math.round(height * sampleScale))
      sampleCanvas.width = sampleWidth
      sampleCanvas.height = sampleHeight
      const sampleContext = sampleCanvas.getContext('2d', { willReadFrequently: true })
      if (!sampleContext) throw new Error('Could not create the GIF palette sampling canvas.')

      const samplePixelsPerFrame = sampleWidth * sampleHeight
      const maxPaletteFrames = Math.max(1, Math.min(totalFrames, 120, Math.floor(8000000 / samplePixelsPerFrame)))
      const sampleFrameCount = maxPaletteFrames
      const sampleBuffer = new Uint8Array(samplePixelsPerFrame * sampleFrameCount * 4)
      let sampleLength = 0

      try {
        sampleContext.imageSmoothingEnabled = true
        sampleContext.imageSmoothingQuality = 'high'
        for (let sampled = 0; sampled < sampleFrameCount; sampled++) {
          // Evenly distribute samples over the full timeline, including its
          // final frame, rather than always sampling from the beginning.
          const frame = sampleFrameCount === 1
            ? 0
            : Math.round(sampled * (totalFrames - 1) / (sampleFrameCount - 1))
          await draw(frame, startTime + frame * duration / totalFrames)
          sampleContext.clearRect(0, 0, sampleWidth, sampleHeight)
          sampleContext.drawImage(canvas, 0, 0, sampleWidth, sampleHeight)
          const sample = sampleContext.getImageData(0, 0, sampleWidth, sampleHeight).data
          for (let pixel = 0; pixel < samplePixelsPerFrame; pixel++) {
            const offset = pixel * 4
            if (transparent && sample[offset + 3] < 128) continue
            sampleBuffer[sampleLength++] = sample[offset]
            sampleBuffer[sampleLength++] = sample[offset + 1]
            sampleBuffer[sampleLength++] = sample[offset + 2]
            sampleBuffer[sampleLength++] = 255
          }
          onProgress?.(0.35 * (sampled + 1) / sampleFrameCount)
          if (sampled % 2 === 1) await new Promise(resolve => requestAnimationFrame(resolve))
        }

        // Keep a compact shared palette as a temporal color anchor, then
        // refine each frame with its own local palette. This preserves recurring
        // character colors while recovering frame-specific highlights/shading.
        const globalPaletteColors = sampleLength
          ? quantize(sampleBuffer.subarray(0, sampleLength), 64, { format: 'rgb565' })
          : [[0, 0, 0]]
        const encoder = GIFEncoder({ initialCapacity: Math.max(1 << 16, Math.min(1 << 22, width * height)) })

        for (let frame = 0; frame < totalFrames; frame++) {
          const frameStartCs = Math.round(frame * duration * 100 / totalFrames)
          const frameEndCs = Math.round((frame + 1) * duration * 100 / totalFrames)
          await draw(frame, startTime + frame * duration / totalFrames)

          sampleContext.clearRect(0, 0, sampleWidth, sampleHeight)
          sampleContext.drawImage(canvas, 0, 0, sampleWidth, sampleHeight)
          const frameSample = sampleContext.getImageData(0, 0, sampleWidth, sampleHeight).data
          const opaqueFrameSample = new Uint8Array(samplePixelsPerFrame * 4)
          let opaqueSampleLength = 0
          for (let pixel = 0; pixel < samplePixelsPerFrame; pixel++) {
            const offset = pixel * 4
            if (transparent && frameSample[offset + 3] < 128) continue
            opaqueFrameSample[opaqueSampleLength++] = frameSample[offset]
            opaqueFrameSample[opaqueSampleLength++] = frameSample[offset + 1]
            opaqueFrameSample[opaqueSampleLength++] = frameSample[offset + 2]
            opaqueFrameSample[opaqueSampleLength++] = 255
          }

          const localColorBudget = Math.max(1, (transparent ? 255 : 256) - globalPaletteColors.length)
          const localPaletteColors = opaqueSampleLength
            ? quantize(opaqueFrameSample.subarray(0, opaqueSampleLength), localColorBudget, { format: 'rgb565' })
            : []
          const paletteColors = [...globalPaletteColors, ...localPaletteColors].slice(0, transparent ? 255 : 256)
          const palette = transparent ? [[0, 0, 0], ...paletteColors] : paletteColors

          const image = context.getImageData(0, 0, width, height)
          applyGifDithering(image.data, width, height, transparent)
          const mapped = applyPalette(image.data, paletteColors, 'rgb565')
          let indexed = mapped

          if (transparent) {
            indexed = new Uint8Array(width * height)
            for (let pixel = 0; pixel < width * height; pixel++) {
              const offset = pixel * 4
              indexed[pixel] = image.data[offset + 3] < 128 ? 0 : mapped[pixel] + 1
            }
          }

          // GIF delays are stored in 10 ms units. Quantize cumulative
          // timestamps, not each frame independently, so rounding error does
          // not accumulate and the final frame never becomes a tiny remainder.
          const delay = Math.max(2, frameEndCs - frameStartCs) * 10
          const frameOptions = {
            delay,
            palette,
            dispose: transparent ? 2 : 1,
            ...(transparent ? { transparent: true, transparentIndex: 0 } : {})
          }
          if (frame === 0) {
            encoder.writeFrame(indexed, width, height, { ...frameOptions, repeat: 0 })
          } else {
            // A local color table lets this frame use its adaptive palette.
            encoder.writeFrame(indexed, width, height, frameOptions)
          }

          onProgress?.(0.35 + 0.65 * (frame + 1) / totalFrames)
          if (frame % 2 === 1) await new Promise(resolve => requestAnimationFrame(resolve))
        }

        encoder.finish()
        downloadBlob(new Blob([encoder.bytes()], { type: 'image/gif' }), filename + '.gif')
      } finally {
        sampleCanvas.width = 0
        sampleCanvas.height = 0
      }
    }
    onProgress?.(1)
  } finally {
    canvas.width = 0
    canvas.height = 0
  }
}
