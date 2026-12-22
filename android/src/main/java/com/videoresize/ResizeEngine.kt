package com.videoresize

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

internal data class ResizeOutcome(
  val path: String,
  val width: Int,
  val height: Int,
  val status: String,
)

internal class ResizeEngine(private val context: Context) {
  fun resize(
    path: String,
    maxWidth: Double,
    maxHeight: Double,
    format: String?,
    quality: Double?,
    onProgress: (Double) -> Unit,
  ): ResizeOutcome {
    val outFormat = parseFormat(format)
    val qualityInt = parseQuality(quality)
    if (!isFiniteInteger(maxWidth) || !isFiniteInteger(maxHeight) || maxWidth < 2.0 || maxHeight < 2.0) {
      throw ResizeException("INVALID_OPTIONS")
    }

    val sourcePath = normalizePath(path)
    val source = File(sourcePath)
    if (!source.exists()) throw ResizeException("FILE_NOT_FOUND")
    if (!source.isFile) throw ResizeException("INVALID_PATH")
    if (findEncoder(videoMimeFor(outFormat)) == null) throw ResizeException("UNSUPPORTED_FORMAT")

    val probe = probe(sourcePath)
    val swap = probe.rotation == 90 || probe.rotation == 270
    val displayW = if (swap) probe.storedH else probe.storedW
    val displayH = if (swap) probe.storedW else probe.storedH
    val maxW = maxWidth.toInt()
    val maxH = maxHeight.toInt()

    if (displayW <= maxW && displayH <= maxH && probe.rotation == 0 && codecMatches(probe.kind, outFormat)) {
      onProgress(1.0)
      return ResizeOutcome(path, displayW, displayH, "unchanged")
    }

    val scale = min(1.0, min(maxW.toDouble() / displayW, maxH.toDouble() / displayH))
    val outW = evenFloor(displayW * scale)
    val outH = evenFloor(displayH * scale)
    val status = if (outW != displayW || outH != displayH) "resized" else "converted"
    val outFile = uniqueOutput(outFormat)
    try {
      transcode(sourcePath, probe, outW, outH, outFormat, qualityInt, outFile, onProgress)
    } catch (error: Throwable) {
      outFile.delete()
      throw if (error is ResizeException) error else ResizeException("ENCODE_FAILED", error)
    }
    if (!outFile.isFile || outFile.length() <= 0L) {
      outFile.delete()
      throw ResizeException("WRITE_FAILED")
    }
    onProgress(1.0)
    return ResizeOutcome(outFile.absolutePath, outW, outH, status)
  }

  private data class Probe(
    val kind: String,
    val storedW: Int,
    val storedH: Int,
    val rotation: Int,
    val videoMime: String,
    val durationUs: Long,
    val frameRate: Int,
    val hasAudio: Boolean,
  )

  private data class ColorChoice(val format: Int, val semiPlanar: Boolean)

  private data class Sample(val data: ByteBuffer, val info: MediaCodec.BufferInfo)

  private fun probe(path: String): Probe {
    val extractor = MediaExtractor()
    try {
      val container = sniffContainer(path)
      extractor.setDataSource(path)
      var videoIndex = -1
      var hasAudio = false
      for (i in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
        if (videoIndex < 0 && mime.startsWith("video/")) videoIndex = i
        if (mime.startsWith("audio/")) hasAudio = true
      }
      if (videoIndex < 0) throw ResizeException("UNSUPPORTED_FORMAT")
      val video = extractor.getTrackFormat(videoIndex)
      val mime = video.getString(MediaFormat.KEY_MIME) ?: throw ResizeException("UNSUPPORTED_FORMAT")
      val kind = when {
        mime == MediaFormat.MIMETYPE_VIDEO_AVC && container == "mp4" -> "h264"
        mime == MediaFormat.MIMETYPE_VIDEO_HEVC && container == "mp4" -> "hevc"
        mime == MediaFormat.MIMETYPE_VIDEO_VP9 && container == "webm" -> "vp9"
        else -> throw ResizeException("UNSUPPORTED_FORMAT")
      }
      val width = video.getInteger(MediaFormat.KEY_WIDTH)
      val height = video.getInteger(MediaFormat.KEY_HEIGHT)
      if (width <= 0 || height <= 0) throw ResizeException("DECODE_FAILED")
      val rotationRaw = readRotation(video, path)
      val duration = if (video.containsKey(MediaFormat.KEY_DURATION)) video.getLong(MediaFormat.KEY_DURATION) else 0L
      val fps = readFrameRate(video)
      return Probe(kind, width, height, snapRotation(rotationRaw), mime, duration, fps, hasAudio)
    } catch (error: ResizeException) {
      throw error
    } catch (error: Exception) {
      throw ResizeException("UNSUPPORTED_FORMAT", error)
    } finally {
      extractor.release()
    }
  }

