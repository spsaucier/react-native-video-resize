#import "ResizeEngine.h"

#import <AVFoundation/AVFoundation.h>
#import <VideoToolbox/VideoToolbox.h>
#import <atomic>
#import <climits>
#import <cmath>
#import <memory>

// A job with no sample progress for this many one-second polls is abandoned. Polls are counted
// instead of wall time so that app suspension does not look like a stall.
static const int kResizeStallPolls = 60;

static NSString *ResizeNormalizePath(NSString *path, NSString **errorCode) {
  if (path.length == 0) {
    *errorCode = @"INVALID_PATH";
    return nil;
  }
  NSString *value = path;
  if ([value hasPrefix:@"file://"]) {
    value = [value substringFromIndex:7];
    if ([value hasPrefix:@"localhost/"]) {
      value = [value substringFromIndex:9];
    }
    // File URLs are normally percent-encoded, but some callers only prepend "file://".
    if ([value containsString:@"%"] && ![[NSFileManager defaultManager] fileExistsAtPath:value]) {
      value = value.stringByRemovingPercentEncoding ?: value;
    }
  }
  if (value.length == 0 || ![value hasPrefix:@"/"]) {
    *errorCode = @"INVALID_PATH";
    return nil;
  }
  return value;
}

static BOOL ResizeFiniteInteger(double value) {
  return std::isfinite(value) && value == std::trunc(value);
}

static int ResizeEvenFloor(double value) {
  int floored = (int)floor((value + 1e-9) / 2.0);
  return MAX(2, 2 * floored);
}

static NSString *ResizeParseFormat(NSString *format, NSString **errorCode) {
  if (format.length == 0) return @"mp4";
  if ([format isEqualToString:@"mp4"] || [format isEqualToString:@"hevc"] || [format isEqualToString:@"webm"]) {
    return format;
  }
  *errorCode = @"INVALID_OPTIONS";
  return nil;
}

static BOOL ResizeEncoderAvailable(NSString *format) {
  if ([format isEqualToString:@"mp4"]) return YES;
  if ([format isEqualToString:@"webm"]) return NO; // AVFoundation does not mux or encode VP9/WebM.
  CFArrayRef encoders = NULL;
  if (VTCopyVideoEncoderList(NULL, &encoders) != noErr || encoders == NULL) return NO;
  BOOL found = NO;
  CFIndex count = CFArrayGetCount(encoders);
  for (CFIndex i = 0; i < count; i++) {
    NSDictionary *entry = (__bridge NSDictionary *)CFArrayGetValueAtIndex(encoders, i);
    NSNumber *codec = entry[(id)kVTVideoEncoderList_CodecType];
    if (codec.unsignedIntValue == kCMVideoCodecType_HEVC) {
      found = YES;
      break;
    }
  }
  CFRelease(encoders);
  return found;
}

static int ResizeRotationDegrees(CGAffineTransform transform) {
  double radians = atan2(transform.b, transform.a);
  double degrees = radians * 180.0 / M_PI;
  if (degrees < 0) degrees += 360.0;
  int candidates[] = {0, 90, 180, 270};
  int best = 0;
  double bestDist = 360.0;
  for (int i = 0; i < 4; i++) {
    double dist = fabs(degrees - candidates[i]);
    dist = MIN(dist, 360.0 - dist);
    if (dist < bestDist) {
      bestDist = dist;
      best = candidates[i];
    }
  }
  return bestDist > 45.0 ? 0 : best;
}

static NSString *ResizeContainer(NSString *path) {
  NSFileHandle *handle = [NSFileHandle fileHandleForReadingAtPath:path];
  if (!handle) return nil;
  NSData *data = [handle readDataOfLength:256];
  [handle closeFile];
  if (data.length >= 4) {
    const uint8_t *bytes = (const uint8_t *)data.bytes;
    if (bytes[0] == 0x1A && bytes[1] == 0x45 && bytes[2] == 0xDF && bytes[3] == 0xA3) {
      NSString *text = [[NSString alloc] initWithData:data encoding:NSISOLatin1StringEncoding];
      return [text containsString:@"webm"] ? @"webm" : nil;
    }
  }
  if (data.length >= 8) {
    NSString *tag = [[NSString alloc] initWithBytes:((const uint8_t *)data.bytes) + 4 length:4 encoding:NSASCIIStringEncoding];
    if ([tag isEqualToString:@"ftyp"]) return @"mp4";
  }
  return nil;
}

