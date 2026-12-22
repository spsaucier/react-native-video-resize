/* ffmpeg decode -> JS convertFrame -> ffmpeg encode. Runs on whichever thread calls it. */
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { convertFrame } = require('./kernel.js');

function encodeArgs(clip) {
  // Same average bitrate formula as the package at quality 90, one-second keyframe interval.
  const bitrate = Math.trunc(clip.outW * clip.outH * clip.fps * (0.04 + 0.9 * 0.16));
  return ['-c:v', 'libx264', '-preset', 'veryfast', '-pix_fmt', 'yuv420p', '-b:v', String(bitrate), '-g', String(clip.fps)];
}

function nativeArgs(clip, out) {
  return ['-hide_banner', '-loglevel', 'error', '-nostdin', '-y',
    '-progress', 'pipe:1', '-stats_period', '0.05', '-i', clip.path,
    '-vf', `scale=${clip.outW}:${clip.outH}:flags=bilinear`, ...encodeArgs(clip), '-c:a', 'copy', out];
}

function exited(child) {
  return new Promise((resolve, reject) => {
    child.on('error', reject);
    child.on('close', (code) => (code === 0 ? resolve() : reject(new Error(`ffmpeg exited with ${code}`))));
  });
}

async function jsPipeline(clip, out, onFrame) {
  const dec = spawn('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-nostdin', '-i', clip.path,
    '-map', '0:v:0', '-f', 'rawvideo', '-pix_fmt', 'yuv420p', 'pipe:1'], { stdio: ['ignore', 'pipe', 'inherit'] });
  const enc = spawn('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y',
    '-f', 'rawvideo', '-pix_fmt', 'yuv420p', '-s', `${clip.outW}x${clip.outH}`, '-r', String(clip.fps), '-i', 'pipe:0',
    '-i', clip.path, '-map', '0:v:0', '-map', '1:a:0', ...encodeArgs(clip), '-c:a', 'copy', out],
  { stdio: ['pipe', 'ignore', 'inherit'] });
  const finished = Promise.all([exited(dec), exited(enc)]);
  finished.catch(() => {});

  const frameBytes = (clip.w * clip.h * 3) / 2;
  const frame = new Uint8Array(frameBytes);
  let filled = 0;
  let frames = 0;
  const kernelMs = [];
  for await (const chunk of dec.stdout) {
    let at = 0;
    while (at < chunk.length) {
      const n = Math.min(chunk.length - at, frameBytes - filled);
      frame.set(chunk.subarray(at, at + n), filled);
      at += n;
      filled += n;
      if (filled === frameBytes) {
        const t = performance.now();
        const yuv = convertFrame(frame, clip.w, clip.h, clip.outW, clip.outH);
        kernelMs.push(performance.now() - t);
        filled = 0;
        frames += 1;
        onFrame(frames);
        if (!enc.stdin.write(yuv)) await once(enc.stdin, 'drain');
      }
    }
  }
  enc.stdin.end();
  await finished;
  return { frames, kernelMs, bytesIntoJs: frames * frameBytes };
}

module.exports = { nativeArgs, exited, jsPipeline };