  private fun transcode(
    path: String,
    probe: Probe,
    outW: Int,
    outH: Int,
    outFormat: String,
    quality: Int,
    outFile: File,
    onProgress: (Double) -> Unit,
  ) {
    val videoExtractor = MediaExtractor()
    var decoder: MediaCodec? = null
    var encoder: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var audio: AudioPipe? = null
    try {
      videoExtractor.setDataSource(path)
      val videoTrack = firstTrack(videoExtractor, "video/") ?: throw ResizeException("UNSUPPORTED_FORMAT")
      videoExtractor.selectTrack(videoTrack)

      val sourceFormat = videoExtractor.getTrackFormat(videoTrack)
      decoder = createDecoder(probe.videoMime)
      val decoderFormat = videoExtractor.getTrackFormat(videoTrack)
      decoderFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
      try {
        decoder.configure(decoderFormat, null, null, 0)
      } catch (ignored: Exception) {
        // A failed configure() leaves the codec in the error state until it is reset.
        decoder.reset()
        decoder.configure(sourceFormat, null, null, 0)
      }
      decoder.start()

      val encoderMime = videoMimeFor(outFormat)
      val encoderName = findEncoder(encoderMime, outW, outH) ?: throw ResizeException("UNSUPPORTED_FORMAT")
      encoder = MediaCodec.createByCodecName(encoderName)
      val color = pickColorFormat(encoder.codecInfo, encoderMime)
      fun encodeFormat(): MediaFormat {
        val format = MediaFormat.createVideoFormat(encoderMime, outW, outH)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color.format)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate(outW, outH, quality, outFormat, probe.frameRate))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, probe.frameRate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        return format
      }
      try {
        encoder.configure(withSourceColor(encodeFormat(), sourceFormat), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      } catch (ignored: Exception) {
        encoder.reset()
        encoder.configure(encodeFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      }
      encoder.start()

      val muxerFormat = if (outFormat == "webm") {
        MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
      } else {
        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
      }
      muxer = try {
        MediaMuxer(outFile.absolutePath, muxerFormat)
      } catch (error: IOException) {
        throw ResizeException("WRITE_FAILED", error)
      }
      if (probe.hasAudio) {
        // Assigned before open() so the finally block releases it if open() throws.
        audio = AudioPipe(outFormat)
        audio.open(path)
      }

      val expected = estimateFrames(probe)
      var framesOut = 0
      var inputDone = false
      var decoderDone = false
      var encoderDone = false
      var videoFormat: MediaFormat? = null
      var videoTrackOut = -1
      var audioTrackOut = -1
      var muxerStarted = false
      val pendingVideo = ArrayList<Sample>()
      val pendingAudio = ArrayList<Sample>()
      var heldFrame: ByteArray? = null
      var heldPts = 0L
      var heldEos = false
      var decoderEos = false
      var encoderEosQueued = false
      val info = MediaCodec.BufferInfo()
      var lastVideoPts = 0L
      var lastProgressAt = SystemClock.uptimeMillis()

      fun maybeStartMuxer() {
        if (muxerStarted) return
        val readyVideo = videoFormat ?: return
        // An audio track that ends without producing a format has no samples; write video only.
        val readyAudio = audio?.outputFormat
        if (readyAudio == null && audio?.done == false) return
        videoTrackOut = muxer!!.addTrack(readyVideo)
        if (readyAudio != null) audioTrackOut = muxer!!.addTrack(readyAudio)
        muxer!!.start()
        muxerStarted = true
        for (sample in pendingVideo) muxer!!.writeSampleData(videoTrackOut, sample.data, sample.info)
        pendingVideo.clear()
        for (sample in pendingAudio) muxer!!.writeSampleData(audioTrackOut, sample.data, sample.info)
        pendingAudio.clear()
      }

      fun writeVideo(sample: Sample) {
        lastVideoPts = max(lastVideoPts, sample.info.presentationTimeUs)
        if (muxerStarted) muxer!!.writeSampleData(videoTrackOut, sample.data, sample.info) else pendingVideo.add(sample)
      }

      fun writeAudio(sample: Sample) {
        if (muxerStarted) muxer!!.writeSampleData(audioTrackOut, sample.data, sample.info) else pendingAudio.add(sample)
      }

      fun pumpAudio(): Boolean {
        val pipe = audio ?: return false
        if (pipe.done) return false
        val progressed = pipe.pump { writeAudio(it) }
        if (progressed) maybeStartMuxer()
        return progressed
      }

      fun checkStalled(progressed: Boolean) {
        if (Thread.interrupted()) throw ResizeException("ENCODE_FAILED")
        val now = SystemClock.uptimeMillis()
        if (progressed) {
          lastProgressAt = now
        } else {
          if (now - lastProgressAt > STALL_TIMEOUT_MS) throw ResizeException("ENCODE_FAILED")
          Thread.sleep(2)
        }
      }

      fun drainEncoder(): Boolean {
        var progressed = false
        while (true) {
          val encIndex = encoder!!.dequeueOutputBuffer(info, 0)
          when {
            encIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return progressed
            encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
              videoFormat = encoder!!.outputFormat
              maybeStartMuxer()
              progressed = true
            }
            encIndex >= 0 -> {
              progressed = true
              val encoded = encoder!!.getOutputBuffer(encIndex)
              if (encoded != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                writeVideo(copySample(encoded, info))
              }
              val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
              encoder!!.releaseOutputBuffer(encIndex, false)
              if (eos) {
                encoderDone = true
                return true
              }
            }
            else -> return progressed
          }
        }
      }

      fun tryQueueHeld(): Boolean {
        if (heldFrame == null && !heldEos) return true
        val index = encoder!!.dequeueInputBuffer(0)
        if (index < 0) return false
        val frame = heldFrame
        if (frame != null) {
          val image = encoder!!.getInputImage(index)
          if (image != null) {
            FrameConvert.writeYuvToImage(frame, outW, outH, color.semiPlanar, image)
            // The image can have row padding, so the used size can exceed width * height * 3 / 2.
            val size = encoder!!.getInputBuffer(index)?.capacity() ?: frame.size
            encoder!!.queueInputBuffer(index, 0, size, heldPts, 0)
          } else {
            val buffer = encoder!!.getInputBuffer(index) ?: throw ResizeException("ENCODE_FAILED")
            buffer.clear()
            if (buffer.remaining() < frame.size) throw ResizeException("ENCODE_FAILED")
            buffer.put(frame)
            encoder!!.queueInputBuffer(index, 0, frame.size, heldPts, 0)
          }
        } else {
          encoder!!.queueInputBuffer(index, 0, 0, heldPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        heldFrame = null
        heldEos = false
        return true
      }

      while (!encoderDone) {
        var progressed = false

        if (drainEncoder()) progressed = true
        if (encoderDone) break

        if (decoderEos && heldFrame == null && !encoderEosQueued) heldEos = true
        val queueingEos = heldEos && heldFrame == null
        if ((heldFrame != null || heldEos) && tryQueueHeld()) {
          if (queueingEos) encoderEosQueued = true
          progressed = true
        }

        if (!inputDone && heldFrame == null && !heldEos) {
          val inIndex = decoder!!.dequeueInputBuffer(0)
          if (inIndex >= 0) {
            progressed = true
            val buffer = decoder!!.getInputBuffer(inIndex) ?: throw ResizeException("DECODE_FAILED")
            val sampleSize = videoExtractor.readSampleData(buffer, 0)
            if (sampleSize < 0) {
              decoder!!.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              decoder!!.queueInputBuffer(inIndex, 0, sampleSize, videoExtractor.sampleTime, 0)
              videoExtractor.advance()
            }
          }
        }

        if (!decoderDone && heldFrame == null && !heldEos) {
          val outIndex = decoder!!.dequeueOutputBuffer(info, 0)
          if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            progressed = true
          } else if (outIndex >= 0) {
            progressed = true
            // MediaMuxer rejects negative timestamps, which edit lists can produce.
            if (info.size > 0 && info.presentationTimeUs >= 0) {
              val frameFormat = decoder!!.getOutputFormat(outIndex)
              val fullRange = isFullRange(frameFormat)
              val image = decoder!!.getOutputImage(outIndex)
              val rgb = if (image != null) {
                val converted = FrameConvert.imageToRgb(image, fullRange)
                image.close()
                converted
              } else {
                val raw = decoder!!.getOutputBuffer(outIndex) ?: throw ResizeException("DECODE_FAILED")
                FrameConvert.bufferToRgb(raw, info.offset, info.size, frameFormat, fullRange)
              }
              val rotated = FrameConvert.rotateRgb(rgb.first, rgb.second, rgb.third, probe.rotation)
              val scaled = FrameConvert.scaleRgb(rotated.first, rotated.second, rotated.third, outW, outH)
              heldFrame = FrameConvert.rgbToYuv420(scaled, outW, outH, color.semiPlanar)
              heldPts = info.presentationTimeUs
              framesOut += 1
              onProgress(min(0.999, framesOut.toDouble() / max(expected, framesOut).toDouble()))
            }
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            decoder!!.releaseOutputBuffer(outIndex, false)
            if (eos) {
              decoderDone = true
              decoderEos = true
            }
          }
        }

        // Keep audio near the video position so samples do not pile up in memory.
        val pipe = audio
        if (pipe != null && pipe.lastPts <= lastVideoPts + AUDIO_LEAD_US && pumpAudio()) progressed = true

        checkStalled(progressed)
      }

      while (audio?.done == false) checkStalled(pumpAudio())
      if (framesOut == 0) throw ResizeException("DECODE_FAILED")
      maybeStartMuxer()
      if (!muxerStarted) throw ResizeException("ENCODE_FAILED")
      try {
        muxer!!.stop()
      } catch (error: IllegalStateException) {
        throw ResizeException("WRITE_FAILED", error)
      }
    } finally {
      try { decoder?.stop() } catch (ignored: Exception) {}
      try { decoder?.release() } catch (ignored: Exception) {}
      try { encoder?.stop() } catch (ignored: Exception) {}
      try { encoder?.release() } catch (ignored: Exception) {}
      try { muxer?.release() } catch (ignored: Exception) {}
      audio?.release()
      videoExtractor.release()
    }
  }