static NSString *ResizeVideoKind(AVAssetTrack *track, NSString *container) {
  if (track.formatDescriptions.count == 0) return nil;
  CMFormatDescriptionRef desc = (__bridge CMFormatDescriptionRef)track.formatDescriptions.firstObject;
  FourCharCode codec = CMFormatDescriptionGetMediaSubType(desc);
  if (codec == kCMVideoCodecType_H264 && [container isEqualToString:@"mp4"]) return @"h264";
  if (codec == kCMVideoCodecType_HEVC && [container isEqualToString:@"mp4"]) return @"hevc";
  if (codec == 'vp09' && [container isEqualToString:@"webm"]) return @"vp9";
  return nil;
}

static BOOL ResizeSameCodec(NSString *kind, NSString *format) {
  if ([format isEqualToString:@"mp4"]) return [kind isEqualToString:@"h264"];
  if ([format isEqualToString:@"hevc"]) return [kind isEqualToString:@"hevc"];
  if ([format isEqualToString:@"webm"]) return [kind isEqualToString:@"vp9"];
  return NO;
}

static NSArray<AVAssetTrack *> *ResizeLoadTracks(AVAsset *asset, AVMediaType type) {
  dispatch_semaphore_t sem = dispatch_semaphore_create(0);
  __block NSArray<AVAssetTrack *> *tracks = nil;
  [asset loadTracksWithMediaType:type completionHandler:^(NSArray<AVAssetTrack *> *loaded, NSError *error) {
    tracks = error ? nil : loaded;
    dispatch_semaphore_signal(sem);
  }];
  dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
  return tracks ?: @[];
}

static void ResizeLoadDuration(AVAsset *asset) {
  dispatch_semaphore_t sem = dispatch_semaphore_create(0);
  [asset loadValuesAsynchronouslyForKeys:@[@"duration"] completionHandler:^{
    dispatch_semaphore_signal(sem);
  }];
  dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);
}

static int ResizeBitrate(int width, int height, int quality, NSString *format, float fps) {
  double bitsPerPixel = 0.04 + (quality / 100.0) * 0.16;
  double codecFactor = [format isEqualToString:@"mp4"] ? 1.0 : 0.7;
  double raw = width * height * MAX(fps, 1.f) * bitsPerPixel * codecFactor;
  if (raw < 200000) raw = 200000;
  if (raw > 20000000) raw = 20000000;
  return (int)raw;
}

static NSString *ResizeWriterErrorCode(AVAssetWriter *writer) {
  NSError *error = writer.error;
  BOOL diskFull = [error.domain isEqualToString:AVFoundationErrorDomain] && error.code == AVErrorDiskFull;
  return diskFull ? @"WRITE_FAILED" : @"ENCODE_FAILED";
}

@implementation ResizeEngine

+ (dispatch_queue_t)workQueue {
  static dispatch_queue_t queue;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    queue = dispatch_queue_create("com.videoresize.engine", DISPATCH_QUEUE_SERIAL);
  });
  return queue;
}

+ (void)resizeFile:(NSString *)path
          maxWidth:(double)maxWidth
         maxHeight:(double)maxHeight
            format:(NSString *)format
           quality:(NSNumber *)quality
        onProgress:(void (^)(double))onProgress
           resolve:(void (^)(NSDictionary *))resolve
            reject:(void (^)(NSString *))reject
{
  dispatch_async([self workQueue], ^{
    @autoreleasepool {
      NSString *errorCode = nil;
      NSDictionary *result = [self run:path
                              maxWidth:maxWidth
                             maxHeight:maxHeight
                                format:format
                               quality:quality
                            onProgress:onProgress
                             errorCode:&errorCode];
      // Progress events also go through the main queue, so the last one arrives before the result.
      dispatch_async(dispatch_get_main_queue(), ^{
        if (result) resolve(result);
        else reject(errorCode ?: @"ENCODE_FAILED");
      });
    }
  });
}

