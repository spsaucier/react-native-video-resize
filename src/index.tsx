import { Platform } from 'react-native';
import NativeVideoResize from './NativeVideoResize';
import type { ResizeFileOptions, ResizeFileResult, ResizeFileStatus } from './types';
import { ResizeFileError, errorCodeFromUnknown, validateResizeRequest } from './validate';

export type { ResizeFileFormat, ResizeFileOptions, ResizeFileResult, ResizeFileStatus } from './types';
export { ResizeFileError } from './validate';
export { fitEven } from './geometry';

const STATUSES: ReadonlySet<string> = new Set(['resized', 'converted', 'unchanged']);

let nextJob = 0;

function createJobId(): string {
  nextJob += 1;
  return `resize-${Date.now()}-${nextJob}`;
}

function asResult(value: {
  path: string;
  width: number;
  height: number;
  status: string;
}): ResizeFileResult {
  if (!STATUSES.has(value.status)) {
    throw new ResizeFileError('ENCODE_FAILED');
  }
  return {
    path: String(value.path),
    width: Number(value.width),
    height: Number(value.height),
    status: value.status as ResizeFileStatus,
  };
}

async function resizeFile(
  path: string,
  options: ResizeFileOptions,
  onProgress?: (progress: number) => void,
): Promise<ResizeFileResult> {
  const request = validateResizeRequest(path, options);

  if (Platform.OS !== 'ios' && Platform.OS !== 'android') {
    throw new ResizeFileError('UNSUPPORTED_PLATFORM');
  }
  if (NativeVideoResize == null) {
    throw new ResizeFileError('UNSUPPORTED_PLATFORM');
  }

  const jobId = createJobId();
  const subscription = onProgress
    ? NativeVideoResize.onProgress((event) => {
        if (event.jobId === jobId) {
          onProgress(event.progress);
        }
      })
    : null;

  try {
    const native = await NativeVideoResize.resizeFile(request.path, request.options, jobId);
    return asResult(native as { path: string; width: number; height: number; status: string });
  } catch (error) {
    throw new ResizeFileError(errorCodeFromUnknown(error));
  } finally {
    subscription?.remove();
  }
}

/**
 * Resize and optionally convert a local video.
 *
 * Sits beside `Video.compress` from react-native-compressor. This package does not
 * depend on that library.
 */
export const Video = {
  resizeFile,
};

export default Video;
