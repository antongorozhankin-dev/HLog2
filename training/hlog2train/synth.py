"""Synthetic Russian/NATO callsign corpus built with eSpeak NG.

The real labelled corpus is tiny (a few hours of round-table audio with a very
skewed callsign distribution), so a CTC model memorises it instead of learning
the phonetic alphabet.  This module generates an unlimited, token-balanced
corpus of phonetic callsigns spoken by many eSpeak voices / rates / pitches,
band-limited to the SSB channel (300-2700 Hz) and stored in the same split
format as ``tools/hlogdata export``.

Usage (from the repository root)::

    training/.venv/bin/python -m training.hlog2train.synth \
        --out /tmp/synth-dataset --train 1000 --val 80

``espeak-ng`` must be installed, or ``ESPEAK_BIN`` / ``ESPEAK_LIB_DIR`` /
``ESPEAK_DATA_PATH`` can point to a local binary and its shared library/data.
"""

from __future__ import annotations

import argparse
import json
import os
import random
import shutil
import subprocess
import sys
import tempfile
import wave
from pathlib import Path

import numpy as np

from .tokens import TOKENS

RU_WORD_VARIANTS: dict[str, tuple[str, ...]] = {
    "A": ("Анна", "Алексей", "Антон"),
    "B": ("Борис", "Богдан"),
    "C": ("Цапля", "Цезарь"),
    "D": ("Дмитрий",),
    "E": ("Елена",),
    "F": ("Фёдор",),
    "G": ("Григорий",),
    "H": ("Харитон",),
    "I": ("Иван",),
    "J": ("Женя", "Джон", "Йот"),
    "K": ("Константин",),
    "L": ("Леонид",),
    "M": ("Михаил", "Мария"),
    "N": ("Николай",),
    "O": ("Ольга",),
    "P": ("Павел", "Пётр"),
    "Q": ("Щука",),
    "R": ("Роман", "Радио"),
    "S": ("Сергей",),
    "T": ("Тамара",),
    "U": ("Ульяна",),
    "V": ("Василий",),
    "W": ("Виктор", "Уильям"),
    "X": ("Ксения",),
    "Y": ("Юрий",),
    "Z": ("Зинаида", "Зоя"),
    "0": ("ноль", "нуль"),
    "1": ("один", "раз"),
    "2": ("два",),
    "3": ("три",),
    "4": ("четыре",),
    "5": ("пять",),
    "6": ("шесть",),
    "7": ("семь",),
    "8": ("восемь",),
    "9": ("девять",),
    "/": ("дробь",),
}

NATO_WORDS: dict[str, str] = {
    "A": "alfa", "B": "bravo", "C": "charlie", "D": "delta", "E": "echo",
    "F": "foxtrot", "G": "golf", "H": "hotel", "I": "india", "J": "juliett",
    "K": "kilo", "L": "lima", "M": "mike", "N": "november", "O": "oscar",
    "P": "papa", "Q": "quebec", "R": "romeo", "S": "sierra", "T": "tango",
    "U": "uniform", "V": "victor", "W": "whiskey", "X": "xray",
    "Y": "yankee", "Z": "zulu",
    "0": "zero", "1": "one", "2": "two", "3": "three", "4": "four",
    "5": "five", "6": "six", "7": "seven", "8": "eight", "9": "nine",
    "/": "slash",
}

#: Ordinary conversation used as filler around callsigns in dialogue-style
#: clips.  Real operators say callsigns inside normal speech ("добрый вечер,
#: здесь ... как слышно, приём"), while the CTC target contains only the
#: callsign tokens.  Without such negative context a synthetic-trained model
#: turns every ordinary word into callsign letters.
RU_FILLER: tuple[str, ...] = (
    "добрый вечер",
    "доброе утро",
    "доброго времени суток",
    "всем привет",
    "приветствую всех",
    "рад вас слышать",
    "как меня слышно",
    "как принимаете",
    "как меня поняли",
    "слышно хорошо",
    "слышно громко",
    "слышно тихо",
    "проходит нормально",
    "прохождение сегодня хорошее",
    "погода хорошая",
    "на улице солнечно",
    "ветер сильный",
    "температура двадцать градусов",
    "рапорт пять девять",
    "вам пять девять",
    "сигнал громкий",
    "сигнал слабый",
    "семьдесят три",
    "всего доброго",
    "до связи",
    "до встречи",
    "спасибо за информацию",
    "спасибо за связь",
    "пожалуйста",
    "понял",
    "принял",
    "хорошо",
    "ладно",
    "да",
    "нет",
    "повторите пожалуйста",
    "ещё раз",
    "не совсем понял",
    "говорите громче",
    "говорите тише",
    "есть небольшая помеха",
    "шум на частоте",
    "антенна направленная",
    "трансивер самодельный",
    "мощность сто ватт",
    "частота три тысячи шестьсот двадцать",
    "работаю на восьмидесяти метрах",
    "живу в городе",
    "моя область",
    "наш район",
    "погода меняется",
    "вчера было тепло",
    "сегодня прохладно",
    "завтра обещают дождь",
    "утром тихо",
    "вечером много станций",
    "сейчас время семь часов",
    "минут через двадцать",
    "час назад",
    "это мой новый микрофон",
    "компьютер и усилитель",
    "источник питания",
    "заземление хорошее",
    "кабель длинный",
    "мачта высокая",
    "крыша дома",
    "работа идёт нормально",
    "отпуск закончился",
    "машина в гараже",
    "расскажите подробнее",
    "слушаю внимательно",
    "спасибо большое",
    "очень приятно",
    "продолжайте",
    "передаю слово",
    "ваша очередь",
    "давайте начнём",
    "кто ещё на связи",
    "все слышат хорошо",
    "небольшая задержка",
    "всё понятно",
    "вопросов нет",
    "ответ простой",
    "проверка связи",
    "проверяю аппаратуру",
    "микрофон работает",
    "наушники мешают",
    "громкость нормальная",
    "качество хорошее",
    "слышу отлично",
    "небольшой треск",
    "фон переменного тока",
    "послезавтра выходной",
    "в выходные на даче",
    "в городе шумно",
)

