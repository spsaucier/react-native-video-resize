#!/usr/bin/env bash
# Usage: perf/run.sh [work dir for clips and transcodes]
# Set HERMES=/path/to/hermes (npm: hermes-engine-cli) to include the Hermes measurement.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
work="${1:-$(mktemp -d)}"
res="$here/results"
mkdir -p "$work" "$res"

{
  date -u +%FT%TZ
  grep PRETTY_NAME /etc/os-release
  uname -srm
  lscpu | grep -E '^(Model name|CPU\(s\)|Core|Thread|Hypervisor)'
  grep MemTotal /proc/meminfo
  ffmpeg -version | head -1
  echo "node $(node -v)"
  if [ -n "${HERMES:-}" ]; then "$HERMES" --version | grep -E 'release|bytecode'; fi
  uptime
} > "$res/environment.txt"

# Synthetic clips: moving test pattern plus temporal noise, with a stereo AAC tone.
clip() { # name size fps seconds encoder-args...
  local name=$1 size=$2 fps=$3 secs=$4; shift 4
  [ -f "$work/$name.mp4" ] || ffmpeg -hide_banner -loglevel error -y \
    -f lavfi -i "testsrc2=size=$size:rate=$fps:duration=$secs,noise=alls=8:allf=t" \
    -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=$secs" \
    "$@" -pix_fmt yuv420p -g "$fps" -c:a aac -ac 2 -b:a 128k "$work/$name.mp4"
}
clip 1080p-h264 1920x1080 30 4 -c:v libx264 -preset fast -b:v 16M &
clip 2160p-hevc 3840x2160 30 2 -c:v libx265 -preset fast -b:v 40M -tag:v hvc1 -x265-params log-level=error &
wait # Encode the clips side by side; everything timed below runs one at a time.
for f in 1080p-h264 2160p-hevc; do
  ffprobe -v error -show_entries stream=codec_name,width,height,r_frame_rate,nb_frames,bit_rate:format=duration,size -of json "$work/$f.mp4"
done > "$res/clips-ffprobe.json"
cat > "$work/clips.json" <<J
[
 {"name":"1080p-h264","path":"$work/1080p-h264.mp4","w":1920,"h":1080,"outW":640,"outH":360,"fps":30},
 {"name":"2160p-hevc","path":"$work/2160p-hevc.mp4","w":3840,"h":2160,"outW":1280,"outH":720,"fps":30}
]
J

cat "$here/kernel.js" "$here/kernel-bench.js" > "$work/kernel-bundle.js"
node "$work/kernel-bundle.js" | tee "$res/kernel-v8.jsonl"
if [ -n "${HERMES:-}" ]; then "$HERMES" -O "$work/kernel-bundle.js" | tee "$res/kernel-hermes.jsonl"; fi
node "$here/copy-bench.js" | tee "$res/copy.jsonl" | cut -c1-230
node "$here/transcode-bench.js" "$work/clips.json" "$work" "$res/transcode.json" | tee "$res/transcode-summary.txt"
uptime >> "$res/environment.txt"
