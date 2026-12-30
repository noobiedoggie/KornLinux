#!/usr/bin/env python3
"""Crée le son de démarrage : trois saccades graves puis une note, 0,7 s. Demande numpy et ffmpeg."""
import os, subprocess
import numpy as np

SR = 48000
OUT = os.path.join(os.path.dirname(__file__), "../app/src/main/res/raw/glitch.ogg")
rng = np.random.default_rng(7)
mix = np.zeros(int(SR * 0.72))

def add(start, length, freq, gain, crush):
    t = np.arange(int(SR * length)) / SR
    tone = np.sin(2 * np.pi * freq * t) + 0.35 * np.sin(4 * np.pi * freq * t)
    held = np.repeat(tone[::crush], crush)[:len(t)]           # effet numérique
    env = np.minimum(1, t / 0.006) * np.minimum(1, (length - t) / 0.02)
    i = int(SR * start)
    mix[i:i + len(t)] += gain * env * held

for start, freq in ((0.00, 110), (0.07, 165), (0.12, 98), (0.22, 220), (0.27, 131)):
    add(start, 0.05, freq, 0.5, int(rng.integers(20, 60)))
t = np.arange(int(SR * 0.38)) / SR
mix[int(SR * 0.33):int(SR * 0.33) + len(t)] += 0.45 * np.sin(2 * np.pi * 110 * t) * np.exp(-9 * t) * np.minimum(1, t / 0.006)

spectrum = np.fft.rfft(mix)                                    # rien d'agressif au-dessus de 1,8 kHz
spectrum *= 1 / (1 + (np.fft.rfftfreq(len(mix), 1 / SR) / 1800) ** 6)
mix = np.fft.irfft(spectrum, len(mix))
mix *= 0.4 / np.abs(mix).max()
subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "f64le", "-ar", str(SR), "-ac", "1", "-i", "-",
                "-c:a", "libvorbis", "-q:a", "5", OUT], input=mix.tobytes(), check=True)
