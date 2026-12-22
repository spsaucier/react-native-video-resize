import type { ResizeFileFormat, ResizeFileOptions } from './types';

export const RESIZE_ERROR_CODES = [
  'INVALID_OPTIONS',
  'INVALID_PATH',
  'FILE_NOT_FOUND',
  'UNSUPPORTED_FORMAT',
  'UNSUPPORTED_PLATFORM',
  'DECODE_FAILED',
  'ENCODE_FAILED',
  'WRITE_FAILED',
] as const;

export type ResizeErrorCode = (typeof RESIZE_ERROR_CODES)[number];

const FORMATS: ReadonlySet<string> = new Set(['mp4', 'hevc', 'webm']);

export class ResizeFileError extends Error {
  readonly code: ResizeErrorCode;

  constructor(code: ResizeErrorCode) {
    super(code);
    this.name = 'ResizeFileError';
    this.code = code;
  }
}

function isFiniteInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value) && value === Math.trunc(value);
}

export function validateResizeRequest(path: unknown, options: unknown): {
  path: string;
  options: ResizeFileOptions;
} {
  if (typeof path !== 'string' || path.length === 0) {
    throw new ResizeFileError('INVALID_PATH');
  }
  if (options === null || typeof options !== 'object') {
    throw new ResizeFileError('INVALID_OPTIONS');
  }

  const record = options as Record<string, unknown>;
  if (!isFiniteInteger(record.maxWidth) || !isFiniteInteger(record.maxHeight)) {
    throw new ResizeFileError('INVALID_OPTIONS');
  }
  if (record.maxWidth < 2 || record.maxHeight < 2) {
    throw new ResizeFileError('INVALID_OPTIONS');
  }

  let format: ResizeFileFormat | undefined;
  if (record.format !== undefined) {
    if (typeof record.format !== 'string' || !FORMATS.has(record.format)) {
      throw new ResizeFileError('INVALID_OPTIONS');
    }
    format = record.format as ResizeFileFormat;
  }

  let quality: number | undefined;
  if (record.quality !== undefined) {
    if (!isFiniteInteger(record.quality) || record.quality < 1 || record.quality > 100) {
      throw new ResizeFileError('INVALID_OPTIONS');
    }
    quality = record.quality;
  }

  return {
    path,
    options: {
      maxWidth: record.maxWidth,
      maxHeight: record.maxHeight,
      ...(format !== undefined ? { format } : {}),
      ...(quality !== undefined ? { quality } : {}),
    },
  };
}

export function errorCodeFromUnknown(error: unknown): ResizeErrorCode {
  if (error instanceof ResizeFileError) {
    return error.code;
  }
  const record = error as { code?: unknown; message?: unknown } | null;
  const candidates = [record?.code, record?.message];
  for (const candidate of candidates) {
    if (typeof candidate === 'string') {
      const match = RESIZE_ERROR_CODES.find((code) => candidate === code || candidate.endsWith(code));
      if (match) {
        return match;
      }
    }
  }
  return 'ENCODE_FAILED';
}
