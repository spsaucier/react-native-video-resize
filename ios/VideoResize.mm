#import "VideoResize.h"
#import "ResizeEngine.h"

@implementation VideoResize

- (void)resizeFile:(NSString *)path
           options:(NSDictionary *)options
             jobId:(NSString *)jobId
           resolve:(RCTPromiseResolveBlock)resolve
            reject:(RCTPromiseRejectBlock)reject
{
  NSNumber *maxWidth = [options[@"maxWidth"] isKindOfClass:[NSNumber class]] ? options[@"maxWidth"] : nil;
  NSNumber *maxHeight = [options[@"maxHeight"] isKindOfClass:[NSNumber class]] ? options[@"maxHeight"] : nil;
  NSString *format = [options[@"format"] isKindOfClass:[NSString class]] ? options[@"format"] : nil;
  NSNumber *quality = [options[@"quality"] isKindOfClass:[NSNumber class]] ? options[@"quality"] : nil;

  [ResizeEngine resizeFile:path
                  maxWidth:maxWidth ? maxWidth.doubleValue : NAN
                 maxHeight:maxHeight ? maxHeight.doubleValue : NAN
                    format:format
                   quality:quality
                onProgress:^(double progress) {
                  dispatch_async(dispatch_get_main_queue(), ^{
                    // Empty until the JS runtime installs its emitter; calling it then would throw.
                    if (!self->_eventEmitterCallback) return;
                    [self emitOnProgress:@{@"jobId": jobId ?: @"", @"progress": @(progress)}];
                  });
                }
                   resolve:^(NSDictionary *result) {
                     resolve(result);
                   }
                    reject:^(NSString *code) {
                      reject(code, code, nil);
                    }];
}

- (std::shared_ptr<facebook::react::TurboModule>)getTurboModule:
    (const facebook::react::ObjCTurboModule::InitParams &)params
{
  return std::make_shared<facebook::react::NativeVideoResizeSpecJSI>(params);
}

+ (NSString *)moduleName
{
  return @"VideoResize";
}

@end
