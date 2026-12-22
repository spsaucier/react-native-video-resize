package com.videoresize

/** Streaming linear resampler for interleaved 16-bit little-endian PCM. */
internal class PcmResampler(
  private val inRate: Int,
  private val outRate: Int,
  private val channels: Int,
) {
  private val previous = IntArray(channels)
  private var hasPrevious = false

  // Position of the next output frame in units of 1 / outRate input frames.
  // Frame 0 is `previous` once a chunk has been consumed.
  private var position = 0L

  fun process(input: ByteArray): ByteArray {
    val frames = input.size / (channels * 2)
    if (frames == 0) return ByteArray(0)
    val lead = if (hasPrevious) 1 else 0
    val last = frames + lead - 1

    fun sample(frame: Int, channel: Int): Int {
      if (frame < lead) return previous[channel]
      val i = ((frame - lead) * channels + channel) * 2
      return (input[i].toInt() and 0xff) or (input[i + 1].toInt() shl 8)
    }

    val end = last.toLong() * outRate
    val count = if (position < end) ((end - position + inRate - 1) / inRate).toInt() else 0
    val out = ByteArray(count * channels * 2)
    var o = 0
    repeat(count) {
      val frame = (position / outRate).toInt()
      val fraction = position % outRate
      for (channel in 0 until channels) {
        val a = sample(frame, channel)
        val b = sample(frame + 1, channel)
        val value = (a + (b - a) * fraction / outRate).toInt()
        out[o++] = value.toByte()
        out[o++] = (value shr 8).toByte()
      }
      position += inRate
    }

    for (channel in 0 until channels) previous[channel] = sample(last, channel)
    hasPrevious = true
    position -= end
    return out
  }
}