EN_FILLER: tuple[str, ...] = (
    "good evening",
    "good morning",
    "hello everyone",
    "glad to hear you",
    "how copy",
    "how do you copy",
    "how am i coming in",
    "you are loud and clear",
    "you are weak",
    "signal report is five nine",
    "five nine both ways",
    "you are five nine plus",
    "seven three",
    "thanks for the contact",
    "nice to meet you",
    "thanks for the information",
    "over",
    "roger",
    "copy that",
    "standing by",
    "listening",
    "please repeat",
    "say again",
    "name is",
    "i live in the city",
    "my antenna is a dipole",
    "power is one hundred watts",
    "the weather is nice today",
    "it is raining",
    "windy today",
    "temperature is twenty degrees",
    "radio and amplifier",
    "microphone is working",
    "frequency is clear",
    "forty meters",
    "eighty meters",
    "there is some noise",
    "signal is strong",
    "signal is weak",
    "wait a moment",
    "one moment please",
    "go ahead",
    "continue please",
    "take your time",
    "good luck",
    "see you later",
    "have a nice day",
    "talk to you soon",
    "i am new here",
    "many stations today",
    "the band is open",
    "the band is quiet",
    "my location is",
    "working portable",
    "in the car",
    "at home",
    "this is my station",
    "checking the equipment",
    "everything is fine",
    "no problems here",
    "understood",
    "confirmed",
    "absolutely",
    "not really",
    "maybe later",
    "yesterday was warm",
    "tomorrow will be cold",
    "in the morning",
    "in the evening",
    "right now",
    "twenty minutes",
    "one hour ago",
    "my new microphone",
    "power supply",
    "long cable",
    "high tower",
    "roof of the house",
    "work is going well",
    "vacation is over",
    "car is in the garage",
    "tell me more",
    "listening carefully",
)

RU_VOICES = [
    "ru", "ru+m1", "ru+m2", "ru+m3", "ru+m4", "ru+m5", "ru+m6",
    "ru+m7", "ru+f1", "ru+f2", "ru+f3", "ru+f4", "ru+f5",
    "ru-cl", "ru-lv", "ru+croak", "ru+whisper",
]
EN_VOICES = ["en-us", "en-gb", "en-us+m3", "en-us+f3", "en-gb+m4", "en-gb+f2"]

PREFIXES = [
    "R", "RA", "RC", "RD", "RF", "RG", "RK", "RL", "RM", "RN", "RO",
    "RP", "RQ", "RR", "RS", "RT", "RU", "RV", "RW", "RX", "RY", "RZ",
    "UA", "UB", "UC", "UD", "UE", "UF", "UG", "UH", "UI", "UK", "UL",
    "UM", "UN", "UO", "UP", "UQ", "UR", "US", "UT", "UU", "UV", "UW",
    "UX", "UY", "UZ", "DL", "DM", "EA", "EU", "EW", "F", "G", "HA",
    "JA", "K", "LY", "LZ", "OK", "OM", "SP", "VE", "W", "YO",
]
LETTERS = list("ABCDEFGHIJKLMNOPQRSTUVWXYZ")
DIGITS = list("0123456789")
SUFFIXES = ["", "", "", "", "", "", "", "/P", "/M", "/QRP", "/1", "/2"]

SAMPLE_RATE = 16000


