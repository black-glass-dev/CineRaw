#!/usr/bin/env python3
"""Synthesises the built-in shutter sounds (original, no recordings).

Writes 16-bit mono 44.1 kHz WAV files into app/src/main/res/raw/. Run from the repo root:
    python3 tools/gen_shutter_sounds.py

Design (v0.2.4). The brief was a light, cinematic release, not a loud phone click:

* A leaf shutter is two mechanical events, not one. The blades spring open, then snap
  shut 25 to 45 ms later. Each event is a short band-limited contact (the metal touching
  its stop) plus a small ring of the blade at a low partial. The room is a faint,
  dark tail, so the sound reads as "in a lens", not "in a speaker".
* Energy above about 5 kHz is kept low on purpose. Harshness in a shutter sound comes
  from the 3 to 7 kHz presence band, so the crisp option stays narrow and below 4 kHz.
* Peaks sit around -14 dBFS (earlier builds peaked at about -2 dBFS). SoundPool still
  follows the media volume, so the level set here is the level the user hears by default.

Filters are RBJ biquads (bandpass, lowpass, highpass), so the spectra are controlled
rather than the one-pole approximations used before.
"""
import math
import os
import random
import struct
import wave

SR = 44100
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res", "raw")


# ---- filters -----------------------------------------------------------------

class Biquad:
    """Direct-form I biquad from RBJ audio EQ cookbook coefficients."""

    def __init__(self, b0, b1, b2, a0, a1, a2):
        self.b0, self.b1, self.b2 = b0 / a0, b1 / a0, b2 / a0
        self.a1, self.a2 = a1 / a0, a2 / a0
        self.x1 = self.x2 = self.y1 = self.y2 = 0.0

    def run(self, xs):
        out = []
        for x in xs:
            y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2 - self.a1 * self.y1 - self.a2 * self.y2
            self.x2, self.x1 = self.x1, x
            self.y2, self.y1 = self.y1, y
            out.append(y)
        return out


def _w(fc, q):
    w0 = 2 * math.pi * fc / SR
    return math.cos(w0), math.sin(w0) / (2 * q)


def bandpass(xs, fc, q=1.0):
    c, al = _w(fc, q)
    return Biquad(q * al, 0.0, -q * al, 1 + al, -2 * c, 1 - al).run(xs)


def lowpass(xs, fc, q=0.707):
    c, al = _w(fc, q)
    return Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al).run(xs)


def highpass(xs, fc, q=0.707):
    c, al = _w(fc, q)
    return Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al).run(xs)


# ---- sources -----------------------------------------------------------------

def noise(seed, seconds):
    rng = random.Random(seed)
    return [rng.uniform(-1.0, 1.0) for _ in range(int(seconds * SR))]


def sine(freq, seconds):
    return [math.sin(2 * math.pi * freq * i / SR) for i in range(int(seconds * SR))]


def envelope(xs, tau, attack=0.0003):
    """Instant-ish attack, exponential decay with time constant tau (seconds)."""
    out = []
    a = max(1, int(attack * SR))
    for i, x in enumerate(xs):
        t = i / SR
        g = math.exp(-t / tau)
        if i < a:
            g *= i / a
        out.append(x * g)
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

    def finish(self, peak, fade_ms=8.0):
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


def contact(seed, seconds, fc, q, tau, gain=1.0):
    """A metal contact: band-limited noise with a very fast decay."""
    x = bandpass(noise(seed, seconds), fc, q)
    return [v * g * gain for v, g in zip(x, envelope([1.0] * len(x), tau))]


def ring(freq, seconds, tau, gain=1.0):
    """A blade or stop ringing at one partial."""
    return [v * gain for v in envelope(sine(freq, seconds), tau)]


def room(seed, seconds, tau, gain):
    """A faint, dark tail: low-passed noise that dies in tens of milliseconds."""
    x = lowpass(noise(seed, seconds), 1800)
    return [v * gain for v in envelope(x, tau, attack=0.002)]


# ---- the four characters -----------------------------------------------------

def leaf():
    """CLASSIC: a small leaf shutter. Open snap, then the close 32 ms later."""
    m = Mix(0.22)
    m.add(0.0, contact(1, 0.02, 2400, 1.1, 0.0028, 0.55))
    m.add(0.0, ring(460, 0.05, 0.010, 0.20))
    m.add(0.0, ring(1040, 0.03, 0.0045, 0.14))
    m.add(0.032, contact(2, 0.02, 1700, 1.0, 0.0022, 0.38))
    m.add(0.032, ring(330, 0.04, 0.008, 0.16))
    m.add(0.0, room(3, 0.2, 0.018, 0.06))
    return m.finish(0.22)


def velvet():
    """SOFT: the leaf with the highs taken out, like a shutter behind a felt baffle."""
    m = Mix(0.20)
    open_snap = lowpass(noise(4, 0.05), 1400)
    m.add(0.0, envelope(open_snap, 0.010), 0.5)
    m.add(0.0, ring(190, 0.10, 0.022, 0.18))
    close = lowpass(noise(5, 0.04), 900)
    m.add(0.040, envelope(close, 0.008), 0.30)
    m.add(0.040, ring(150, 0.08, 0.020, 0.10))
    m.add(0.0, room(6, 0.2, 0.016, 0.05))
    return m.finish(0.17)


def glass():
    """CRISP: one short, narrow tick, kept below 4 kHz so it stays light."""
    m = Mix(0.07)
    m.add(0.0, contact(7, 0.02, 3300, 2.2, 0.0014, 0.5))
    m.add(0.0, ring(2900, 0.02, 0.0010, 0.12))
    m.add(0.0, ring(780, 0.03, 0.0035, 0.18))
    return m.finish(0.18)


def twostep():
    """SAMSUNG-style: a faint air hiss, then a soft tak. Two quiet events, not one hard one."""
    m = Mix(0.16)
    hiss = highpass(noise(8, 0.02), 3000)
    m.add(0.0, envelope(hiss, 0.004), 0.10)
    m.add(0.05, contact(9, 0.02, 2100, 1.3, 0.0026, 0.5))
    m.add(0.05, ring(620, 0.04, 0.009, 0.16))
    m.add(0.0, room(10, 0.16, 0.014, 0.05))
    return m.finish(0.19)


def write(name, samples):
    path = os.path.join(OUT, name)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        frames = b"".join(struct.pack("<h", int(round(v * 32767))) for v in samples)
        w.writeframes(frames)
    print(name, round(len(samples) / SR, 3), "s")


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    write("shutter_classic.wav", leaf())
    write("shutter_soft.wav", velvet())
    write("shutter_crisp.wav", glass())
    write("shutter_samsung.wav", twostep())
