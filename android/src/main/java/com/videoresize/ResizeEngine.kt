package com.videoresize

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File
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
    if (!encoderAvailable(outFormat)) throw ResizeException("UNSUPPORTED_FORMAT")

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

    val outW = evenFloor(displayW * min(1.0, min(maxW.toDouble() / displayW, maxH.toDouble() / displayH)))
    val outH = evenFloor(displayH * min(1.0, min(maxW.toDouble() / displayW, maxH.toDouble() / displayH)))
    val status = if (outW != displayW || outH != displayH) "resized" else "converted"
    val outFile = uniqueOutput(outFormat)
    try {
      transcode(sourcePath, probe, outW, outH, outFormat, qualityInt, outFile, onProgress)
    } catch (error: ResizeException) {
      outFile.delete()
      throw error
    } catch (_: Exception) {
      outFile.delete()
      throw ResizeException("ENCODE_FAILED")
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
    val container = sniffContainer(path)
    val extractor = MediaExtractor()
    try {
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
        mime == "video/x-vnd.on2.vp9" && container == "webm" -> "vp9"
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
    } catch (_: Exception) {
      throw ResizeException("UNSUPPORTED_FORMAT")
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

      decoder = MediaCodec.createDecoderByType(probe.videoMime)
      val decoderFormat = videoExtractor.getTrackFormat(videoTrack)
      decoderFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
      try {
        decoder.configure(decoderFormat, null, null, 0)
      } catch (_: Exception) {
        decoder.configure(videoExtractor.getTrackFormat(videoTrack), null, null, 0)
      }
      decoder.start()
      var decoderOutput = decoder.outputFormat
      var fullRange = isFullRange(decoderOutput)

      val encoderMime = when (outFormat) {
        "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        "webm" -> "video/x-vnd.on2.vp9"
        else -> MediaFormat.MIMETYPE_VIDEO_AVC
      }
      val encoderName = findEncoder(encoderMime) ?: throw ResizeException("UNSUPPORTED_FORMAT")
      encoder = MediaCodec.createByCodecName(encoderName)
      val color = pickColorFormat(encoder.codecInfo, encoderMime)
      val encodeFormat = MediaFormat.createVideoFormat(encoderMime, outW, outH)
      encodeFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, color.format)
      encodeFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate(outW, outH, quality, outFormat, probe.frameRate))
      encodeFormat.setInteger(MediaFormat.KEY_FRAME_RATE, probe.frameRate)
      encodeFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
      encoder.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      encoder.start()

      val muxerFormat = if (outFormat == "webm") {
        MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
      } else {
        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
      }
      muxer = MediaMuxer(outFile.absolutePath, muxerFormat)
      if (probe.hasAudio) {
        audio = AudioPipe(path, outFormat)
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
      var lastProgressAt = SystemClock.elapsedRealtime()

      fun maybeStartMuxer() {
        if (muxerStarted) return
        val readyVideo = videoFormat ?: return
        if (audio != null && audio!!.outputFormat == null) return
        videoTrackOut = muxer!!.addTrack(readyVideo)
        if (audio != null) audioTrackOut = muxer!!.addTrack(audio!!.outputFormat!!)
        muxer!!.start()
        muxerStarted = true
        for (sample in pendingVideo) muxer!!.writeSampleData(videoTrackOut, sample.data, sample.info)
        pendingVideo.clear()
        for (sample in pendingAudio) muxer!!.writeSampleData(audioTrackOut, sample.data, sample.info)
        pendingAudio.clear()
      }

      fun writeVideo(sample: Sample) {
        if (muxerStarted) muxer!!.writeSampleData(videoTrackOut, sample.data, sample.info) else pendingVideo.add(sample)
      }

      fun writeAudio(sample: Sample) {
        if (muxerStarted) muxer!!.writeSampleData(audioTrackOut, sample.data, sample.info) else pendingAudio.add(sample)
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
            encoder!!.queueInputBuffer(index, 0, frame.size, heldPts, 0)
          } else {
            val buffer = encoder!!.getInputBuffer(index) ?: throw ResizeException("ENCODE_FAILED")
            buffer.clear()
            if (buffer.remaining() < frame.size) throw ResizeException("ENCODE_FAILED")
            buffer.put(frame)
            encoder!!.queueInputBuffer(index, 0, frame.size, heldPts, 0)
          }
        } else {
          encoder!!.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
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
            decoderOutput = decoder!!.outputFormat
            fullRange = isFullRange(decoderOutput)
            progressed = true
          } else if (outIndex >= 0) {
            progressed = true
            if (info.size > 0) {
              val image = decoder!!.getOutputImage(outIndex)
              val rgb = if (image != null) {
                val converted = FrameConvert.imageToRgb(image, fullRange)
                image.close()
                converted
              } else {
                val raw = decoder!!.getOutputBuffer(outIndex) ?: throw ResizeException("DECODE_FAILED")
                FrameConvert.bufferToRgb(raw, info.offset, info.size, decoderOutput, fullRange)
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

        audio?.let { pipe ->
          val before = pipe.outputFormat
          val sample = pipe.pull()
          if (pipe.outputFormat !== before) {
            maybeStartMuxer()
            progressed = true
          }
          if (sample != null) {
            writeAudio(sample)
            progressed = true
          }
        }

        if (!progressed) {
          if (SystemClock.elapsedRealtime() - lastProgressAt > 60_000) throw ResizeException("ENCODE_FAILED")
          Thread.sleep(2)
        } else {
          lastProgressAt = SystemClock.elapsedRealtime()
        }
      }

      audio?.finish()?.forEach { writeAudio(it) }
      maybeStartMuxer()
      if (!muxerStarted) throw ResizeException("ENCODE_FAILED")
      // Samples pulled during finish() after the muxer started are written immediately.
      // Samples pulled before start were queued in pendingAudio and flushed by maybeStartMuxer.
      muxer!!.stop()
    } finally {
      try { decoder?.stop() } catch (_: Exception) {}
      try { decoder?.release() } catch (_: Exception) {}
      try { encoder?.stop() } catch (_: Exception) {}
      try { encoder?.release() } catch (_: Exception) {}
      try { muxer?.release() } catch (_: Exception) {}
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

  private fun encoderAvailable(format: String): Boolean {
    val mime = when (format) {
      "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
      "webm" -> "video/x-vnd.on2.vp9"
      else -> MediaFormat.MIMETYPE_VIDEO_AVC
    }
    if (findEncoder(mime) == null) return false
    if (format == "webm" && findEncoder(MediaFormat.MIMETYPE_AUDIO_OPUS) == null) {
      // Opus copy does not need an encoder. Encoding is checked later only when the source audio is not Opus.
    }
    return true
  }

  private fun findEncoder(mime: String): String? {
    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    for (info in list.codecInfos) {
      if (!info.isEncoder) continue
      if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) return info.name
    }
    return null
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
      } catch (_: Exception) {
        0
      }
    }
    val retriever = MediaMetadataRetriever()
    return try {
      retriever.setDataSource(path)
      retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    } catch (_: Exception) {
      0
    } finally {
      if (android.os.Build.VERSION.SDK_INT >= 29) {
        retriever.release()
      }
    }
  }

  private fun readFrameRate(format: MediaFormat): Int {
    if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 30
    val fps = try {
      format.getInteger(MediaFormat.KEY_FRAME_RATE)
    } catch (_: Exception) {
      try {
        format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt()
      } catch (_: Exception) {
        30
      }
    }
    return if (fps > 0) fps else 30
  }

  private fun isFullRange(format: MediaFormat): Boolean {
    if (!format.containsKey(MediaFormat.KEY_COLOR_RANGE)) return false
    return try {
      format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
    } catch (_: Exception) {
      false
    }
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
  private inner class AudioPipe(path: String, private val outFormat: String) {
    private val extractor = MediaExtractor()
    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private val copy: Boolean
    var outputFormat: MediaFormat? = null
      private set
    private var inputDone = false
    private var decoderDone = false
    private var encoderDone = false
    private var extractorDone = false
    private val info = MediaCodec.BufferInfo()
    private var pendingPcm: ByteArray? = null
    private var pendingOffset = 0
    private var pendingPts = 0L
    private var pendingEos = false
    private var decoderEos = false
    private var encoderEosQueued = false
    private val targetMime: String
    private val sampleBytesHint: Int

    init {
      extractor.setDataSource(path)
      val track = firstTrack(extractor, "audio/") ?: throw ResizeException("DECODE_FAILED")
      extractor.selectTrack(track)
      val format = extractor.getTrackFormat(track)
      val mime = format.getString(MediaFormat.KEY_MIME) ?: throw ResizeException("DECODE_FAILED")
      copy = (outFormat != "webm" && mime == MediaFormat.MIMETYPE_AUDIO_AAC) ||
        (outFormat == "webm" && mime == MediaFormat.MIMETYPE_AUDIO_OPUS)
      targetMime = if (outFormat == "webm") MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_AAC
      val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
        format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
      } else {
        0
      }
      sampleBytesHint = max(64 * 1024, maxInput)
      if (copy) {
        outputFormat = format
      } else {
        if (findEncoder(targetMime) == null) throw ResizeException("UNSUPPORTED_FORMAT")
        decoder = MediaCodec.createDecoderByType(mime)
        decoder!!.configure(format, null, null, 0)
        decoder!!.start()
      }
    }

    private fun startEncoder(sampleRate: Int, channels: Int) {
      if (encoder != null) return
      if (channels < 1 || channels > 2 || sampleRate <= 0) throw ResizeException("UNSUPPORTED_FORMAT")
      encoder = MediaCodec.createEncoderByType(targetMime)
      val encodeFormat = MediaFormat.createAudioFormat(targetMime, sampleRate, channels)
      encodeFormat.setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
      if (targetMime == MediaFormat.MIMETYPE_AUDIO_AAC) {
        encodeFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      }
      encoder!!.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      encoder!!.start()
    }

    fun pull(): Sample? {
      if (copy) {
        if (extractorDone) return null
        val buffer = ByteBuffer.allocate(sampleBytesHint)
        val size = try {
          extractor.readSampleData(buffer, 0)
        } catch (_: Exception) {
          throw ResizeException("DECODE_FAILED")
        }
        if (size < 0) {
          extractorDone = true
          return null
        }
        val sampleInfo = MediaCodec.BufferInfo()
        val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
          MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
          0
        }
        sampleInfo.set(0, size, extractor.sampleTime, flags)
        buffer.position(0)
        buffer.limit(size)
        extractor.advance()
        return Sample(buffer, sampleInfo)
      }
      return pullTranscoded()
    }

    fun finish(): List<Sample> {
      val out = ArrayList<Sample>()
      val started = SystemClock.elapsedRealtime()
      while (SystemClock.elapsedRealtime() - started < 60_000) {
        val sample = pull()
        if (sample != null) {
          out.add(sample)
          continue
        }
        if (copy && extractorDone) break
        if (!copy && encoderDone) break
        Thread.sleep(2)
      }
      if (copy && !extractorDone) throw ResizeException("DECODE_FAILED")
      if (!copy && !encoderDone) throw ResizeException("ENCODE_FAILED")
      return out
    }

    fun release() {
      try { decoder?.stop() } catch (_: Exception) {}
      try { decoder?.release() } catch (_: Exception) {}
      try { encoder?.stop() } catch (_: Exception) {}
      try { encoder?.release() } catch (_: Exception) {}
      extractor.release()
    }

    private fun pullTranscoded(): Sample? {
      if (encoderDone) return null
      val dec = decoder!!
      val enc = encoder

      if (enc != null) {
        val encIndex = enc.dequeueOutputBuffer(info, 0)
        if (encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          outputFormat = enc.outputFormat
        } else if (encIndex >= 0) {
          val encoded = enc.getOutputBuffer(encIndex)
          var sample: Sample? = null
          if (encoded != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
            sample = copySample(encoded, info)
          }
          val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
          enc.releaseOutputBuffer(encIndex, false)
          if (eos) encoderDone = true
          if (sample != null) return sample
        }
      }

      if (decoderEos && pendingPcm == null && !encoderEosQueued) pendingEos = true
      if (enc != null && (pendingPcm != null || pendingEos)) {
        val inIndex = enc.dequeueInputBuffer(0)
        if (inIndex >= 0) {
          val buffer = enc.getInputBuffer(inIndex) ?: throw ResizeException("ENCODE_FAILED")
          buffer.clear()
          val pcm = pendingPcm
          val eos = pendingEos && pcm == null
          if (pcm != null) {
            val chunk = min(buffer.remaining(), pcm.size - pendingOffset)
            if (chunk <= 0) throw ResizeException("ENCODE_FAILED")
            buffer.put(pcm, pendingOffset, chunk)
            enc.queueInputBuffer(inIndex, 0, chunk, pendingPts, 0)
            pendingOffset += chunk
            if (pendingOffset >= pcm.size) {
              pendingPcm = null
              pendingOffset = 0
            }
          } else {
            enc.queueInputBuffer(inIndex, 0, 0, pendingPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            pendingEos = false
            encoderEosQueued = true
          }
        }
      }

      if (!inputDone && pendingPcm == null && !pendingEos) {
        val inIndex = dec.dequeueInputBuffer(0)
        if (inIndex >= 0) {
          val buffer = dec.getInputBuffer(inIndex) ?: throw ResizeException("DECODE_FAILED")
          val size = try {
            extractor.readSampleData(buffer, 0)
          } catch (_: Exception) {
            throw ResizeException("DECODE_FAILED")
          }
          if (size < 0) {
            dec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
          } else {
            dec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
            extractor.advance()
          }
        }
      }

      if (!decoderDone && pendingPcm == null && !pendingEos) {
        val outIndex = dec.dequeueOutputBuffer(info, 0)
        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          val decoded = dec.outputFormat
          val channels = if (decoded.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
          val sampleRate = if (decoded.containsKey(MediaFormat.KEY_SAMPLE_RATE)) decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
          startEncoder(sampleRate, channels)
        } else if (outIndex >= 0) {
          if (encoder == null) {
            val decoded = dec.outputFormat
            val channels = if (decoded.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val sampleRate = if (decoded.containsKey(MediaFormat.KEY_SAMPLE_RATE)) decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            startEncoder(sampleRate, channels)
          }
          if (info.size > 0) {
            val pcm = dec.getOutputBuffer(outIndex)
            if (pcm != null) {
              val bytes = ByteArray(info.size)
              pcm.position(info.offset)
              pcm.get(bytes)
              pendingPcm = bytes
              pendingOffset = 0
              pendingPts = info.presentationTimeUs
            }
          }
          val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
          dec.releaseOutputBuffer(outIndex, false)
          if (eos) {
            decoderDone = true
            decoderEos = true
          }
        }
      }
      return null
    }
  }
}
