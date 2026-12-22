/* Appended to kernel.js and run by both Node and Hermes; see run.sh. One frame at a time, no I/O. */
(function () {
  const log = typeof print === 'function' ? print : console.log;
  const engine = typeof HermesInternal !== 'undefined' ? 'hermes' : 'v8';
  // V8 needs a few frames to reach its optimised code; this Hermes has no JIT.
  const WARMUP = engine === 'v8' ? 10 : 2;
  const ITERATIONS = 9;
  const cases = [
    [1280, 720, 640, 360],
    [1920, 1080, 640, 360],
    [3840, 2160, 1280, 720],
  ];
  for (const [sw, sh, dw, dh] of cases) {
    const src = new Uint8Array((sw * sh * 3) / 2);
    for (let i = 0; i < src.length; i++) src[i] = 16 + ((i * 31 + (i >> 9)) % 220);
    const ms = [];
    let checksum = 0;
    for (let n = 0; n < WARMUP + ITERATIONS; n++) {
      const t = Date.now();
      const out = convertFrame(src, sw, sh, dw, dh);
      const dt = Date.now() - t;
      checksum = (checksum + out[n * 7]) | 0;
      if (n >= WARMUP) ms.push(dt);
    }
    const sorted = ms.slice().sort((a, b) => a - b);
    log(JSON.stringify({
      engine, src: sw + 'x' + sh, dst: dw + 'x' + dh, warmup: WARMUP, iterations: ITERATIONS,
      medianMs: sorted[ITERATIONS >> 1], minMs: sorted[0], maxMs: sorted[ITERATIONS - 1], checksum, samplesMs: ms,
    }));
  }
})();