+ (NSDictionary *)run:(NSString *)pathAsPassed
             maxWidth:(double)maxWidth
            maxHeight:(double)maxHeight
               format:(NSString *)format
              quality:(NSNumber *)quality
           onProgress:(void (^)(double))onProgress
            errorCode:(NSString **)errorCode
{
  if (!ResizeFiniteInteger(maxWidth) || !ResizeFiniteInteger(maxHeight) || maxWidth < 2 || maxHeight < 2) {
    *errorCode = @"INVALID_OPTIONS";
    return nil;
  }
  int qualityInt = 90;
  if (quality != nil) {
    double q = quality.doubleValue;
    if (!ResizeFiniteInteger(q) || q < 1 || q > 100) {
      *errorCode = @"INVALID_OPTIONS";
      return nil;
    }
    qualityInt = (int)q;
  }
  NSString *outFormat = ResizeParseFormat(format, errorCode);
  if (!outFormat) return nil;

  NSString *sourcePath = ResizeNormalizePath(pathAsPassed, errorCode);
  if (!sourcePath) return nil;

  BOOL isDir = NO;
  if (![[NSFileManager defaultManager] fileExistsAtPath:sourcePath isDirectory:&isDir]) {
    *errorCode = @"FILE_NOT_FOUND";
    return nil;
  }
  if (isDir) {
    *errorCode = @"INVALID_PATH";
    return nil;
  }
  if (!ResizeEncoderAvailable(outFormat)) {
    *errorCode = @"UNSUPPORTED_FORMAT";
    return nil;
  }

  NSString *container = ResizeContainer(sourcePath);
  if (!container) {
    *errorCode = @"UNSUPPORTED_FORMAT";
    return nil;
  }

  NSURL *url = [NSURL fileURLWithPath:sourcePath];
  AVURLAsset *asset = [AVURLAsset URLAssetWithURL:url options:@{AVURLAssetPreferPreciseDurationAndTimingKey: @YES}];
  AVAssetTrack *videoTrack = [ResizeLoadTracks(asset, AVMediaTypeVideo) firstObject];
  if (!videoTrack) {
    *errorCode = @"UNSUPPORTED_FORMAT";
    return nil;
  }
  ResizeLoadDuration(asset);
  NSString *kind = ResizeVideoKind(videoTrack, container);
  if (!kind) {
    *errorCode = @"UNSUPPORTED_FORMAT";
    return nil;
  }

  CGSize natural = videoTrack.naturalSize;
  int storedW = (int)llround(natural.width);
  int storedH = (int)llround(natural.height);
  if (storedW <= 0 || storedH <= 0) {
    *errorCode = @"DECODE_FAILED";
    return nil;
  }
  int rotation = ResizeRotationDegrees(videoTrack.preferredTransform);
  BOOL swap = rotation == 90 || rotation == 270;
  int displayW = swap ? storedH : storedW;
  int displayH = swap ? storedW : storedH;
  int maxW = (int)MIN(maxWidth, (double)INT_MAX);
  int maxH = (int)MIN(maxHeight, (double)INT_MAX);

  if (displayW <= maxW && displayH <= maxH && rotation == 0 && ResizeSameCodec(kind, outFormat)) {
    if (onProgress) onProgress(1.0);
    return @{
      @"path": pathAsPassed,
      @"width": @(displayW),
      @"height": @(displayH),
      @"status": @"unchanged",
    };
  }

  double scale = MIN(1.0, MIN((double)maxW / displayW, (double)maxH / displayH));
  int outW = ResizeEvenFloor(displayW * scale);
  int outH = ResizeEvenFloor(displayH * scale);
  NSString *status = (outW != displayW || outH != displayH) ? @"resized" : @"converted";

  NSString *outPath = [NSTemporaryDirectory() stringByAppendingPathComponent:
                       [NSString stringWithFormat:@"video-resize-%@.mp4", NSUUID.UUID.UUIDString]];

  BOOL ok = NO;
  @try {
    ok = [self transcodeAsset:asset
                   videoTrack:videoTrack
                         outW:outW
                         outH:outH
                    outFormat:outFormat
                      quality:qualityInt
                      outPath:outPath
                   onProgress:onProgress
                    errorCode:errorCode];
  } @catch (NSException *exception) {
    // AVFoundation raises for settings the device rejects, which would otherwise crash the app.
    *errorCode = @"ENCODE_FAILED";
  }
  if (!ok) {
    [[NSFileManager defaultManager] removeItemAtPath:outPath error:nil];
    return nil;
  }
  if (onProgress) onProgress(1.0);
  return @{
    @"path": outPath,
    @"width": @(outW),
    @"height": @(outH),
    @"status": status,
  };
}

