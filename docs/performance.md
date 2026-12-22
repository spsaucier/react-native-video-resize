# Performance: off-thread resize compared with the JS thread

`Video.resizeFile` does not make a codec faster. It keeps the work, and the video frames, away from the React Native JS thread. The gain is an app that stays responsive during the resize.

**No iOS or Android device or emulator was used for the numbers on this page.** They come from a Linux host and show the effect of the threading design. They do not predict how long a resize takes on a phone. See [Measuring on a device](#measuring-on-a-device) to get those numbers for your app.

## Where the improvement is

| Area | Work on the JS thread | `Video.resizeFile` |
| --- | --- | --- |
| JS thread | Blocked for the whole job if the call is synchronous, or for each frame if JS converts pixels. Touch handlers, timers, state updates and JS-driven animations wait. | Validates the options, starts the job, then handles small progress events and one result. |
| Dropped frames | At 60 Hz a frame has 16.7 ms. Any longer block misses at least one JS frame. | No video work runs in that budget. Your own `onProgress` code does. |
| UI thread | Native scrolling and native-driven animations can continue, but anything waiting for JS stalls. Running the job on the UI thread instead would freeze all input and risk an Android ANR. | The transcode does not run on the UI thread. On iOS, each progress event and the final result pass briefly through the main queue. |
| Memory copies | Decoded frames have to enter JS and leave it again, by copy, by shared `ArrayBuffer`, or as base64 on a string-only channel. | Only the path, options, progress numbers and result cross. Decoded frames stay in native memory. |
| Decode and encode | React Native has no built-in JS video codec, so JS needs native codecs anyway. | Uses the platform codecs. The cost is the same work on another thread, not less work. |
| Concurrency | A synchronous job blocks everything after it. | Jobs wait in a serial background queue, one at a time. This limits peak memory and codec use, but several jobs do not finish sooner. |

### What it does not fix

- The work still uses CPU, memory bandwidth, battery and thermal headroom. On a busy or low-end device it can slow other threads indirectly.
- Android converts every frame on the CPU, on the background thread. It allocates new RGB and YUV arrays per frame, so garbage collection and CPU contention are the likeliest remaining sources of jank. iOS scales through AVFoundation and has no per-pixel loop in this package.
- Progress is emitted about once per video frame. An `onProgress` that calls `setState` every time puts work back on the JS thread. Throttle it, for example to whole percentages.

## Host measurements

### Method

- **Machine:** 8 vCPUs (1 thread per core) of an Intel Xeon under KVM, 16 GB RAM (16,386,408 kB), Debian 13, Linux 6.12.115.
- **Software:** ffmpeg 7.1.6 (libx264 `veryfast`), Node 24.24.0, Hermes CLI 0.12.0.
- **Stand-in for the JS thread:** the Node main thread, with a 60 Hz ticker running during each job.
- **Clips:** synthetic moving test pattern with noise and AAC audio, 30 fps.
  - 1080p: H.264, 1920x1080, 4 s, 120 frames, 13,956,526 bytes, resized to 640x360.
  - 4K: HEVC, 3840x2160, 2 s, 60 frames, 9,473,920 bytes, resized to 1280x720.
- **Output:** H.264 at the bitrate the package would use for `quality: 90`, audio copied.
- **Iterations:** 1 warm-up, then 9 runs for the native modes and 3 for the JS modes, one at a time in rotating order. Tables show medians.

The four modes:

- **Native, off-thread:** ffmpeg runs in another process and sends progress. This has the shape of `Video.resizeFile`.
- **Native, on-thread:** the same ffmpeg command, called synchronously.
- **JS pixels, on-thread:** ffmpeg decodes and encodes in other processes with async I/O. JS converts and scales each frame on the main thread, using a port of the package's Android conversion code.
- **JS pixels, worker:** the same JS in a worker thread, with one progress message per frame. Only the thread differs from the previous mode.

### Results

"JS busy" is how long the main thread was unavailable in total. "Longest stall" is the worst delay of a 60 Hz tick.

**1080p H.264, 4 s, to 640x360**

| Mode | Total time | JS busy | Longest stall | Missed 60 Hz frames |
| --- | ---: | ---: | ---: | ---: |
| Native, off-thread | 1187 ms | 20 ms | 8 ms | 0 |
| Native, on-thread | 1146 ms | 1146 ms | 1131 ms | 67 |
| JS pixels, worker | 4310 ms | 35 ms | 6 ms | 0 |
| JS pixels, on-thread | 3747 ms | 3259 ms | 56 ms | 59 |

**4K HEVC, 2 s, to 1280x720**

| Mode | Total time | JS busy | Longest stall | Missed 60 Hz frames |
| --- | ---: | ---: | ---: | ---: |
| Native, off-thread | 1308 ms | 16 ms | 11 ms | 0 |
| Native, on-thread | 1290 ms | 1290 ms | 1290 ms | 77 |
| JS pixels, worker | 9212 ms | 37 ms | 7 ms | 0 |
| JS pixels, on-thread | 8643 ms | 8023 ms | 191 ms | 394 |

- **Moving native work off the thread does not change total time in a meaningful way.** The small differences are within run-to-run noise. JS busy time falls from the whole job to 16–20 ms.
- **Doing pixel work in JS costs total time as well,** and moving it to a worker frees the main thread without making it faster.

The machine was shared with other work (median one-minute load average 8 to 12), so total times varied. For example, 1080p native ran in 700–1349 ms off-thread and 768–1426 ms on-thread. In the off-thread native runs, the worst case was 1 missed frame.

### Pixel conversion in Hermes

Node uses V8, which has a JIT compiler. React Native normally uses Hermes, which runs bytecode without one. This is the same conversion code on one synthetic frame, with no I/O (median of 9 frames, after 10 warm-up frames in V8 and 2 in Hermes):

| Frame | V8 | Hermes 0.12.0 |
| --- | ---: | ---: |
| 1280x720 to 640x360 | 11 ms | 249 ms |
| 1920x1080 to 640x360 | 20 ms | 416 ms |
| 3840x2160 to 1280x720 | 68 ms | 1685 ms |

Even the smallest case is far over 16.7 ms in Hermes, so the "JS pixels" rows above are optimistic for a React Native app. Hermes 0.12.0 is the standalone command-line build and is older than the engine in current React Native versions, whose results may differ.

### Moving frames in and out of JS

`Video.resizeFile` avoids this step. Median of 31 copies in Node, after 5 warm-ups:

| Decoded frame (YUV 4:2:0) | Size | One memory copy | base64 round trip |
| --- | ---: | ---: | ---: |
| 1280x720 | 1,382,400 bytes | 0.09 ms | 1.5 ms |
| 1920x1080 | 3,110,400 bytes | 0.22 ms | 1.0 ms |
| 3840x2160 | 12,441,600 bytes | 0.86 ms | 5.1 ms |

A single copy is cheap on this machine. It repeats for every frame: the 1080p clip moved 373,248,000 bytes into JS and the 4K clip 746,496,000 bytes. These times do not include React Native's own bridge or JSI overhead, which was not measured.

### What these numbers do and do not represent

They do show that a synchronous call blocks its thread for the whole job, that an asynchronous one does not, and that per-frame JS work exceeds the frame budget.

They do not represent the speed of either device backend:

- **Android** uses `MediaCodec`, often in hardware, with frame conversion on one CPU thread in Kotlin. The host uses software codecs and ffmpeg's optimised scaler across several server cores.
- **iOS** uses AVFoundation and VideoToolbox, typically with hardware codecs. Nothing on the host resembles that path.
- Thermal limits, memory pressure, UI-thread rendering and React Native event delivery are not modelled.
- The clips are synthetic. Camera footage compresses differently.

### Raw data and scripts

The scripts are in [`perf/`](../perf) and the raw output is in [`perf/results/`](../perf/results). Neither is included in the npm package.

| File | Contents |
| --- | --- |
| `transcode.json` | Every run of every mode, and the output checks |
| `transcode-summary.txt` | Medians for each mode |
| `kernel-v8.jsonl`, `kernel-hermes.jsonl` | Pixel conversion |
| `copy.jsonl` | Memory copy and base64 |
| `clips-ffprobe.json`, `environment.txt` | Inputs, machine and versions |

To repeat the run, which took about 4 minutes here and overwrites `perf/results/`:

```sh
HERMES=/path/to/hermes perf/run.sh /path/to/work-dir
```

It needs ffmpeg with libx264 and libx265, and Node. `HERMES` is optional; the binary is in the `hermes-engine-cli` npm package.

## Measuring on a device

Use a release build on a physical device, with a clip your users would really pick. Development builds and simulators give misleading times.

This helper records gaps between JS frames while a job runs. It has not been run on a device as part of this work.

```ts
import { Video } from 'react-native-video-resize';

async function measure(job: () => Promise<unknown>) {
  const gaps: number[] = [];
  let last = Date.now();
  let running = true;
  const tick = () => {
    const now = Date.now();
    gaps.push(now - last);
    last = now;
    if (running) requestAnimationFrame(tick);
  };
  requestAnimationFrame(tick);

  const start = Date.now();
  await job();
  const totalMs = Date.now() - start;
  // Let one more frame run so that a stall at the end is counted.
  await new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));
  running = false;

  return {
    totalMs,
    longestGapMs: Math.max(...gaps),
    slowFrames: gaps.filter((gap) => gap > 25).length, // more than 1.5 frames at 60 Hz
  };
}

const idle = await measure(() => new Promise<void>((resolve) => setTimeout(resolve, 3000)));
const resize = await measure(() =>
  Video.resizeFile(path, { maxWidth: 640, maxHeight: 640 }),
);
```

1. Discard one warm-up run, then take at least five of each and compare medians. Let the device cool between runs.
2. Compare `resize` with `idle`. Similar `longestGapMs` and `slowFrames` mean the JS thread stayed free.
3. Repeat while scrolling a list, and again with your real `onProgress` handler.
4. Check the UI thread separately, because this helper only sees the JS thread. On Android use a Perfetto trace or `adb shell dumpsys gfxinfo <package>`. On iOS use the Time Profiler and Animation Hitches instruments in Xcode.
5. Record the device, OS version, React Native version, and the clip's size, codec and duration with the result.

The package has no synchronous mode to compare against. For a rough on-thread reference, block JS in a `while` loop for the `totalMs` you measured. That reproduces the stall, not the codec work.
