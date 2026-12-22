package com.videoresize

import android.media.Image
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

internal object FrameConvert {
  // ImageFormat.YCBCR_P010, which was added in API 31.
  private const val FORMAT_P010 = 54

  fun imageToRgb(image: Image, fullRange: Boolean): Triple<ByteArray, Int, Int> {
    val crop = image.cropRect
    val width = crop.width()
    val height = crop.height()
    if (width <= 0 || height <= 0 || image.planes.isEmpty()) throw ResizeException("DECODE_FAILED")

    val yPlane = image.planes[0]
    val chroma = chromaPlanes(image)
    // 10-bit decoders return little-endian 16-bit samples; the high byte is the 8-bit value.
    val high = if (image.format == FORMAT_P010) 1 else 0
    val rgb = ByteArray(width * height * 3)

    for (row in 0 until height) {
      val srcY = crop.top + row
      val srcUv = srcY / 2
      for (col in 0 until width) {
        val srcX = crop.left + col
        val y = yPlane.buffer.get(srcY * yPlane.rowStride + srcX * yPlane.pixelStride + high).toInt() and 0xff
        val uvX = srcX / 2
        val u = chroma.u.get(srcUv * chroma.uRow + uvX * chroma.uPixel + high).toInt() and 0xff
        val v = chroma.v.get(srcUv * chroma.vRow + uvX * chroma.vPixel + high).toInt() and 0xff
        writeRgb(rgb, (row * width + col) * 3, y, u, v, fullRange)
      }
    }
    return Triple(rgb, width, height)
  }

  fun bufferToRgb(
    buffer: ByteBuffer,
    offset: Int,
    size: Int,
    format: MediaFormat,
    fullRange: Boolean,
  ): Triple<ByteArray, Int, Int> {
    fun value(key: String, default: Int) = if (format.containsKey(key)) format.getInteger(key) else default
    val codedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
    val codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
    // MediaFormat.KEY_CROP_* constants need API 33, but the keys themselves are older.
    val left = value("crop-left", 0)
    val top = value("crop-top", 0)
    val width = value("crop-right", codedWidth - 1) - left + 1
    val height = value("crop-bottom", codedHeight - 1) - top + 1
    if (width <= 0 || height <= 0 || size <= 0) throw ResizeException("DECODE_FAILED")
    // Some codecs report 0 for these.
    val stride = max(codedWidth, value(MediaFormat.KEY_STRIDE, 0))
    val slice = max(codedHeight, value(MediaFormat.KEY_SLICE_HEIGHT, 0))
    val color = if (format.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
      format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
    } else {
      MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    }
    val data = ByteArray(size)
    val duplicate = buffer.duplicate()
    duplicate.position(offset)
    duplicate.limit(min(buffer.limit(), offset + size))
    duplicate.get(data)

    val ySize = stride * slice
    val rgb = ByteArray(width * height * 3)
    val planar = color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
      color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420PackedPlanar

    for (row in 0 until height) {
      for (col in 0 until width) {
        val yIndex = (top + row) * stride + left + col
        if (yIndex >= data.size) throw ResizeException("DECODE_FAILED")
        val y = data[yIndex].toInt() and 0xff
        val uvRow = (top + row) / 2
        val uvCol = (left + col) / 2
        val u: Int
        val v: Int
        if (planar) {
          val chromaStride = stride / 2
          val chromaSlice = slice / 2
          val uIndex = ySize + uvRow * chromaStride + uvCol
          val vIndex = ySize + chromaStride * chromaSlice + uvRow * chromaStride + uvCol
          if (vIndex >= data.size) throw ResizeException("DECODE_FAILED")
          u = data[uIndex].toInt() and 0xff
          v = data[vIndex].toInt() and 0xff
        } else {
          val uvIndex = ySize + uvRow * stride + uvCol * 2
          if (uvIndex + 1 >= data.size) throw ResizeException("DECODE_FAILED")
          u = data[uvIndex].toInt() and 0xff
          v = data[uvIndex + 1].toInt() and 0xff
        }
        writeRgb(rgb, (row * width + col) * 3, y, u, v, fullRange)
      }
    }
    return Triple(rgb, width, height)
  }

  fun rotateRgb(src: ByteArray, width: Int, height: Int, angle: Int): Triple<ByteArray, Int, Int> {
    if (angle == 0) return Triple(src, width, height)
    val outW = if (angle == 90 || angle == 270) height else width
    val outH = if (angle == 90 || angle == 270) width else height
    val dst = ByteArray(outW * outH * 3)
    for (y in 0 until height) {
      for (x in 0 until width) {
        val nx: Int
        val ny: Int
        when (angle) {
          90 -> {
            nx = height - 1 - y
            ny = x
          }
          180 -> {
            nx = width - 1 - x
            ny = height - 1 - y
          }
          270 -> {
            nx = y
            ny = width - 1 - x
          }
          else -> {
            nx = x
            ny = y
          }
        }
        val si = (y * width + x) * 3
        val di = (ny * outW + nx) * 3
        dst[di] = src[si]
        dst[di + 1] = src[si + 1]
        dst[di + 2] = src[si + 2]
      }
    }
    return Triple(dst, outW, outH)
  }

