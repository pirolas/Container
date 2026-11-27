#!/usr/bin/env python3
"""
Checks that the AAC track of a recording is aligned with the bit-exact WAV written on the same timeline
(both start at t = 0). A non-zero lag means the AAC priming compensation (MP4 edit list) is wrong.
Usage: python3 aac_vs_wav.py recording.mp4 recording_mpc.wav
"""
import subprocess
import sys

import numpy as np


def pcm(path, rate):
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-map', '0:a:0', '-ac', '1', '-ar', str(rate), '-f', 's16le', '-'],
                         capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def main():
    mp4, wav = sys.argv[1], sys.argv[2]
    rate = 48000
    a = pcm(mp4, rate)
    b = pcm(wav, rate)
    n = min(len(a), len(b), rate * 8)
    a, b = a[:n], b[:n]
    max_lag = rate // 10
    best, best_lag = -1e9, 0
    # coarse-to-fine cross-correlation over +-100 ms
    for lag in range(-max_lag, max_lag + 1):
        if lag >= 0:
            c = float(np.dot(a[lag:], b[:n - lag]))
        else:
            c = float(np.dot(a[:n + lag], b[-lag:]))
        if c > best:
            best, best_lag = c, lag
    print(f'AAC track vs WAV: lag {best_lag} samples ({best_lag * 1000 / rate:+.2f} ms); positive = AAC later')
    print(f'durations: mp4 audio {len(pcm(mp4, rate)) / rate:.3f} s, wav {len(pcm(wav, rate)) / rate:.3f} s')


if __name__ == '__main__':
    main()
