package com.videoresize

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.WritableMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class VideoResizeModule(reactContext: ReactApplicationContext) :
  NativeVideoResizeSpec(reactContext) {

  private val executor = Executors.newSingleThreadExecutor()

  override fun resizeFile(path: String, options: ReadableMap, jobId: String, promise: Promise) {
    val maxWidth = if (options.hasKey("maxWidth")) options.getDouble("maxWidth") else Double.NaN
    val maxHeight = if (options.hasKey("maxHeight")) options.getDouble("maxHeight") else Double.NaN
    val format = if (options.hasKey("format") && !options.isNull("format")) options.getString("format") else null
    val quality = if (options.hasKey("quality") && !options.isNull("quality")) options.getDouble("quality") else null

    val job = Runnable {
      try {
        val result = ResizeEngine(reactApplicationContext).resize(
          path = path,
          maxWidth = maxWidth,
          maxHeight = maxHeight,
          format = format,
          quality = quality,
          onProgress = { progress -> emitProgress(jobId, progress) },
        )
        val map: WritableMap = Arguments.createMap()
        map.putString("path", result.path)
        map.putDouble("width", result.width.toDouble())
        map.putDouble("height", result.height.toDouble())
        map.putString("status", result.status)
        promise.resolve(map)
      } catch (error: ResizeException) {
        promise.reject(error.code, error.code, error)
      } catch (error: Throwable) {
        // Includes OutOfMemoryError, which would otherwise crash the app from the worker thread.
        promise.reject("ENCODE_FAILED", "ENCODE_FAILED", error)
      }
    }
    try {
      executor.execute(job)
    } catch (error: RejectedExecutionException) {
      promise.reject("ENCODE_FAILED", "ENCODE_FAILED", error)
    }
  }

  override fun invalidate() {
    // Interrupts the running job, which then releases its codecs and deletes its partial output.
    executor.shutdownNow()
    super.invalidate()
  }

  private fun emitProgress(jobId: String, progress: Double) {
    if (mEventEmitterCallback == null) return
    val payload = Arguments.createMap()
    payload.putString("jobId", jobId)
    payload.putDouble("progress", progress)
    emitOnProgress(payload)
  }

  companion object {
    const val NAME = NativeVideoResizeSpec.NAME
  }
}