def espeak_command() -> tuple[str, dict[str, str]]:
    """Locates eSpeak NG, supporting a locally extracted copy via env vars."""
    binary = os.environ.get("ESPEAK_BIN") or shutil.which("espeak-ng")
    if not binary:
        raise RuntimeError(
            "espeak-ng не найден: установите его или задайте ESPEAK_BIN "
            "(и при необходимости ESPEAK_LIB_DIR / ESPEAK_DATA_PATH)"
        )
    env = dict(os.environ)
    lib_dir = os.environ.get("ESPEAK_LIB_DIR")
    if lib_dir:
        current = env.get("LD_LIBRARY_PATH", "")
        env["LD_LIBRARY_PATH"] = lib_dir + (":" + current if current else "")
    data_path = os.environ.get("ESPEAK_DATA_PATH")
    if data_path:
        env["ESPEAK_DATA_PATH"] = data_path
    return binary, env


def trim_silence(audio: np.ndarray, threshold: float = 0.008) -> np.ndarray:
    if audio.size == 0:
        return audio
    index = np.where(np.abs(audio) > threshold)[0]
    if index.size == 0:
        return audio[:1]
    low = max(0, int(index[0]) - int(0.01 * SAMPLE_RATE))
    high = min(audio.size, int(index[-1]) + int(0.02 * SAMPLE_RATE))
    return audio[low:high]


def resample(audio: np.ndarray, source_rate: int, target_rate: int) -> np.ndarray:
    if source_rate == target_rate or audio.size < 2:
        return audio.astype(np.float32)
    length = max(2, int(round(audio.size * target_rate / source_rate)))
    positions = np.linspace(0.0, audio.size - 1, length, dtype=np.float64)
    return np.interp(positions, np.arange(audio.size), audio).astype(np.float32)


def bandpass(audio: np.ndarray, low: float = 300.0, high: float = 2700.0) -> np.ndarray:
    """SSB band-pass with short raised-cosine edges."""
    if audio.size < 8:
        return audio
    spectrum = np.fft.rfft(audio)
    freqs = np.fft.rfftfreq(audio.size, 1.0 / SAMPLE_RATE)
    edge = 40.0
    weight = np.ones_like(freqs)
    weight[freqs < low - edge] = 0.0
    weight[freqs > high + edge] = 0.0
    ramp_in = (freqs >= low - edge) & (freqs < low + edge)
    weight[ramp_in] = 0.5 - 0.5 * np.cos(
        np.pi * (freqs[ramp_in] - (low - edge)) / (2.0 * edge)
    )
    ramp_out = (freqs > high - edge) & (freqs <= high + edge)
    weight[ramp_out] = 0.5 + 0.5 * np.cos(
        np.pi * (freqs[ramp_out] - (high - edge)) / (2.0 * edge)
    )
    spectrum *= weight
    return np.fft.irfft(spectrum, n=audio.size).astype(np.float32)