+ (BOOL)transcodeAsset:(AVAsset *)asset
            videoTrack:(AVAssetTrack *)videoTrack
                  outW:(int)outW
                  outH:(int)outH
             outFormat:(NSString *)outFormat
               quality:(int)quality
               outPath:(NSString *)outPath
            onProgress:(void (^)(double))onProgress
             errorCode:(NSString **)errorCode
{
  NSError *error = nil;
  AVAssetReader *reader = [AVAssetReader assetReaderWithAsset:asset error:&error];
  if (!reader) {
    *errorCode = @"DECODE_FAILED";
    return NO;
  }

  float fps = videoTrack.nominalFrameRate;
  if (fps < 1.f) fps = 30.f;

  AVMutableVideoComposition *composition = [AVMutableVideoComposition videoComposition];
  composition.renderSize = CGSizeMake(outW, outH);
  composition.frameDuration = CMTimeMake(1, (int32_t)lrint(fps));
  // Keep the source frame timing instead of resampling to a constant rate.
  composition.sourceTrackIDForFrameTiming = videoTrack.trackID;

  AVMutableVideoCompositionInstruction *instruction = [AVMutableVideoCompositionInstruction videoCompositionInstruction];
  instruction.timeRange = CMTimeRangeMake(kCMTimeZero, asset.duration);
  AVMutableVideoCompositionLayerInstruction *layer =
    [AVMutableVideoCompositionLayerInstruction videoCompositionLayerInstructionWithAssetTrack:videoTrack];

  CGAffineTransform transform = videoTrack.preferredTransform;
  CGRect rect = CGRectApplyAffineTransform(CGRectMake(0, 0, videoTrack.naturalSize.width, videoTrack.naturalSize.height), transform);
  CGFloat displayW = fabs(rect.size.width);
  CGFloat displayH = fabs(rect.size.height);
  // Move and scale in display space, after the source rotation. CGAffineTransformTranslate and
  // CGAffineTransformScale would apply before it and push rotated video out of frame.
  transform = CGAffineTransformConcat(transform, CGAffineTransformMakeTranslation(-rect.origin.x, -rect.origin.y));
  transform = CGAffineTransformConcat(transform, CGAffineTransformMakeScale(outW / displayW, outH / displayH));
  [layer setTransform:transform atTime:kCMTimeZero];
  instruction.layerInstructions = @[layer];
  composition.instructions = @[instruction];

  NSDictionary *readerSettings = @{
    (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
  };
  AVAssetReaderVideoCompositionOutput *videoOutput =
    [AVAssetReaderVideoCompositionOutput assetReaderVideoCompositionOutputWithVideoTracks:@[videoTrack]
                                                                         videoSettings:readerSettings];
  videoOutput.videoComposition = composition;
  videoOutput.alwaysCopiesSampleData = NO;
  if (![reader canAddOutput:videoOutput]) {
    *errorCode = @"DECODE_FAILED";
    return NO;
  }
  [reader addOutput:videoOutput];

  AVAssetTrack *audioTrack = [ResizeLoadTracks(asset, AVMediaTypeAudio) firstObject];
  AVAssetReaderTrackOutput *audioOutput = nil;
  BOOL audioPassthrough = NO;
  if (audioTrack) {
    CMFormatDescriptionRef audioDesc = (__bridge CMFormatDescriptionRef)audioTrack.formatDescriptions.firstObject;
    FourCharCode audioCodec = audioDesc ? CMFormatDescriptionGetMediaSubType(audioDesc) : 0;
    audioPassthrough = audioCodec == kAudioFormatMPEG4AAC;
    if (audioPassthrough) {
      audioOutput = [AVAssetReaderTrackOutput assetReaderTrackOutputWithTrack:audioTrack outputSettings:nil];
    } else {
      audioOutput = [AVAssetReaderTrackOutput assetReaderTrackOutputWithTrack:audioTrack outputSettings:@{
        AVFormatIDKey: @(kAudioFormatLinearPCM),
        AVSampleRateKey: @44100,
        AVNumberOfChannelsKey: @2,
        AVLinearPCMBitDepthKey: @16,
        AVLinearPCMIsFloatKey: @NO,
        AVLinearPCMIsBigEndianKey: @NO,
        AVLinearPCMIsNonInterleavedKey: @NO,
      }];
    }
    audioOutput.alwaysCopiesSampleData = NO;
    if (![reader canAddOutput:audioOutput]) {
      *errorCode = @"DECODE_FAILED";
      return NO;
    }
    [reader addOutput:audioOutput];
  }

  [[NSFileManager defaultManager] removeItemAtPath:outPath error:nil];
  AVAssetWriter *writer = [AVAssetWriter assetWriterWithURL:[NSURL fileURLWithPath:outPath]
                                                  fileType:AVFileTypeMPEG4
                                                     error:&error];
  if (!writer) {
    *errorCode = @"WRITE_FAILED";
    return NO;
  }
  writer.shouldOptimizeForNetworkUse = YES;

  NSString *codec = [outFormat isEqualToString:@"hevc"] ? AVVideoCodecTypeHEVC : AVVideoCodecTypeH264;
  NSDictionary *compression = @{
    AVVideoAverageBitRateKey: @(ResizeBitrate(outW, outH, quality, outFormat, fps)),
    AVVideoExpectedSourceFrameRateKey: @((int)lrint(fps)),
  };
  AVAssetWriterInput *videoInput = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeVideo outputSettings:@{
    AVVideoCodecKey: codec,
    AVVideoWidthKey: @(outW),
    AVVideoHeightKey: @(outH),
    AVVideoCompressionPropertiesKey: compression,
  }];
  videoInput.expectsMediaDataInRealTime = NO;
  videoInput.transform = CGAffineTransformIdentity;
  if (![writer canAddInput:videoInput]) {
    *errorCode = @"ENCODE_FAILED";
    return NO;
  }
  [writer addInput:videoInput];

  AVAssetWriterInput *audioInput = nil;
  if (audioTrack) {
    if (audioPassthrough) {
      CMFormatDescriptionRef hint = (__bridge CMFormatDescriptionRef)audioTrack.formatDescriptions.firstObject;
      audioInput = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeAudio outputSettings:nil sourceFormatHint:hint];
    } else {
      audioInput = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeAudio outputSettings:@{
        AVFormatIDKey: @(kAudioFormatMPEG4AAC),
        AVSampleRateKey: @44100,
        AVNumberOfChannelsKey: @2,
        AVEncoderBitRateKey: @64000,
      }];
    }
    audioInput.expectsMediaDataInRealTime = NO;
    if (![writer canAddInput:audioInput]) {
      *errorCode = @"ENCODE_FAILED";
      return NO;
    }
    [writer addInput:audioInput];
  }

  NSString *creation = nil;
  for (AVMetadataItem *item in asset.commonMetadata) {
    if ([item.commonKey isEqualToString:AVMetadataCommonKeyCreationDate] && [item.stringValue length] > 0) {
      creation = item.stringValue;
      break;
    }
  }
  if (creation) {
    AVMutableMetadataItem *meta = [AVMutableMetadataItem metadataItem];
    meta.keySpace = AVMetadataKeySpaceCommon;
    meta.key = AVMetadataCommonKeyCreationDate;
    meta.value = creation;
    writer.metadata = @[meta];
  }

  if (![reader startReading]) {
    *errorCode = @"DECODE_FAILED";
    return NO;
  }
  if (![writer startWriting]) {
    [reader cancelReading];
    *errorCode = @"WRITE_FAILED";
    return NO;
  }
  [writer startSessionAtSourceTime:kCMTimeZero];

  dispatch_group_t group = dispatch_group_create();
  // Heap-allocated because the wait loop below reads it while the sample queues write it.
  auto activity = std::make_shared<std::atomic<int>>(0);
  dispatch_queue_t videoQueue = dispatch_queue_create("com.videoresize.video", DISPATCH_QUEUE_SERIAL);
  __block BOOL videoFailed = NO;
  __block int frames = 0;
  Float64 duration = CMTimeGetSeconds(asset.duration);
  int expected = duration > 0 ? MAX(1, (int)llround(duration * fps)) : 1;

  dispatch_group_enter(group);
  __block BOOL videoFinished = NO;
  [videoInput requestMediaDataWhenReadyOnQueue:videoQueue usingBlock:^{
    while (videoInput.readyForMoreMediaData) {
      @autoreleasepool {
        if (videoFinished) return;
        CMSampleBufferRef sample = [videoOutput copyNextSampleBuffer];
        if (!sample) {
          videoFinished = YES;
          [videoInput markAsFinished];
          dispatch_group_leave(group);
          return;
        }
        if (![videoInput appendSampleBuffer:sample]) {
          CFRelease(sample);
          videoFailed = YES;
          videoFinished = YES;
          [videoInput markAsFinished];
          dispatch_group_leave(group);
          return;
        }
        CFRelease(sample);
        frames += 1;
        activity->fetch_add(1);
        if (onProgress) {
          double progress = MIN(0.999, (double)frames / (double)MAX(expected, frames));
          onProgress(progress);
        }
      }
    }
  }];

  dispatch_queue_t audioQueue = dispatch_queue_create("com.videoresize.audio", DISPATCH_QUEUE_SERIAL);
  __block BOOL audioFailed = NO;
  __block BOOL audioFinished = audioInput == nil;
  if (audioInput) {
    dispatch_group_enter(group);
    [audioInput requestMediaDataWhenReadyOnQueue:audioQueue usingBlock:^{
      while (audioInput.readyForMoreMediaData) {
        @autoreleasepool {
          if (audioFinished) return;
          CMSampleBufferRef sample = [audioOutput copyNextSampleBuffer];
          if (!sample) {
            audioFinished = YES;
            [audioInput markAsFinished];
            dispatch_group_leave(group);
            return;
          }
          if (![audioInput appendSampleBuffer:sample]) {
            CFRelease(sample);
            audioFailed = YES;
            audioFinished = YES;
            [audioInput markAsFinished];
            dispatch_group_leave(group);
            return;
          }
          CFRelease(sample);
          activity->fetch_add(1);
        }
      }
    }];
  }

  // A failed writer stops asking for data, so waiting on the group alone could block forever.
  BOOL aborted = NO;
  int lastActivity = 0;
  int idlePolls = 0;
  while (dispatch_group_wait(group, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) != 0) {
    int current = activity->load();
    idlePolls = current == lastActivity ? idlePolls + 1 : 0;
    lastActivity = current;
    if (writer.status == AVAssetWriterStatusFailed || idlePolls >= kResizeStallPolls) {
      aborted = YES;
      break;
    }
  }

  if (aborted) {
    // Stop each input on its own queue so no block touches the reader or writer afterwards.
    dispatch_async(videoQueue, ^{
      if (videoFinished) return;
      videoFinished = YES;
      dispatch_group_leave(group);
    });
    dispatch_async(audioQueue, ^{
      if (audioFinished) return;
      audioFinished = YES;
      dispatch_group_leave(group);
    });
    BOOL stopped = dispatch_group_wait(group, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)) == 0;
    *errorCode = ResizeWriterErrorCode(writer);
    // cancelReading must not run while a queue is still inside copyNextSampleBuffer.
    if (stopped) [reader cancelReading];
    [writer cancelWriting];
    return NO;
  }

  if (videoFailed || audioFailed || frames == 0 || reader.status == AVAssetReaderStatusFailed) {
    BOOL decodeFailed = reader.status == AVAssetReaderStatusFailed || (frames == 0 && !videoFailed && !audioFailed);
    *errorCode = decodeFailed ? @"DECODE_FAILED" : ResizeWriterErrorCode(writer);
    [reader cancelReading];
    [writer cancelWriting];
    return NO;
  }

  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  [writer finishWritingWithCompletionHandler:^{
    dispatch_semaphore_signal(done);
  }];
  dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
  if (writer.status != AVAssetWriterStatusCompleted) {
    *errorCode = @"WRITE_FAILED";
    return NO;
  }
  return YES;
}

@end
