export type ResizeFileFormat = 'mp4' | 'hevc' | 'webm';

export type ResizeFileStatus = 'resized' | 'converted' | 'unchanged';

export type ResizeFileOptions = {
  maxWidth: number;
  maxHeight: number;
  format?: ResizeFileFormat;
  quality?: number;
};

export type ResizeFileResult = {
  path: string;
  width: number;
  height: number;
  status: ResizeFileStatus;
};
