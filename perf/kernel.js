/*
 * JavaScript port of the per-frame CPU path in
 * android/src/main/java/com/videoresize/FrameConvert.kt:
 * limited-range 8-bit YUV 4:2:0 -> RGB -> bilinear scale -> YUV 4:2:0 (planar).
 * No rotation. Plain script so that both Node (V8) and the Hermes CLI can load it.
 */
function clamp(v) {
  return v < 0 ? 0 : v > 255 ? 255 : v;
}

function yuvToRgb(src, w, h) {
  const rgb = new Uint8Array(w * h * 3);
  const cw = w >> 1;
  const uBase = w * h;
  const vBase = uBase + cw * (h >> 1);
  let o = 0;
  for (let row = 0; row < h; row++) {
    const uvRow = (row >> 1) * cw;
    for (let col = 0; col < w; col++) {
      const c = src[row * w + col] - 16;
      const d = src[uBase + uvRow + (col >> 1)] - 128;
      const e = src[vBase + uvRow + (col >> 1)] - 128;
      rgb[o++] = clamp((298 * c + 409 * e + 128) >> 8);
      rgb[o++] = clamp((298 * c - 100 * d - 208 * e + 128) >> 8);
      rgb[o++] = clamp((298 * c + 516 * d + 128) >> 8);
    }
  }
  return rgb;
}

function scaleRgb(src, srcW, srcH, dstW, dstH) {
  if (srcW === dstW && srcH === dstH) return src;
  const dst = new Uint8Array(dstW * dstH * 3);
  const xRatio = dstW === 1 ? 0 : (srcW - 1) / (dstW - 1);
  const yRatio = dstH === 1 ? 0 : (srcH - 1) / (dstH - 1);
  for (let y = 0; y < dstH; y++) {
    const sy = y * yRatio;
    const y0 = sy | 0;
    const y1 = Math.min(srcH - 1, y0 + 1);
    const fy = sy - y0;
    for (let x = 0; x < dstW; x++) {
      const sx = x * xRatio;
      const x0 = sx | 0;
      const x1 = Math.min(srcW - 1, x0 + 1);
      const fx = sx - x0;
      const di = (y * dstW + x) * 3;
      for (let c = 0; c < 3; c++) {
        const p00 = src[(y0 * srcW + x0) * 3 + c];
        const p10 = src[(y0 * srcW + x1) * 3 + c];
        const p01 = src[(y1 * srcW + x0) * 3 + c];
        const p11 = src[(y1 * srcW + x1) * 3 + c];
        const top = p00 + (p10 - p00) * fx;
        const bot = p01 + (p11 - p01) * fx;
        dst[di + c] = clamp((top + (bot - top) * fy) | 0);
      }
    }
  }
  return dst;
}

function rgbToYuv(rgb, w, h) {
  const ySize = w * h;
  const out = new Uint8Array(ySize + ySize / 2);
  for (let i = 0, p = 0; i < ySize; i++, p += 3) {
    out[i] = clamp(((66 * rgb[p] + 129 * rgb[p + 1] + 25 * rgb[p + 2] + 128) >> 8) + 16);
  }
  let ui = ySize;
  let vi = ySize + ySize / 4;
  const stride = w * 3;
  for (let y = 0; y < h; y += 2) {
    for (let x = 0; x < w; x += 2) {
      const a = (y * w + x) * 3;
      const b = a + stride;
      const r = ((rgb[a] + rgb[a + 3] + rgb[b] + rgb[b + 3]) / 4) | 0;
      const g = ((rgb[a + 1] + rgb[a + 4] + rgb[b + 1] + rgb[b + 4]) / 4) | 0;
      const bl = ((rgb[a + 2] + rgb[a + 5] + rgb[b + 2] + rgb[b + 5]) / 4) | 0;
      out[ui++] = clamp(((-38 * r - 74 * g + 112 * bl + 128) >> 8) + 128);
      out[vi++] = clamp(((112 * r - 94 * g - 18 * bl + 128) >> 8) + 128);
    }
  }
  return out;
}

function convertFrame(yuv, srcW, srcH, dstW, dstH) {
  return rgbToYuv(scaleRgb(yuvToRgb(yuv, srcW, srcH), srcW, srcH, dstW, dstH), dstW, dstH);
}

if (typeof module !== 'undefined') module.exports = { convertFrame };
