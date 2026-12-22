/* Cost of moving one decoded frame: a plain memory copy, and the base64 round trip that a
 * string-only channel needs. Node/V8 native implementations. */
const WARMUP = 5;
const ITERATIONS = 31;
const median = (a) => a.slice().sort((x, y) => x - y)[a.length >> 1];
for (const [w, h] of [[1280, 720], [1920, 1080], [3840, 2160]]) {
  const yuv = Buffer.alloc((w * h * 3) / 2);
  for (let i = 0; i < yuv.length; i++) yuv[i] = (i * 31) & 255;
  const dst = Buffer.alloc(yuv.length);
  const copy = [];
  const base64 = [];
  let chars = 0;
  for (let n = 0; n < WARMUP + ITERATIONS; n++) {
    let t = performance.now();
    yuv.copy(dst);
    const c = performance.now() - t;
    t = performance.now();
    const s = yuv.toString('base64');
    const back = Buffer.from(s, 'base64');
    const b = performance.now() - t;
    chars = s.length;
    if (back.length !== yuv.length) throw new Error('round trip failed');
    if (n >= WARMUP) { copy.push(c); base64.push(b); }
  }
  console.log(JSON.stringify({
    frame: `${w}x${h}`, yuvBytes: yuv.length, rgbBytes: w * h * 3, base64Chars: chars,
    warmup: WARMUP, iterations: ITERATIONS,
    copyMedianMs: +median(copy).toFixed(3), base64RoundTripMedianMs: +median(base64).toFixed(3),
    copySamplesMs: copy, base64SamplesMs: base64,
  }));
}