def speak(
    text: str,
    voice: str,
    speed: int,
    pitch: int,
    binary: str,
    env: dict[str, str],
) -> np.ndarray:
    handle, temp_name = tempfile.mkstemp(suffix=".wav")
    os.close(handle)
    path = Path(temp_name)
    try:
        subprocess.run(
            [binary, "-v", voice, "-s", str(speed), "-p", str(pitch),
             "-w", str(path), text],
            env=env,
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        with wave.open(str(path), "rb") as wav:
            rate = wav.getframerate()
            raw = wav.readframes(wav.getnframes())
        audio = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
        return trim_silence(resample(audio, rate, SAMPLE_RATE))
    finally:
        try:
            path.unlink()
        except OSError:
            pass


def make_callsign(rng: random.Random) -> str:
    prefix = rng.choice(PREFIXES)
    digit = rng.choice(DIGITS)
    tail_length = rng.choices([1, 2, 3, 4], weights=[2, 4, 4, 2])[0]
    tail = "".join(rng.choice(LETTERS) for _ in range(tail_length))
    suffix = rng.choices(SUFFIXES, weights=[8, 8, 8, 8, 8, 8, 8, 1, 1, 0.5, 0.4, 0.4])[0]
    return prefix + digit + tail + suffix


#: Average speech spectrum of the real SSB recordings relative to dry TTS:
#: the radio/microphone chain strongly lifts 1-2.3 kHz and cuts above 2.7 kHz.
_SSB_EQ_FREQS = np.array(
    [300, 350, 450, 550, 650, 750, 900, 1100, 1300, 1500, 1750, 2000, 2250, 2500, 2750],
    dtype=np.float64,
)
_SSB_EQ_GAINS_DB = np.array(
    [1.0, 1.5, 1.0, 0.0, 0.0, 0.0, 3.5, 8.0, 11.0, 13.0, 13.0, 12.0, 10.0, 7.0, 0.0],
    dtype=np.float64,
)


def equalize_ssb(audio: np.ndarray) -> np.ndarray:
    """Applies the average real-channel spectral tilt to dry synthetic speech."""
    if audio.size < 8:
        return audio.astype(np.float32)
    spectrum = np.fft.rfft(audio)
    freqs = np.fft.rfftfreq(audio.size, 1.0 / SAMPLE_RATE)
    gain_db = np.interp(
        np.log(np.maximum(freqs, 100.0)),
        np.log(_SSB_EQ_FREQS),
        _SSB_EQ_GAINS_DB,
        left=float(_SSB_EQ_GAINS_DB[0]),
        right=0.0,
    )
    gain = 10.0 ** (gain_db / 20.0)
    gain[freqs < 220.0] = 0.0
    gain[freqs > 2800.0] = 0.0
    return np.fft.irfft(spectrum * gain, n=audio.size).astype(np.float32)


def simulate_ssb_channel(
    audio: np.ndarray,
    rng: np.random.Generator,
) -> np.ndarray:
    """Adds spectral tilt, receiver AGC, SSB band noise and limiting to dry TTS.

    Real round-table recordings differ sharply from clean synthetic speech:
    the average speech spectrum is much brighter around 1-2 kHz, the receiver
    AGC compresses dynamics (crest factor ~11 dB instead of ~19 dB), and the
    channel noise / station activity fills the gaps between words.  A model
    trained on clean TTS therefore learns to rely on silence and transfers
    poorly to the microphone recordings.  This function matches the measured
    frame-energy and spectral statistics of the real training clips.
    """
    if audio.size < 16:
        return audio.astype(np.float32)
    x = equalize_ssb(np.asarray(audio, dtype=np.float32))
    # Automatic gain control / speech compressor with a short look-ahead
    # envelope; keeps the radio's dense, flattened dynamics.
    alpha = float(rng.uniform(0.40, 0.58))
    window = max(16, int(SAMPLE_RATE * rng.uniform(0.018, 0.035)))
    energy = np.convolve(
        np.square(x, dtype=np.float64), np.ones(window) / window, mode="same"
    )
    envelope = np.sqrt(energy + 1e-8)
    reference = float(np.percentile(envelope, 80)) + 1e-8
    gain = np.clip((envelope / reference) ** (-alpha), 0.05, 50.0)
    x = (x * gain).astype(np.float32)
    rms = float(np.sqrt(np.mean(np.square(x, dtype=np.float64)) + 1e-12))
    x = x / rms * 0.15

    # Band-limited channel noise, roughly 13 dB below the speech.
    snr_db = float(rng.uniform(13.0, 17.0))
    color = float(rng.uniform(-0.1, 0.25))
    n = x.size
    noise = rng.standard_normal(n).astype(np.float32)
    spectrum = np.fft.rfft(noise)
    freqs = np.fft.rfftfreq(n, 1.0 / SAMPLE_RATE)
    spectrum *= 1.0 / np.maximum(freqs, 100.0) ** (color / 2.0)
    low = float(rng.uniform(220.0, 320.0))
    high = float(rng.uniform(2650.0, 2850.0))
    spectrum[(freqs < low) | (freqs > high)] = 0.0
    noise = np.fft.irfft(spectrum, n=n).astype(np.float32)
    noise /= float(np.sqrt(np.mean(np.square(noise, dtype=np.float64)) + 1e-12))
    y = x + noise * np.float32(0.15 * 10.0 ** (-snr_db / 20.0))

    # Slow QSB fading is part of the HF channel.
    if rng.random() < 0.35:
        times = np.arange(n, dtype=np.float32) / SAMPLE_RATE
        rate = float(rng.uniform(0.15, 1.5))
        phase = float(rng.uniform(0.0, 2.0 * np.pi))
        depth = float(rng.uniform(0.1, 0.45))
        envelope_fade = 1.0 - depth * (0.5 + 0.5 * np.sin(
            2.0 * np.pi * rate * times + phase
        ))
        y = y * envelope_fade.astype(np.float32)

    # Receiver / microphone soft limiter + output level.
    clip_k = float(rng.uniform(2.8, 4.2))
    rms = float(np.sqrt(np.mean(np.square(y, dtype=np.float64)) + 1e-12))
    y = np.tanh(y / (clip_k * rms)) * (clip_k * rms)
    peak = float(np.max(np.abs(y))) if y.size else 0.0
    if peak > 0:
        y = y / peak * float(rng.uniform(0.78, 0.92))
    return np.clip(y, -1.0, 1.0).astype(np.float32)


def add_noise_floor(
    audio: np.ndarray,
    rng: np.random.Generator,
    snr_db: float = 30.0,
) -> np.ndarray:
    """Adds low-level band-limited background noise (no digital silence)."""
    if audio.size == 0:
        return audio.astype(np.float32)
    noise = rng.standard_normal(audio.size).astype(np.float32)
    spectrum = np.fft.rfft(noise)
    freqs = np.fft.rfftfreq(noise.size, 1.0 / SAMPLE_RATE)
    spectrum[(freqs < 180.0) | (freqs > 3600.0)] = 0.0
    noise = np.fft.irfft(spectrum, n=noise.size).astype(np.float32)
    rms = float(np.sqrt(np.mean(np.square(noise, dtype=np.float64)) + 1e-12))
    noise /= rms
    signal_rms = float(np.sqrt(np.mean(np.square(audio, dtype=np.float64)) + 1e-12))
    return (audio + noise * np.float32(signal_rms * 10.0 ** (-snr_db / 20.0))).astype(np.float32)


def simulate_phone_channel(
    audio: np.ndarray,
    rng: np.random.Generator,
) -> np.ndarray:
    """Models a phone microphone next to a radio speaker.

    Measured on real captures from the target phone (SM-A376E, post-MicChain):
    the spectrum peaks at 400-500 Hz and then drops by ~12-16 dB from 600 Hz
    upwards, staying there up to 2.7 kHz.  The effective response is a steep
    broad shelf (cut around 550-750 Hz, plateau 12-17 dB down) plus a small
    400 Hz resonance, gentle extra roll-off, room tail, mild compression and a
    low noise floor.  Parameters are randomised, and 20% of clips get a milder
    tilt so the model does not overfit one specific speaker/phone pair.
    """
    if audio.size < 16:
        return audio.astype(np.float32)
    x = np.asarray(audio, dtype=np.float64)
    n = x.size

    # Radio/mic background noise enters before the acoustic path.
    snr_db = float(rng.uniform(22.0, 40.0))
    signal_rms = float(np.sqrt(np.mean(x * x) + 1e-12))
    noise = rng.standard_normal(n)
    noise *= signal_rms * 10.0 ** (-snr_db / 20.0) / max(
        1e-12, float(np.sqrt(np.mean(noise * noise)))
    )
    x = x + noise

    spectrum = np.fft.rfft(x)
    freqs = np.fft.rfftfreq(n, 1.0 / SAMPLE_RATE)
    f = np.maximum(freqs, 60.0)

    mild = rng.random() < 0.20
    strength = float(rng.uniform(0.45, 0.80)) if mild else float(rng.uniform(0.85, 1.20))
    cut = float(rng.uniform(540.0, 740.0))
    steep = float(rng.uniform(3.8, 6.5))
    plateau = float(rng.uniform(12.0, 16.5)) * strength
    gain_db = -plateau / (1.0 + np.exp(-steep * np.log2(f / cut)))
    slope = float(rng.uniform(0.4, 2.0))
    gain_db -= slope * np.maximum(0.0, np.log2(f / 1100.0))
    peak_f = float(rng.uniform(350.0, 470.0))
    peak_gain = float(rng.uniform(1.0, 4.5))
    gain_db += peak_gain * np.exp(-0.5 * (np.log2(f / peak_f) / 0.38) ** 2)
    # The app's MicChain: 4th-order high-pass 300 Hz, 4th-order low-pass 2700 Hz.
    gain_db -= 10.0 * np.log10(1.0 + (280.0 / f) ** 4)
    gain_db -= 10.0 * np.log10(1.0 + (f / 2750.0) ** 8)
    x = np.fft.irfft(spectrum * 10.0 ** (gain_db / 20.0), n=n)

    # Small room / handset reflection: short exponentially decaying tail.
    if rng.random() < 0.40:
        decay_ms = float(rng.uniform(10.0, 40.0))
        length = max(8, int(SAMPLE_RATE * decay_ms / 1000.0))
        impulse = rng.standard_normal(length)
        impulse *= np.exp(-np.arange(length) / (length / 3.5))
        impulse[0] = 1.0
        impulse /= max(1e-9, float(np.sqrt(np.sum(impulse * impulse))))
        wet = float(rng.uniform(0.04, 0.16))
        tail = np.convolve(x, impulse)[:n]
        x = (1.0 - wet) * x + wet * tail

    # Mild microphone/limiter compression (much lighter than the SSB AGC).
    alpha = float(rng.uniform(0.08, 0.22))
    window = max(16, int(SAMPLE_RATE * rng.uniform(0.02, 0.04)))
    energy = np.convolve(x * x, np.ones(window) / window, mode="same")
    envelope = np.sqrt(energy + 1e-9)
    reference = float(np.percentile(envelope, 80)) + 1e-9
    x *= np.clip((envelope / reference) ** (-alpha), 0.2, 4.0)

    rms = float(np.sqrt(np.mean(x * x) + 1e-12))
    if rms > 0:
        x = x / rms * float(rng.uniform(0.05, 0.12))
    # MicChain soft saturator: x / sqrt(1 + x^2).
    x = x / np.sqrt(1.0 + x * x)
    peak = float(np.max(np.abs(x))) if x.size else 0.0
    if peak > 0:
        x = x / peak * float(rng.uniform(0.45, 0.85))
    return np.clip(x, -1.0, 1.0).astype(np.float32)

def pad_silence(audio: np.ndarray, rng: random.Random) -> np.ndarray:
    """Adds realistic leading/trailing silence so boundaries are not fixed."""
    pre = int(rng.uniform(0.0, 0.45) * SAMPLE_RATE)
    post = int(rng.uniform(0.05, 0.55) * SAMPLE_RATE)
    out = np.zeros(pre + audio.size + post, dtype=np.float32)
    out[pre : pre + audio.size] = audio
    return out


def callsign_words(callsign: str, alphabet: str, rng: random.Random) -> list[str]:
    if alphabet == "ru":
        return [rng.choice(RU_WORD_VARIANTS[token]) for token in callsign]
    return [NATO_WORDS[token] for token in callsign]


def clip_text(callsigns: list[str], alphabet: str, rng: random.Random) -> str:
    phrases = [
        " ".join(callsign_words(callsign, alphabet, rng))
        for callsign in callsigns
    ]
    return ". ".join(phrases)


def make_dialogue(
    rng: random.Random, alphabet: str
) -> tuple[str, list[str], str]:
    """Builds a realistic transmission with ordinary speech and callsigns.

    Returns ``(text, callsigns, status)``.  Callsigns are inserted at the
    beginning, middle or end of conversational filler and may be repeated, as
    on the air.  Some clips contain no callsign at all (``status='noise'``)
    so the model learns to output blanks on ordinary radio speech.
    """
    filler = RU_FILLER if alphabet == "ru" else EN_FILLER
    roll = rng.random()
    if roll < 0.14:
        count = rng.randint(1, 4)
        phrases = [rng.choice(filler) for _ in range(count)]
        return ", ".join(phrases), [], "noise"

    if roll < 0.42:
        # Short pure-callsign clip (keeps the easy phonetic-alphabet task).
        callsigns = [make_callsign(rng) for _ in range(rng.choices([1, 2], [7, 3])[0])]
        if rng.random() < 0.25:
            callsigns.append(callsigns[rng.randrange(len(callsigns))])
        text = clip_text(callsigns, alphabet, rng)
        return text, callsigns, "labeled"

    n_calls = rng.choices([1, 2, 3], weights=[6, 3, 1])[0]
    callsigns = [make_callsign(rng) for _ in range(n_calls)]
    if rng.random() < 0.25:
        position = rng.randrange(len(callsigns))
        callsigns.insert(position + 1, callsigns[position])
    # Dialogue length: short with one phrase or long with several, matching
    # real 10-20 s VAD clips.
    long_clip = rng.random() < 0.6
    n_filler = (
        rng.randint(2, 5) if long_clip else rng.randint(0, 1)
    )
    callsign_texts = [
        " ".join(callsign_words(callsign, alphabet, rng))
        for callsign in callsigns
    ]
    # Distribute filler phrases into the gaps before, between and after the
    # callsigns while preserving the spoken order of the callsigns.
    gaps: list[list[str]] = [[] for _ in range(len(callsigns) + 1)]
    for _ in range(n_filler):
        gaps[rng.randrange(len(gaps))].append(rng.choice(filler))
    parts: list[str] = []
    for gap_index, gap in enumerate(gaps):
        parts.extend(gap)
        if gap_index < len(callsign_texts):
            parts.append(callsign_texts[gap_index])
    # Mix commas and full stops so pauses and prosody vary between clips.
    if not parts:
        return "", [], "noise"
    text = parts[0]
    for part in parts[1:]:
        separator = ". " if rng.random() < 0.45 else ", "
        text += separator + part
    return text, callsigns, "labeled"


def make_short(rng: random.Random, alphabet: str) -> tuple[str, list[str], str]:
    """Short transmission with one or two callsigns (the dominant on-air form).

    Mirrors the target usage: a station often sends its callsign twice, or two
    stations exchange callsigns back-to-back, sometimes with a little ordinary
    speech.  A small share of clips has no callsign at all so the model can
    reject ordinary speech and noise.
    """
    filler = RU_FILLER if alphabet == "ru" else EN_FILLER
    roll = rng.random()
    if roll < 0.10:
        count = rng.randint(1, 3)
        return ", ".join(rng.choice(filler) for _ in range(count)), [], "noise"
    if roll < 0.22:
        # Short dialogue: 1-2 callsigns surrounded by one or two filler phrases.
        callsigns = [make_callsign(rng) for _ in range(rng.choices([1, 2], [7, 3])[0])]
        call_texts = [" ".join(callsign_words(c, alphabet, rng)) for c in callsigns]
        parts: list[str] = []
        for index, call_text in enumerate(call_texts):
            if rng.random() < 0.7:
                parts.append(rng.choice(filler))
            parts.append(call_text)
        if rng.random() < 0.5:
            parts.append(rng.choice(filler))
        text = parts[0]
        for part in parts[1:]:
            text += (". " if rng.random() < 0.5 else ", ") + part
        return text, callsigns, "labeled"

    mode = rng.random()
    if mode < 0.45:
        callsigns = [make_callsign(rng), make_callsign(rng)]
    elif mode < 0.75:
        callsign = make_callsign(rng)
        callsigns = [callsign, callsign]
    else:
        callsigns = [make_callsign(rng)]
    text = clip_text(callsigns, alphabet, rng)
    return text, callsigns, "labeled"


class PiperBackend:
    """Neural TTS backend (Piper); optional and imported lazily."""

    def __init__(self, model_dir: Path) -> None:
        try:
            import piper_tts as piper  # type: ignore
        except ImportError:
            try:
                import piper  # type: ignore
            except ImportError as exc:
                raise RuntimeError(
                    "для --backend piper нужен пакет piper-tts в этом окружении"
                ) from exc
        self.piper = piper
        models = sorted(model_dir.glob("*.onnx"))
        if not models:
            raise RuntimeError(f"в {model_dir} нет голосов Piper (*.onnx)")
        self.voices = {"ru": [], "en": []}
        for path in models:
            language = "en" if path.name.startswith("en") else "ru"
            self.voices[language].append(
                (path.stem, piper.PiperVoice.load(str(path)))
            )
        self.env: dict[str, str] = {}

    def synthesize(self, text: str, voice: str, rng: random.Random) -> np.ndarray:
        voice_id, model = voice
        config = self.piper.SynthesisConfig(
            length_scale=rng.uniform(0.85, 1.35),
            noise_scale=rng.uniform(0.3, 0.8),
            noise_w_scale=rng.uniform(0.2, 0.6),
            sentence_silence=rng.uniform(0.1, 0.35),
        )
        pieces = []
        for chunk in model.synthesize(text, config):
            pieces.append(chunk.audio_float_array)
            pieces.append(np.zeros(int(0.02 * chunk.sample_rate), dtype=np.float32))
        if not pieces:
            return np.zeros(0, dtype=np.float32)
        audio = np.concatenate(pieces).astype(np.float32)
        return trim_silence(resample(audio, chunk.sample_rate, SAMPLE_RATE))


def make_espeak_backend() -> tuple:
    binary, env = espeak_command()

    def synthesize(text: str, voice: str, rng: random.Random) -> np.ndarray:
        ru = voice.startswith("ru")
        speed = rng.randint(125, 195 if ru else 175)
        pitch = rng.randint(25, 75)
        return speak(text, voice, speed, pitch, binary, env)

    return synthesize


def build_corpus(
    out_dir: Path,
    train_count: int,
    val_count: int,
    seed: int,
    backend: str = "espeak",
    piper_dir: Path | None = None,
    channel: bool = True,
    style: str = "dialogue",
    channel_mode: str = "ssb",
) -> dict[str, int]:
    out_dir = out_dir.resolve()
    clips_dir = out_dir / "clips"
    splits_dir = out_dir / "splits"
    clips_dir.mkdir(parents=True, exist_ok=True)
    splits_dir.mkdir(parents=True, exist_ok=True)
    for old in clips_dir.glob("*.wav"):
        old.unlink()

    piper_backend: PiperBackend | None = None
    espeak_synth = None
    if backend == "piper":
        if piper_dir is None:
            raise RuntimeError("для --backend piper нужен --piper-dir")
        piper_backend = PiperBackend(piper_dir)
        if not piper_backend.voices["en"]:
            print("  предупреждение: английских голосов Piper нет, только ru", flush=True)
    else:
        espeak_synth = make_espeak_backend()

    rng = random.Random(seed)
    np_rng = np.random.default_rng(seed)
    written = 0
    for split, count, base in (("train", train_count, 1), ("val", val_count, 200001)):
        rows: list[str] = []
        for index in range(count):
            clip_id = base + index
            alphabet = "en" if rng.random() < 0.20 else "ru"
            if style == "dialogue":
                text, callsigns, status = make_dialogue(rng, alphabet)
            elif style == "short":
                text, callsigns, status = make_short(rng, alphabet)
            else:
                n_calls = rng.choices([1, 2, 3, 4], weights=[5, 3, 1.3, 0.4])[0]
                callsigns = [make_callsign(rng) for _ in range(n_calls)]
                # Real operators often repeat the same callsign twice in a row.
                if callsigns and rng.random() < 0.30:
                    position = rng.randrange(len(callsigns))
                    callsigns.insert(position + 1, callsigns[position])
                text = clip_text(callsigns, alphabet, rng)
                status = "labeled"
            if piper_backend is not None:
                choices = piper_backend.voices[alphabet]
                if not choices:
                    alphabet = "ru"
                    choices = piper_backend.voices["ru"]
                voice = rng.choice(choices)
                voice_name = voice[0]
                audio = piper_backend.synthesize(text, voice, rng)
            else:
                voice_name = rng.choice(EN_VOICES if alphabet == "en" else RU_VOICES)
                audio = espeak_synth(text, voice_name, rng)
            audio = bandpass(audio)
            audio = pad_silence(audio, rng)
            mode = channel_mode
            if not channel:
                mode = "clean"
            if mode == "mixed":
                pick = np_rng.random()
                if pick < 0.32:
                    mode = "ssb"
                elif pick < 0.72:
                    mode = "phone"
                elif pick < 0.88:
                    mode = "clean"
                else:
                    mode = "soft"
            if mode == "ssb":
                audio = simulate_ssb_channel(audio, np_rng)
            elif mode == "phone":
                audio = simulate_phone_channel(audio, np_rng)
            elif mode == "soft":
                audio = add_noise_floor(audio, np_rng, snr_db=float(np_rng.uniform(22.0, 38.0)))
                peak = float(np.max(np.abs(audio))) if audio.size else 0.0
                if peak > 0:
                    audio = audio / peak * rng.uniform(0.45, 0.9)
            else:
                audio = add_noise_floor(audio, np_rng, snr_db=float(np_rng.uniform(26.0, 42.0)))
                peak = float(np.max(np.abs(audio))) if audio.size else 0.0
                if peak > 0:
                    audio = audio / peak * rng.uniform(0.35, 0.9)
            audio = np.clip(audio, -1.0, 1.0).astype(np.float32)
            if audio.size < int(0.15 * SAMPLE_RATE):
                continue
            name = f"{clip_id:06d}.wav"
            with wave.open(str(clips_dir / name), "wb") as wav:
                wav.setnchannels(1)
                wav.setsampwidth(2)
                wav.setframerate(SAMPLE_RATE)
                wav.writeframes((audio * 32767.0).astype("<i2").tobytes())
            duration_ms = int(round(audio.size * 1000.0 / SAMPLE_RATE))
            row = {
                "id": clip_id,
                "clip": f"clips/{name}",
                "source": f"synth/{alphabet}/{voice_name}",
                "startMs": 0,
                "endMs": duration_ms,
                "durationMs": duration_ms,
                "status": status,
                "callsign": ",".join(callsigns),
                "callsigns": callsigns,
                "tokens": list("".join(callsigns)),
            }
            rows.append(json.dumps(row, ensure_ascii=False))
            written += 1
            if written % 100 == 0:
                print(f"  синтезировано {written} клипов", flush=True)
        (splits_dir / f"{split}.jsonl").write_text(
            "\n".join(rows) + "\n", encoding="utf-8"
        )
    (splits_dir / "tokens.txt").write_text(
        "\n".join(TOKENS) + "\n", encoding="utf-8"
    )
    return {"train": train_count, "val": val_count, "written": written}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="python -m training.hlog2train.synth",
        description="Синтетический русский/NATO корпус позывных (eSpeak NG / Piper)",
    )
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--train", type=int, default=800)
    parser.add_argument("--val", type=int, default=80)
    parser.add_argument("--seed", type=int, default=20261214)
    parser.add_argument("--backend", choices=("espeak", "piper"), default="espeak")
    parser.add_argument("--piper-dir", type=Path, default=None)
    parser.add_argument(
        "--clean",
        action="store_true",
        help="не имитировать SSB-канал (AGC, шум, ограничитель)",
    )
    parser.add_argument(
        "--style",
        choices=("dialogue", "callsign", "short"),
        default="dialogue",
        help=(
            "dialogue — позывные среди обычной речи и паузы (по умолчанию); "
            "callsign — только перечисления позывных; "
            "short — короткие передачи с одним-двумя позывными"
        ),
    )
    parser.add_argument(
        "--channel-mode",
        choices=("ssb", "mixed", "phone", "soft", "clean"),
        default="ssb",
        help=(
            "имитация канала: ssb (по умолчанию), mixed (SSB + телефон), "
            "phone (микрофон телефона), soft, clean"
        ),
    )
    args = parser.parse_args(argv)
    try:
        summary = build_corpus(
            args.out,
            args.train,
            args.val,
            args.seed,
            backend=args.backend,
            piper_dir=args.piper_dir,
            channel=not args.clean,
            style=args.style,
            channel_mode=args.channel_mode,
        )
    except RuntimeError as exc:
        print(f"ошибка: {exc}", file=sys.stderr)
        return 2
    print(
        f"готово: train={summary['train']} val={summary['val']} "
        f"записано={summary['written']} -> {args.out}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