  private fun pickColorFormat(info: MediaCodecInfo, mime: String): ColorChoice {
    val formats = info.getCapabilitiesForType(mime).colorFormats.toSet()
    if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
      return ColorChoice(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar, true)
    }
    if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)) {
      return ColorChoice(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar, false)
    }
    if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)) {
      return ColorChoice(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible, true)
    }
    throw ResizeException("ENCODE_FAILED")
  }

  private fun estimateFrames(probe: Probe): Int {
    if (probe.durationUs > 0 && probe.frameRate > 0) {
      return max(1, ((probe.durationUs / 1_000_000.0) * probe.frameRate).toInt())
    }
    return 1
  }

  private fun uniqueOutput(format: String): File {
    val ext = if (format == "webm") "webm" else "mp4"
    val dir = context.cacheDir ?: throw ResizeException("WRITE_FAILED")
    if (!dir.exists() && !dir.mkdirs()) throw ResizeException("WRITE_FAILED")
    return File(dir, "video-resize-${UUID.randomUUID()}.$ext")
  }

  private fun bitrate(width: Int, height: Int, quality: Int, format: String, fps: Int): Int {
    val bitsPerPixel = 0.04 + (quality / 100.0) * 0.16
    val codecFactor = if (format == "mp4") 1.0 else 0.7
    val raw = width.toDouble() * height.toDouble() * fps.toDouble() * bitsPerPixel * codecFactor
    return raw.toInt().coerceIn(200_000, 20_000_000)
  }

  private fun videoMimeFor(format: String): String = when (format) {
    "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
    "webm" -> MediaFormat.MIMETYPE_VIDEO_VP9
    else -> MediaFormat.MIMETYPE_VIDEO_AVC
  }

  private fun createDecoder(mime: String): MediaCodec = try {
    MediaCodec.createDecoderByType(mime)
  } catch (error: Exception) {
    throw ResizeException("DECODE_FAILED", error)
  }

  /**
   * Returns the first encoder for [mime]. With a size, an encoder that supports that size wins,
   * because hardware encoders often have a minimum size that software encoders do not.
   */
  private fun findEncoder(mime: String, width: Int = 0, height: Int = 0): String? {
    var fallback: String? = null
    for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
      if (!info.isEncoder) continue
      val type = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) } ?: continue
      if (width == 0 || height == 0) return info.name
      if (info.getCapabilitiesForType(type).videoCapabilities?.isSizeSupported(width, height) == true) return info.name
      if (fallback == null) fallback = info.name
    }
    return fallback
  }

  private fun codecMatches(kind: String, format: String): Boolean {
    return (format == "mp4" && kind == "h264") ||
      (format == "hevc" && kind == "hevc") ||
      (format == "webm" && kind == "vp9")
  }

  private fun parseFormat(format: String?): String {
    if (format.isNullOrEmpty()) return "mp4"
    if (format == "mp4" || format == "hevc" || format == "webm") return format
    throw ResizeException("INVALID_OPTIONS")
  }

  private fun parseQuality(quality: Double?): Int {
    if (quality == null) return 90
    if (!isFiniteInteger(quality) || quality < 1.0 || quality > 100.0) throw ResizeException("INVALID_OPTIONS")
    return quality.toInt()
  }

  private fun isFiniteInteger(value: Double): Boolean {
    return value.isFinite() && value == kotlin.math.floor(value)
  }

  private fun evenFloor(value: Double): Int {
    return max(2, 2 * kotlin.math.floor((value + 1e-9) / 2.0).toInt())
  }

  private fun readRotation(format: MediaFormat, path: String): Int {
    if (format.containsKey(MediaFormat.KEY_ROTATION)) {
      return try {
        format.getInteger(MediaFormat.KEY_ROTATION)
      } catch (ignored: Exception) {
        0
      }
    }
    val retriever = MediaMetadataRetriever()
    return try {
      retriever.setDataSource(path)
      retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    } catch (ignored: Exception) {
      0
    } finally {
      try { retriever.release() } catch (ignored: Exception) {}
    }
  }

  private fun readFrameRate(format: MediaFormat): Int {
    if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 30
    val fps = try {
      format.getInteger(MediaFormat.KEY_FRAME_RATE)
    } catch (ignored: Exception) {
      try {
        format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt()
      } catch (ignored: Exception) {
        30
      }
    }
    return if (fps > 0) fps else 30
  }

  private fun isFullRange(format: MediaFormat): Boolean {
    if (!format.containsKey(MediaFormat.KEY_COLOR_RANGE)) return false
    return try {
      format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
    } catch (ignored: Exception) {
      false
    }
  }

  /**
   * Tags the output with the source color standard. FrameConvert decodes and encodes with the same
   * matrix, so the output keeps the source's YUV coding, always in limited range.
   */
  private fun withSourceColor(target: MediaFormat, source: MediaFormat): MediaFormat {
    for (key in arrayOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER)) {
      if (source.containsKey(key)) target.setInteger(key, source.getInteger(key))
    }
    target.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
    return target
  }

  private fun snapRotation(value: Int): Int {
    val normalized = ((value % 360) + 360) % 360
    val candidates = intArrayOf(0, 90, 180, 270)
    var best = 0
    var bestDist = 360
    for (candidate in candidates) {
      val dist = min(kotlin.math.abs(normalized - candidate), 360 - kotlin.math.abs(normalized - candidate))
      if (dist < bestDist) {
        bestDist = dist
        best = candidate
      }
    }
    return if (bestDist > 45) 0 else best
  }

  private fun normalizePath(path: String): String {
    var value = path
    if (value.startsWith("file://")) {
      value = value.removePrefix("file://")
      if (value.startsWith("localhost/")) value = value.removePrefix("localhost")
      // File URLs are normally percent-encoded, but some callers only prepend "file://".
      if (value.contains('%') && !File(value).exists()) value = Uri.decode(value)
    }
    if (value.isEmpty() || !value.startsWith("/")) throw ResizeException("INVALID_PATH")
    return value
  }

  private fun sniffContainer(path: String): String {
    RandomAccessFile(path, "r").use { file ->
      val header = ByteArray(256)
      val read = file.read(header)
      if (read >= 4 && header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() && header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()) {
        val text = String(header, 0, read, Charsets.ISO_8859_1)
        if (text.contains("webm")) return "webm"
        throw ResizeException("UNSUPPORTED_FORMAT")
      }
      if (read >= 8 && String(header, 4, 4, Charsets.US_ASCII) == "ftyp") return "mp4"
    }
    throw ResizeException("UNSUPPORTED_FORMAT")
  }

  private fun firstTrack(extractor: MediaExtractor, prefix: String): Int? {
    for (i in 0 until extractor.trackCount) {
      val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
      if (mime.startsWith(prefix)) return i
    }
    return null
  }

  private fun copySample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Sample {
    val copy = ByteBuffer.allocate(info.size)
    val duplicate = buffer.duplicate()
    duplicate.position(info.offset)
    duplicate.limit(info.offset + info.size)
    copy.put(duplicate)
    copy.flip()
    val infoCopy = MediaCodec.BufferInfo()
    infoCopy.set(0, info.size, info.presentationTimeUs, info.flags)
    return Sample(copy, infoCopy)
  }

  /**
   * Copies source audio when the output container already accepts that codec.
   * Otherwise decodes and re-encodes to AAC (MP4/HEVC) or Opus (WebM).
   */
  private inner class AudioPipe(private val outFormat: String) {
    private val extractor = MediaExtractor()
    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var copyBuffer: ByteBuffer? = null
    private val targetMime =
      if (outFormat == "webm") MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_AAC
    private val info = MediaCodec.BufferInfo()

    private var inputDone = false
    private var decoderDone = false
    private var encoderEosQueued = false

    private var resampler: PcmResampler? = null
    private var encoderRate = 0
    private var frameBytes = 0
    private var pcm: ByteArray? = null
    private var pcmOffset = 0
    private var pcmPts = 0L

    var outputFormat: MediaFormat? = null
      private set

    /** Timestamp of the last sample handed to the muxer. */
    var lastPts = 0L
      private set

    /** True once every audio sample has been emitted. */
    var done = false
      private set

    fun open(path: String) {
      extractor.setDataSource(path)
      val track = firstTrack(extractor, "audio/") ?: throw ResizeException("DECODE_FAILED")
      extractor.selectTrack(track)
      val format = extractor.getTrackFormat(track)
      val mime = format.getString(MediaFormat.KEY_MIME) ?: throw ResizeException("DECODE_FAILED")
      if (mime == targetMime) {
        val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
          format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
          0
        }
        copyBuffer = ByteBuffer.allocateDirect(max(64 * 1024, maxInput))
        outputFormat = format
        return
      }
      if (findEncoder(targetMime) == null) throw ResizeException("UNSUPPORTED_FORMAT")
      val created = createDecoder(mime)
      decoder = created
      created.configure(format, null, null, 0)
      created.start()
    }

    /** Advances the pipe without blocking. Returns false when there was nothing to do. */
    fun pump(sink: (Sample) -> Unit): Boolean {
      if (done) return false
      val buffer = copyBuffer
      return if (buffer != null) pumpCopy(buffer, sink) else pumpTranscode(sink)
    }

    fun release() {
      try { decoder?.stop() } catch (ignored: Exception) {}
      try { decoder?.release() } catch (ignored: Exception) {}
      try { encoder?.stop() } catch (ignored: Exception) {}
      try { encoder?.release() } catch (ignored: Exception) {}
      extractor.release()
    }

    private fun emit(sample: Sample, sink: (Sample) -> Unit) {
      // MediaMuxer rejects negative timestamps, which AAC priming and edit lists can produce.
      if (sample.info.presentationTimeUs < 0) return
      lastPts = max(lastPts, sample.info.presentationTimeUs)
      sink(sample)
    }

    private fun readSample(buffer: ByteBuffer): Int = try {
      extractor.readSampleData(buffer, 0)
    } catch (error: Exception) {
      throw ResizeException("DECODE_FAILED", error)
    }

    private fun pumpCopy(buffer: ByteBuffer, sink: (Sample) -> Unit): Boolean {
      buffer.clear()
      val size = readSample(buffer)
      if (size < 0) {
        done = true
        return true
      }
      val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
        MediaCodec.BUFFER_FLAG_KEY_FRAME
      } else {
        0
      }
      info.set(0, size, extractor.sampleTime, flags)
      buffer.position(0)
      buffer.limit(size)
      emit(copySample(buffer, info), sink)
      extractor.advance()
      return true
    }

    private fun startEncoder(decoded: MediaFormat): MediaCodec {
      val channels = decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
      val sampleRate = decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE)
      if (channels !in 1..2 || sampleRate <= 0) throw ResizeException("UNSUPPORTED_FORMAT")
      // Opus encoders only accept these rates, so 44.1 kHz sources must be resampled.
      encoderRate = if (targetMime == MediaFormat.MIMETYPE_AUDIO_OPUS && sampleRate !in OPUS_SAMPLE_RATES) {
        48_000
      } else {
        sampleRate
      }
      if (encoderRate != sampleRate) resampler = PcmResampler(sampleRate, encoderRate, channels)
      frameBytes = channels * 2

      val created = MediaCodec.createEncoderByType(targetMime)
      encoder = created
      val encodeFormat = MediaFormat.createAudioFormat(targetMime, encoderRate, channels)
      encodeFormat.setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
      if (targetMime == MediaFormat.MIMETYPE_AUDIO_AAC) {
        encodeFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      }
      created.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      created.start()
      return created
    }

    private fun pumpTranscode(sink: (Sample) -> Unit): Boolean {
      var progressed = drainEncoder(sink)
      if (done) return true
      if (feedEncoder()) progressed = true
      if (pcm == null) {
        if (feedDecoder()) progressed = true
        if (drainDecoder()) progressed = true
      }
      return progressed
    }

    private fun drainEncoder(sink: (Sample) -> Unit): Boolean {
      val enc = encoder ?: return false
      val index = enc.dequeueOutputBuffer(info, 0)
      if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        outputFormat = enc.outputFormat
        return true
      }
      if (index < 0) return false
      val encoded = enc.getOutputBuffer(index)
      if (encoded != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
        emit(copySample(encoded, info), sink)
      }
      val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
      enc.releaseOutputBuffer(index, false)
      if (eos) done = true
      return true
    }

    private fun feedEncoder(): Boolean {
      val enc = encoder ?: return false
      val data = pcm
      if (data == null && (!decoderDone || encoderEosQueued)) return false
      val index = enc.dequeueInputBuffer(0)
      if (index < 0) return false
      if (data == null) {
        enc.queueInputBuffer(index, 0, 0, pcmPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        encoderEosQueued = true
        return true
      }
      val buffer = enc.getInputBuffer(index) ?: throw ResizeException("ENCODE_FAILED")
      buffer.clear()
      val room = min(buffer.remaining(), data.size - pcmOffset)
      val chunk = room - room % frameBytes
      if (chunk <= 0) throw ResizeException("ENCODE_FAILED")
      buffer.put(data, pcmOffset, chunk)
      enc.queueInputBuffer(index, 0, chunk, pcmPts, 0)
      pcmOffset += chunk
      pcmPts += (chunk / frameBytes) * 1_000_000L / encoderRate
      if (data.size - pcmOffset < frameBytes) pcm = null
      return true
    }

    private fun feedDecoder(): Boolean {
      if (inputDone) return false
      val dec = decoder!!
      val index = dec.dequeueInputBuffer(0)
      if (index < 0) return false
      val buffer = dec.getInputBuffer(index) ?: throw ResizeException("DECODE_FAILED")
      val size = readSample(buffer)
      if (size < 0) {
        dec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        inputDone = true
      } else {
        dec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
        extractor.advance()
      }
      return true
    }

    private fun drainDecoder(): Boolean {
      if (decoderDone) return false
      val dec = decoder!!
      val index = dec.dequeueOutputBuffer(info, 0)
      if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return true
      if (index < 0) return false
      val raw = dec.getOutputBuffer(index)
      if (raw != null && info.size > 0) {
        if (encoder == null) startEncoder(dec.getOutputFormat(index))
        val bytes = ByteArray(info.size)
        raw.position(info.offset)
        raw.get(bytes)
        val converted = resampler?.process(bytes) ?: bytes
        if (converted.size >= frameBytes) {
          pcm = converted
          pcmOffset = 0
          pcmPts = info.presentationTimeUs
        }
      }
      val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
      dec.releaseOutputBuffer(index, false)
      if (eos) {
        decoderDone = true
        // Nothing was decoded, so there is no encoder to drain.
        if (encoder == null) done = true
      }
      return true
    }
  }

  private companion object {
    const val STALL_TIMEOUT_MS = 60_000L
    const val AUDIO_LEAD_US = 1_000_000L
    val OPUS_SAMPLE_RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)
  }
}
