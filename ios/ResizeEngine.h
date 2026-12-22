#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

@interface ResizeEngine : NSObject

+ (void)resizeFile:(NSString *)path
          maxWidth:(double)maxWidth
         maxHeight:(double)maxHeight
            format:(nullable NSString *)format
           quality:(nullable NSNumber *)quality
        onProgress:(nullable void (^)(double progress))onProgress
           resolve:(void (^)(NSDictionary *result))resolve
            reject:(void (^)(NSString *code))reject;

@end

NS_ASSUME_NONNULL_END
