#!/usr/bin/env python3
"""
Measures the audio/video offset in a recording made against tools/mock_mpc.py.

The simulated MPC emits an audio click every --click-interval seconds and, --screen-latency-ms later,
paints a white square at native screen coordinates (40,40)-(160,160). This script finds click onsets in
the audio track and the frames where the square turns white, then reports the median
(flash time - click time). Requires ffmpeg/ffprobe and numpy.

Usage: python3 av_offset.py video.mp4 --region x y w h   (region in output pixels, inside the square)
"""
import argparse
import json
import subprocess
import sys

import numpy as np


def audio_clicks(path, rate=48000):
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:a:0', '-ac', '1', '-ar', str(rate), '-f', 's16le', '-'],
                         capture_output=True, check=True).stdout
    x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    hop = rate // 1000
    n = len(x) // hop
    env = np.sqrt(np.mean(x[:n * hop].reshape(n, hop) ** 2, axis=1))
    onsets = []
    last = -10_000
    for i in range(1, n):
        if env[i] > 0.1 and env[i - 1] <= 0.1 and i - last > 200:
            onsets.append(i / 1000.0)
            last = i
    return onsets


def video_flashes(path, region):
    x, y, w, h = region
    probe = json.loads(subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 'v:0', '-show_entries', 'frame=best_effort_timestamp_time',
                                       '-of', 'json', path], capture_output=True, check=True).stdout)
    times = [float(f['best_effort_timestamp_time']) for f in probe['frames']]
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:v:0', '-vf', f'crop={w}:{h}:{x}:{y},scale=1:1', '-fps_mode', 'passthrough',
                          '-f', 'rawvideo', '-pix_fmt', 'gray', '-'], capture_output=True, check=True).stdout
    lum = np.frombuffer(raw, dtype=np.uint8).astype(np.int32)
    k = min(len(lum), len(times))
    flashes = []
    for i in range(1, k):
        if lum[i] > 160 and lum[i - 1] <= 160:
            flashes.append(times[i])
    return flashes, times[:k]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('video')
    ap.add_argument('--region', nargs=4, type=int, required=True)
    ap.add_argument('--audio', help='optional separate WAV to use as audio source')
    a = ap.parse_args()
    clicks = audio_clicks(a.audio or a.video)
    flashes, times = video_flashes(a.video, a.region)
    if len(times) > 1:
        d = np.diff(times)
        print(f'video frames: {len(times)}, mean interval {np.mean(d) * 1000:.1f} ms, max {np.max(d) * 1000:.1f} ms')
    print(f'audio clicks: {len(clicks)}, white flashes: {len(flashes)}')
    offs = []
    for f in flashes:
        c = [t for t in clicks if -0.25 < f - t < 0.25]
        if c:
            offs.append((f - min(c, key=lambda t: abs(f - t))) * 1000)
    if not offs:
        print('no matched pairs')
        sys.exit(1)
    offs = np.array(offs)
    print(f'matched {len(offs)}: flash - click median {np.median(offs):+.1f} ms, p10 {np.percentile(offs, 10):+.1f}, p90 {np.percentile(offs, 90):+.1f}')


if __name__ == '__main__':
    main()
