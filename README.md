# react-native-video-resize

Off-thread video resize and convert for React Native. This package sits beside [react-native-compressor](https://github.com/numandev1/react-native-compressor). It does not depend on that library, and it does not replace `Video.compress`.

`Video.resizeFile` reads a local H.264 or HEVC MP4, or a VP9 WebM, writes an upright copy, and leaves the source file unchanged.

## Install

This repository is private until you decide to publish it. `VideoResize.podspec` uses `example.invalid` for `homepage` and `source`; replace those with the public repository URL before any CocoaPods publish. From an app:

```sh
yarn add /path/to/react-native-video-resize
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

// result.path    absolute path of the output, or the original path when status is "unchanged"
// result.width   display width of the returned video
// result.height  display height of the returned video
// result.status  "resized" | "converted" | "unchanged"
```

`file://` URLs are accepted. The path must resolve to an absolute filesystem path.

### Options

| Option | Required | Default | Meaning |
| --- | --- | --- | --- |
| `maxWidth` | yes | | Integer pixel bound, at least 2. The output is never upscaled. |
| `maxHeight` | yes | | Integer pixel bound, at least 2. |
| `format` | no | `"mp4"` | `"mp4"` writes H.264 MP4, `"hevc"` writes HEVC MP4, `"webm"` writes VP9 WebM. |
| `quality` | no | `90` | Integer from 1 to 100. Higher keeps more detail. |

The progress callback receives a number from 0 to 1. The final successful call reports `1`.

### Result status

- `unchanged`: the display size already fits, the frame is already upright, and the codec already matches `format`. The original path is returned and no new file is written.
- `resized`: a new file was written and at least one output side is smaller than the upright source.
- `converted`: a new file was written at the same display size, because rotation was baked in or the codec or container changed.

Output dimensions are the upright size, scaled down to fit inside `maxWidth` by `maxHeight`, then floored to even pixels. Rotation metadata is applied to the pixels, and the output carries no rotation transform.

## Errors

Failures reject with an `Error` whose `message` and `code` are one of:

`INVALID_OPTIONS`, `INVALID_PATH`, `FILE_NOT_FOUND`, `UNSUPPORTED_FORMAT`, `UNSUPPORTED_PLATFORM`, `DECODE_FAILED`, `ENCODE_FAILED`, `WRITE_FAILED`.

If the requested encoder is not available on the device, the call rejects with `UNSUPPORTED_FORMAT` and writes nothing.

## Platform backends

Work runs on a background serial queue. The JavaScript thread is not blocked.

- **iOS** uses AVFoundation (`AVAssetReader`, `AVMutableVideoComposition`, `AVAssetWriter`) and VideoToolbox encoder availability checks. Output files are written under `NSTemporaryDirectory()`. AVFoundation does not encode VP9 or write WebM, so `format: "webm"` rejects with `UNSUPPORTED_FORMAT` on iOS. VP9 decode depends on the OS and device; an unreadable input rejects with `UNSUPPORTED_FORMAT` or `DECODE_FAILED`.
- **Android** uses `MediaExtractor`, `MediaCodec`, and `MediaMuxer`. Encoder availability is checked with `MediaCodecList`. Output files are written under the app cache directory. VP9 and Opus support depends on the device codecs.

AAC audio is copied into MP4 and HEVC output when the source audio is already AAC. Opus audio is copied into WebM output when the source audio is already Opus. Otherwise audio is decoded and re-encoded to AAC or Opus. Creation date is copied on iOS when the source has one. Location metadata is not copied.

The caller owns the output file and should delete it when it is no longer needed.

## What this package adds

The reference implementation decoded and encoded with FFmpeg on a host build. Device builds of that reference rejected every call with `UNSUPPORTED_PLATFORM`. This package keeps the `Video.resizeFile` API and result rules, and adds the device backends:

- iOS transcoding with AVFoundation and VideoToolbox.
- Android transcoding with MediaExtractor, MediaCodec, and MediaMuxer.
- Background serial execution, cache or temporary output paths, and encoder availability checks.

## Differences from the reference

- `quality` maps to an encoder bitrate. The reference mapped it to an FFmpeg CRF value.
- iOS cannot encode VP9 or write WebM, so `format: "webm"` rejects with `UNSUPPORTED_FORMAT` on iOS.
- Android `MediaMuxer` does not write a creation-time tag. iOS copies the source creation date when the file has one.
- Jobs run one at a time on a background queue. A job that makes no codec progress for 60 seconds fails with `ENCODE_FAILED`.

## Differences from react-native-compressor

`Video.compress` in react-native-compressor returns a path and uses `maxSize` as a single bound. `Video.resizeFile` takes separate width and height bounds, can change codec, and returns the output size and status. Use compressor when you want its compression presets. Use this package when you want an explicit resize or container conversion.

## License

MIT. See [LICENSE](./LICENSE).
