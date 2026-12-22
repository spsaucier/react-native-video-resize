export {};

const mockResizeFile = jest.fn();
const mockOnProgress = jest.fn(() => ({ remove: jest.fn() }));

jest.mock('react-native', () => ({
  Platform: { OS: 'ios' },
  TurboModuleRegistry: {
    get: () => ({
      resizeFile: mockResizeFile,
      onProgress: mockOnProgress,
    }),
  },
}));

describe('Video.resizeFile', () => {
  beforeEach(() => {
    mockResizeFile.mockReset();
    mockOnProgress.mockClear();
  });

  it('returns the native result and forwards progress for this job', async () => {
    mockResizeFile.mockImplementation(async (_path: string, _options: unknown, jobId: string) => {
      const calls = mockOnProgress.mock.calls as unknown as Array<[(event: { jobId: string; progress: number }) => void]>;
      const listener = calls[0]?.[0];
      listener?.({ jobId: 'other', progress: 0.2 });
      listener?.({ jobId, progress: 0.5 });
      return { path: '/tmp/out.mp4', width: 640, height: 360, status: 'resized' };
    });

    const { Video } = require('../index');
    const progress: number[] = [];
    const result = await Video.resizeFile('/videos/clip.mp4', { maxWidth: 640, maxHeight: 640 }, (value: number) => {
      progress.push(value);
    });

    expect(result).toEqual({ path: '/tmp/out.mp4', width: 640, height: 360, status: 'resized' });
    expect(progress).toEqual([0.5]);
    expect(mockResizeFile).toHaveBeenCalledWith(
      '/videos/clip.mp4',
      { maxWidth: 640, maxHeight: 640 },
      expect.any(String),
    );
  });

  it('rejects invalid options before calling native code', async () => {
    const { Video } = require('../index');
    await expect(Video.resizeFile('/videos/clip.mp4', { maxWidth: 1, maxHeight: 640 })).rejects.toMatchObject({
      code: 'INVALID_OPTIONS',
    });
    expect(mockResizeFile).not.toHaveBeenCalled();
  });
});
