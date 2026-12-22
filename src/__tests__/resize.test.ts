import { fitEven, resizeStatus } from '../geometry';
import { errorCodeFromUnknown, validateResizeRequest } from '../validate';

describe('fitEven', () => {
  it('fits a landscape frame inside the box without upscaling', () => {
    expect(fitEven(1920, 1080, 640, 640)).toEqual({ width: 640, height: 360 });
  });

  it('fits a portrait frame and keeps even dimensions', () => {
    expect(fitEven(1080, 1920, 640, 640)).toEqual({ width: 360, height: 640 });
  });

  it('does not enlarge a frame that already fits', () => {
    expect(fitEven(320, 240, 640, 640)).toEqual({ width: 320, height: 240 });
  });

  it('floors to even sizes', () => {
    expect(fitEven(322, 100, 100, 100)).toEqual({ width: 100, height: 30 });
  });
});

describe('resizeStatus', () => {
  it('reports resized when either side changes', () => {
    expect(resizeStatus(1920, 1080, 640, 360)).toBe('resized');
  });

  it('reports converted when the display size is unchanged', () => {
    expect(resizeStatus(640, 360, 640, 360)).toBe('converted');
  });
});

describe('validateResizeRequest', () => {
  it('accepts the documented options', () => {
    expect(
      validateResizeRequest('/tmp/clip.mp4', { maxWidth: 640, maxHeight: 360, format: 'hevc', quality: 80 }),
    ).toEqual({
      path: '/tmp/clip.mp4',
      options: { maxWidth: 640, maxHeight: 360, format: 'hevc', quality: 80 },
    });
  });

  it('rejects a non-integer bound', () => {
    expect(() => validateResizeRequest('/tmp/clip.mp4', { maxWidth: 640.5, maxHeight: 360 })).toThrow('INVALID_OPTIONS');
  });

  it('rejects an unknown format', () => {
    expect(() => validateResizeRequest('/tmp/clip.mp4', { maxWidth: 640, maxHeight: 360, format: 'avi' })).toThrow(
      'INVALID_OPTIONS',
    );
  });

  it('rejects quality outside 1..100', () => {
    expect(() => validateResizeRequest('/tmp/clip.mp4', { maxWidth: 640, maxHeight: 360, quality: 0 })).toThrow(
      'INVALID_OPTIONS',
    );
  });

  it('rejects an empty path', () => {
    expect(() => validateResizeRequest('', { maxWidth: 640, maxHeight: 360 })).toThrow('INVALID_PATH');
  });
});

describe('errorCodeFromUnknown', () => {
  it('reads a native rejection code', () => {
    expect(errorCodeFromUnknown({ code: 'FILE_NOT_FOUND', message: 'FILE_NOT_FOUND' })).toBe('FILE_NOT_FOUND');
  });

  it('falls back to ENCODE_FAILED', () => {
    expect(errorCodeFromUnknown(new Error('boom'))).toBe('ENCODE_FAILED');
  });
});
