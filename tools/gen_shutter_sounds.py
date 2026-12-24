#!/usr/bin/env python3
"""Synthesises the built-in shutter sounds (original, no recordings).

Writes 16-bit mono 44.1 kHz WAV files into app/src/main/res/raw/. Run from the repo root:
    python3 tools/gen_shutter_sounds.py
The sounds are short transients: noise bursts through simple filters plus a few sines
for the body. Each one is peak-normalised to a fixed level.
"""
import math
import os
import random
import struct
import wave

SR = 44100
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res", "raw")


def noise(seed, n):
    rng = random.Random(seed)
    return [rng.uniform(-1.0, 1.0) for _ in range(n)]


def highpass(xs, a=0.85):
    out, prev_x, prev_y = [], 0.0, 0.0
    for x in xs:
        y = a * (prev_y + x - prev_x)
        prev_x, prev_y = x, y
        out.append(y)
    return out


def lowpass(xs, a=0.12):
    out, y = [], 0.0
    for x in xs:
        y += a * (x - y)
        out.append(y)
    return out


class Mix:
    def __init__(self, seconds):
        self.n = int(seconds * SR)
        self.buf = [0.0] * self.n

    def add(self, start_s, samples, gain=1.0):
        s0 = int(start_s * SR)
        for i, v in enumerate(samples):
            j = s0 + i
            if j >= self.n:
                break
            self.buf[j] += v * gain

    def finish(self, peak, fade_ms=6.0):
        m = max(1e-9, max(abs(v) for v in self.buf))
        k = peak / m
        fade = int(SR * fade_ms / 1000)
        out = []
        for i, v in enumerate(self.buf):
            g = 1.0
            if i > self.n - fade:
                g = (self.n - i) / fade
            out.append(max(-1.0, min(1.0, v * k * g)))
        return out


def decay(n, tau):
    return [math.exp(-i / SR / tau) for i in range(n)]


def sine(freq, n):
    return [math.sin(2 * math.pi * freq * i / SR) for i in range(n)]


def burst(seed, dur, tau, hp=True, a=0.85):
    n = int(dur * SR)
    x = noise(seed, n)
    if hp:
        x = highpass(x, a)
    else:
        x = lowpass(x, 0.25)
    env = decay(n, tau)
    return [v * e for v, e in zip(x, env)]


def tone(freq, dur, tau):
    n = int(dur * SR)
    env = decay(n, tau)
    return [s * e for s, e in zip(sine(freq, n), env)]


def write(name, samples):
    path = os.path.join(OUT, name)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        frames = b"".join(struct.pack("<h", int(round(v * 32767))) for v in samples)
        w.writeframes(frames)
    print(name, len(samples) / SR, "s")


def classic():
    # Mechanical SLR-style: a sharp clack, a low thump, and a smaller mirror slap.
    m = Mix(0.30)
    m.add(0.0, burst(1, 0.06, 0.010), 1.0)
    m.add(0.0, tone(1900, 0.02, 0.004), 0.25)
    m.add(0.0, tone(170, 0.09, 0.035), 0.55)
    m.add(0.036, burst(2, 0.05, 0.016), 0.38)
    return m.finish(0.82)


def soft():
    # Quieter, rounder and darker: a padded thump with a gentle tail.
    m = Mix(0.36)
    m.add(0.0, burst(3, 0.12, 0.030, hp=False), 0.55)
    m.add(0.0, tone(240, 0.16, 0.050), 0.40)
    m.add(0.055, burst(4, 0.06, 0.018, hp=False), 0.25)
    return m.finish(0.55, fade_ms=12.0)


def crisp():
    # Short, bright and precise: one high tick with a small tail.
    m = Mix(0.16)
    m.add(0.0, burst(5, 0.05, 0.0055, a=0.92), 1.0)
    m.add(0.0, tone(3200, 0.02, 0.003), 0.40)
    m.add(0.0, tone(5200, 0.01, 0.002), 0.20)
    m.add(0.004, burst(6, 0.09, 0.030, a=0.8), 0.12)
    return m.finish(0.85)


def samsung():
    # Two quick transients ("shk-tak") with a short body, in the style of a phone shutter.
    m = Mix(0.32)
    m.add(0.0, burst(7, 0.05, 0.008, a=0.9), 0.70)
    m.add(0.075, burst(8, 0.07, 0.012, a=0.9), 0.90)
    m.add(0.075, tone(2600, 0.06, 0.020), 0.35)
    m.add(0.0, tone(400, 0.12, 0.050), 0.25)
    return m.finish(0.80)


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    write("shutter_classic.wav", classic())
    write("shutter_soft.wav", soft())
    write("shutter_crisp.wav", crisp())
    write("shutter_samsung.wav", samsung())
