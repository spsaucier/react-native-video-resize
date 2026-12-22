/*
 * Times one resize in four arrangements while a 60 Hz ticker runs on the main thread, which stands
 * in for the React Native JS thread. Usage: node transcode-bench.js <clips.json> <tmp dir> <out.json>
 */
const { spawn, spawnSync, execFileSync } = require('node:child_process');
const { Worker } = require('node:worker_threads');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { nativeArgs, exited, jsPipeline } = require('./pipeline.js');

const [clipsFile, tmp, outFile] = process.argv.slice(2);
const WARMUP = 1;
// The JS modes take far longer, vary less between runs, and give one kernel sample per frame.
const NATIVE_ITERATIONS = 9;
const JS_ITERATIONS = 3;
const FRAME_MS = 1000 / 60;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const median = (a) => {
  const s = a.slice().sort((x, y) => x - y);
  return s.length % 2 ? s[s.length >> 1] : (s[s.length / 2 - 1] + s[s.length / 2]) / 2;
};

/** Ticks once per 60 Hz frame. A frame is missed when its deadline passes with the thread busy. */
function startTicker() {
  let deadline = performance.now() + FRAME_MS;
  let stopped = false;
  const stats = { ticks: 0, missed: 0, longestStallMs: 0 };
  const tick = () => {
    const late = performance.now() - deadline;
    const skipped = Math.max(0, Math.floor(late / FRAME_MS));
    stats.ticks += 1;
    stats.missed += skipped;
    stats.longestStallMs = Math.max(stats.longestStallMs, late);
    deadline += (skipped + 1) * FRAME_MS;
    if (!stopped) setTimeout(tick, Math.max(0, deadline - performance.now()));
  };
  setTimeout(tick, FRAME_MS);
  return { stats, stop: () => { stopped = true; } };
}

const MODES = {
  // Shape of Video.resizeFile: start the work elsewhere, get progress events, await the result.
  async nativeOffThread(clip, out) {
    const args = nativeArgs(clip, out);
    const child = spawn('ffmpeg', args, { stdio: ['ignore', 'pipe', 'inherit'] });
    let events = 0;
    child.stdout.on('data', () => { events += 1; });
    await exited(child);
    return { progressEvents: events };
  },
  // The same native transcode called synchronously from JS.
  async nativeOnThread(clip, out) {
    const r = spawnSync('ffmpeg', nativeArgs(clip, out), { stdio: ['ignore', 'ignore', 'inherit'] });
    if (r.status !== 0) throw new Error('ffmpeg failed');
    return {};
  },
  // Per-frame pixel work in JS on the main thread; codecs stay in other processes and I/O is async.
  async jsOnThread(clip, out) {
    let events = 0;
    const r = await jsPipeline(clip, out, () => { events += 1; });
    return { ...r, progressEvents: events };
  },
  // Identical JS pipeline in a worker thread, with one progress message per frame.
  async jsOffThread(clip, out) {
    let events = 0;
    const worker = new Worker(path.join(__dirname, 'worker.js'), { workerData: { clip, out } });
    const r = await new Promise((resolve, reject) => {
      worker.on('error', reject);
      worker.on('message', (m) => { if (m.result) resolve(m.result); else events += 1; });
    });
    await worker.terminate();
    return { ...r, progressEvents: events };
  },
  async idle() {
    await sleep(1000);
    return {};
  },
};

async function measure(mode, clip) {
  const out = path.join(tmp, `out-${mode}.mp4`);
  await sleep(200);
  const ticker = startTicker();
  await sleep(100);
  const missedBefore = ticker.stats.missed;
  ticker.stats.longestStallMs = 0;
  const elu = performance.eventLoopUtilization();
  const t = performance.now();
  const { kernelMs, ...extra } = await MODES[mode](clip, out);
  const wallMs = performance.now() - t;
  const busy = performance.eventLoopUtilization(elu);
  await sleep(50); // Let the ticker observe a stall that lasted until the job finished.
  ticker.stop();
  return {
    wallMs, jsBusyMs: busy.active, longestStallMs: ticker.stats.longestStallMs,
    missedFrames: ticker.stats.missed - missedBefore,
    ...(kernelMs ? { kernelMedianMs: median(kernelMs), kernelMaxMs: Math.max(...kernelMs) } : {}),
    ...extra, loadavg1: os.loadavg()[0],
  };
}

function probe(file) {
  return execFileSync('ffprobe', ['-v', 'error', '-count_frames', '-show_entries',
    'stream=codec_name,width,height,nb_read_frames', '-of', 'json', file]).toString();
}

(async () => {
  const clips = JSON.parse(fs.readFileSync(clipsFile, 'utf8'));
  const results = [];
  for (const clip of clips) {
    const samples = Object.fromEntries(Object.keys(MODES).map((m) => [m, []]));
    for (let i = 0; i < WARMUP + NATIVE_ITERATIONS; i++) {
      // Rotate the order so that drift in machine load does not always hit the same mode.
      const names = Object.keys(MODES).filter((m) => !m.startsWith('js') || i < WARMUP + JS_ITERATIONS);
      for (let k = 0; k < names.length; k++) {
        const mode = names[(k + i) % names.length];
        const sample = await measure(mode, clip);
        if (i >= WARMUP) samples[mode].push(sample);
      }
    }
    for (const [mode, rows] of Object.entries(samples)) {
      const medians = {};
      for (const key of Object.keys(rows[0])) medians[key] = +median(rows.map((r) => r[key])).toFixed(2);
      const outputProbe = mode === 'idle' ? undefined : JSON.parse(probe(path.join(tmp, `out-${mode}.mp4`))).streams;
      results.push({ clip: clip.name, mode, iterations: rows.length, medians, outputProbe, samples: rows });
      console.log(clip.name, mode, `n=${rows.length}`, JSON.stringify(medians));
    }
  }
  fs.writeFileSync(outFile, JSON.stringify({ frameBudgetMs: FRAME_MS, warmup: WARMUP, clips: clips.map((c) => ({ ...c, path: path.basename(c.path) })), results }, null, 1));
})().catch((error) => { console.error(error); process.exit(1); });
