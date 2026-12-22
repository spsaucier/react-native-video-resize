# react-native-video-resize

Off-thread video resize and convert for React Native. This package sits beside [react-native-compressor](https://github.com/numandev1/react-native-compressor). It does not depend on that library, and it does not replace `Video.compress`.

`Video.resizeFile` reads a local H.264 or HEVC MP4 or MOV, or a VP9 WebM, writes an upright copy, and leaves the source file unchanged.

## Install

```sh
npm install react-native-video-resize
cd ios && pod install
```

The package is a Turbo Module. Use React Native 0.76 or newer with the New Architecture enabled. After installing, rebuild the native app.

## Usage

```ts
import { Video } from 'react-native-video-resize';

const result = await Video.resizeFile(
  '/path/to/clip.mp4',
  { maxWidth: 640, maxHeight: 640, format: 'mp4', quality: 80 },
  (progress) => {
    console.log(progress);
  },
);

// result.path    absolute path of the output, or the path you passed when status is "unchanged"
// result.width   display width of the returned video
// result.height  display height of the returned video
// result.status  "resized" | "converted" | "unchanged"
```

`file://` URLs are accepted, including percent-encoded ones. The path must resolve to an absolute filesystem path. Other URL schemes, such as `content://` and `ph://`, reject with `INVALID_PATH`.

### Options

| Option | Required | Default | Meaning |
| --- | --- | --- | --- |
| `maxWidth` | yes | | Integer pixel bound, at least 2. The output is never upscaled. |
| `maxHeight` | yes | | Integer pixel bound, at least 2. |
| `format` | no | `"mp4"` | `"mp4"` writes H.264 MP4, `"hevc"` writes HEVC MP4, `"webm"` writes VP9 WebM. |
| `quality` | no | `90` | Integer from 1 to 100. Higher keeps more detail. |

The progress callback receives a number from 0 to 1. A successful job ends with `1`.

### Result status

- `unchanged`: the display size already fits, the frame is already upright, and the codec already matches `format`. The original path is returned and no new file is written.
- `resized`: a new file was written and at least one output side differs from the upright source. This includes odd dimensions rounded down to even.
- `converted`: a new file was written at the same display size, because rotation was baked in or the codec or container changed.

Output dimensions are the upright size, scaled down to fit inside `maxWidth` by `maxHeight`, then floored to even pixels. Rotation metadata is applied to the pixels, and the output carries no rotation transform.

## Errors

Failures reject with a `ResizeFileError` whose `message` and `code` are one of:

`INVALID_OPTIONS`, `INVALID_PATH`, `FILE_NOT_FOUND`, `UNSUPPORTED_FORMAT`, `UNSUPPORTED_PLATFORM`, `DECODE_FAILED`, `ENCODE_FAILED`, `WRITE_FAILED`.

If the requested encoder is not available on the device, the call rejects with `UNSUPPORTED_FORMAT` and writes nothing.

## Platform backends

Work runs on a background serial queue. The JavaScript thread is not blocked.

- **iOS** uses AVFoundation (`AVAssetReader`, `AVMutableVideoComposition`, `AVAssetWriter`) and VideoToolbox encoder availability checks. Output files are written under `NSTemporaryDirectory()`. AVFoundation does not encode VP9 or write WebM, so `format: "webm"` rejects with `UNSUPPORTED_FORMAT` on iOS. VP9 decode depends on the OS and device; an unreadable input rejects with `UNSUPPORTED_FORMAT` or `DECODE_FAILED`.
- **Android** uses `MediaExtractor`, `MediaCodec`, and `MediaMuxer`. Encoder availability is checked with `MediaCodecList`. Output files are written under the app cache directory. VP9 and Opus support depends on the device codecs.

AAC audio is copied into MP4 and HEVC output when the source audio is already AAC. Opus audio is copied into WebM output when the source audio is already Opus. Otherwise audio is decoded and re-encoded to AAC or Opus. Creation date is copied on iOS when the source has one. Location metadata is not copied.

The caller owns the output file and should delete it when it is no longer needed.

## Performance

The benefit of running off-thread is responsiveness, not a faster codec. The JS thread stays free for touches, state updates and animations while the video is processed, and decoded frames never pass through JavaScript.

This is a Linux host comparison of the same ffmpeg transcode called both ways (1080p H.264, 4 s, to 640x360, median of 9 runs):

| | Total time | JS thread busy | Missed 60 Hz frames |
| --- | ---: | ---: | ---: |
| Off-thread | 1187 ms | 20 ms | 0 |
| Synchronous, on the JS thread | 1146 ms | 1146 ms | 67 |

Node's main thread stands in for the JS thread here. These are not iOS or Android timings, and no device was measured. See [docs/performance.md](./docs/performance.md) for the method, 4K and per-frame JavaScript results, limits, and how to measure on a device.

## Behavior and limits

- `quality` maps to an average encoder bitrate between 200 kbps and 20 Mbps, based on output size and frame rate.
- Jobs run one at a time. A job that makes no codec progress for about 60 seconds fails with `ENCODE_FAILED`. There is no cancel call.
- Android converts frames on the CPU, so large videos take noticeably longer than on iOS.
- When Android re-encodes audio, sources with more than two channels reject with `UNSUPPORTED_FORMAT`. iOS mixes them down to stereo.
- HDR video is written as 8-bit and is not tone mapped by this package.
- Android `MediaMuxer` does not write a source creation date.

## Differences from react-native-compressor

`Video.compress` in react-native-compressor returns a path and uses `maxSize` as a single bound. `Video.resizeFile` takes separate width and height bounds, can change codec, and returns the output size and status. Use compressor when you want its compression presets. Use this package when you want an explicit resize or container conversion.

## License

MIT. See [LICENSE](./LICENSE).