  fun scaleRgb(src: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): ByteArray {
    if (srcW == dstW && srcH == dstH) return src
    val dst = ByteArray(dstW * dstH * 3)
    val xRatio = if (dstW == 1) 0.0 else (srcW - 1).toDouble() / (dstW - 1).toDouble()
    val yRatio = if (dstH == 1) 0.0 else (srcH - 1).toDouble() / (dstH - 1).toDouble()
    for (y in 0 until dstH) {
      val sy = y * yRatio
      val y0 = sy.toInt()
      val y1 = min(srcH - 1, y0 + 1)
      val fy = sy - y0
      for (x in 0 until dstW) {
        val sx = x * xRatio
        val x0 = sx.toInt()
        val x1 = min(srcW - 1, x0 + 1)
        val fx = sx - x0
        val di = (y * dstW + x) * 3
        for (c in 0 until 3) {
          val p00 = src[(y0 * srcW + x0) * 3 + c].toInt() and 0xff
          val p10 = src[(y0 * srcW + x1) * 3 + c].toInt() and 0xff
          val p01 = src[(y1 * srcW + x0) * 3 + c].toInt() and 0xff
          val p11 = src[(y1 * srcW + x1) * 3 + c].toInt() and 0xff
          val top = p00 + (p10 - p00) * fx
          val bot = p01 + (p11 - p01) * fx
          dst[di + c] = clamp((top + (bot - top) * fy).toInt()).toByte()
        }
      }
    }
    return dst
  }

  fun rgbToYuv420(rgb: ByteArray, width: Int, height: Int, semiPlanar: Boolean): ByteArray {
    val ySize = width * height
    val out = ByteArray(ySize + ySize / 2)
    for (y in 0 until height) {
      for (x in 0 until width) {
        val i = (y * width + x) * 3
        val r = rgb[i].toInt() and 0xff
        val g = rgb[i + 1].toInt() and 0xff
        val b = rgb[i + 2].toInt() and 0xff
        out[y * width + x] = clamp(((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
      }
    }
    var uv = ySize
    var uIndex = ySize
    var vIndex = ySize + ySize / 4
    for (y in 0 until height step 2) {
      for (x in 0 until width step 2) {
        var r = 0
        var g = 0
        var b = 0
        for (dy in 0..1) {
          for (dx in 0..1) {
            val i = ((y + dy) * width + (x + dx)) * 3
            r += rgb[i].toInt() and 0xff
            g += rgb[i + 1].toInt() and 0xff
            b += rgb[i + 2].toInt() and 0xff
          }
        }
        r /= 4
        g /= 4
        b /= 4
        val u = clamp(((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)
        val v = clamp(((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)
        if (semiPlanar) {
          out[uv++] = u.toByte()
          out[uv++] = v.toByte()
        } else {
          out[uIndex++] = u.toByte()
          out[vIndex++] = v.toByte()
        }
      }
    }
    return out
  }

  fun writeYuvToImage(yuv: ByteArray, width: Int, height: Int, semiPlanar: Boolean, image: Image) {
    val yPlane = image.planes[0]
    for (row in 0 until height) {
      for (col in 0 until width) {
        val value = yuv[row * width + col]
        yPlane.buffer.put(row * yPlane.rowStride + col * yPlane.pixelStride, value)
      }
    }
    val chroma = chromaPlanes(image)
    val ySize = width * height
    for (row in 0 until height / 2) {
      for (col in 0 until width / 2) {
        val u: Byte
        val v: Byte
        if (semiPlanar) {
          val index = ySize + (row * width / 2 + col) * 2
          u = yuv[index]
          v = yuv[index + 1]
        } else {
          u = yuv[ySize + row * (width / 2) + col]
          v = yuv[ySize + ySize / 4 + row * (width / 2) + col]
        }
        chroma.u.put(row * chroma.uRow + col * chroma.uPixel, u)
        chroma.v.put(row * chroma.vRow + col * chroma.vPixel, v)
      }
    }
  }

  private data class Chroma(
    val u: ByteBuffer,
    val v: ByteBuffer,
    val uRow: Int,
    val vRow: Int,
    val uPixel: Int,
    val vPixel: Int,
  )

  private fun chromaPlanes(image: Image): Chroma {
    // YUV_420_888 and YCBCR_P010 images always have three planes.
    if (image.planes.size < 3) throw ResizeException("DECODE_FAILED")
    val u = image.planes[1]
    val v = image.planes[2]
    return Chroma(u.buffer, v.buffer, u.rowStride, v.rowStride, u.pixelStride, v.pixelStride)
  }

  private fun writeRgb(rgb: ByteArray, offset: Int, y: Int, u: Int, v: Int, fullRange: Boolean) {
    val r: Int
    val g: Int
    val b: Int
    if (fullRange) {
      val d = u - 128
      val e = v - 128
      r = clamp(y + ((359 * e) shr 8))
      g = clamp(y - ((88 * d + 183 * e) shr 8))
      b = clamp(y + ((454 * d) shr 8))
    } else {
      val c = y - 16
      val d = u - 128
      val e = v - 128
      r = clamp((298 * c + 409 * e + 128) shr 8)
      g = clamp((298 * c - 100 * d - 208 * e + 128) shr 8)
      b = clamp((298 * c + 516 * d + 128) shr 8)
    }
    rgb[offset] = r.toByte()
    rgb[offset + 1] = g.toByte()
    rgb[offset + 2] = b.toByte()
  }

  private fun clamp(value: Int): Int = max(0, min(255, value))
}
