/**
 * Output sizing shared by the JS preflight and documented for the native backends.
 * Native code repeats the same rules; keep them in sync.
 *
 * scale = min(1, maxWidth / displayWidth, maxHeight / displayHeight)
 * each side is floored to an even integer, never below 2, and never upscaled.
 */
export function evenFloorDim(value: number): number {
  return Math.max(2, 2 * Math.floor((value + 1e-9) / 2));
}

export function fitEven(
  displayWidth: number,
  displayHeight: number,
  maxWidth: number,
  maxHeight: number,
): { width: number; height: number } {
  const scale = Math.min(1, maxWidth / displayWidth, maxHeight / displayHeight);
  return {
    width: evenFloorDim(displayWidth * scale),
    height: evenFloorDim(displayHeight * scale),
  };
}

export function resizeStatus(
  displayWidth: number,
  displayHeight: number,
  outWidth: number,
  outHeight: number,
): 'resized' | 'converted' {
  return outWidth !== displayWidth || outHeight !== displayHeight ? 'resized' : 'converted';
}
