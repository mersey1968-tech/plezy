"""Offline experiment: align existing English SRT cues to recognized words.
No ASR dependency is imported during playback or by the pure alignment tests.
A correction maps original subtitle time t to scale*t + offset (seconds).
This is not a production feature.
"""
from __future__ import annotations
import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
import html
import json
import math
import re
from statistics import median
from pathlib import Path
import wave

@dataclass(frozen=True)
class Cue:
    start: float
    end: float
    text: str

@dataclass(frozen=True)
class Word:
    text: str
    start: float
    end: float
    confidence: float = 1.0

@dataclass(frozen=True)
class Fit:
    scale: float
    offset: float
    anchors: int
    inliers: int
    median_error: float
    status: str

    def map(self, t):
        return self.scale * t + self.offset

def tokens(text):
    text = html.unescape(text).lower()
    text = re.sub(r"<[^>]*>|\{[^}]*\}|\[[^\]]*\]|\([^)]*\)", " ", text)
    return re.findall(r"[a-z0-9]+(?:'[a-z0-9]+)?", text)

def read_srt(path):
    def seconds(t):
        h, m, s, ms = map(int, re.split("[:,.]", t))
        return h * 3600 + m * 60 + s + ms / 1000
    result = []
    raw = Path(path).read_text(encoding="utf-8-sig").strip()
    for block in re.split(r"\r?\n\s*\r?\n", raw):
        lines = block.splitlines()
        for i, line in enumerate(lines[:2]):
            match = re.match(r"(\d+:\d+:\d+[,.]\d+)\s*-->\s*(\d+:\d+:\d+[,.]\d+)", line)
            if match:
                start, end = map(seconds, match.groups())
                if end > start:
                    result.append(Cue(start, end, "\n".join(lines[i+1:])))
                break
    return sorted(result, key=lambda c: c.start)

def anchors(cues, words):
    # Only use an unambiguous, exact lexical anchor at the START of a cue.
    # Repeated lines, short replies, mismatched language and low confidence
    # speech are not evidence. Never infer word timing from character length.
    prefixes = [tuple(tokens(c.text)[:3]) for c in cues]
    counts = Counter(prefixes)
    clean = []
    for w in words:
        t = tokens(w.text)
        if len(t) == 1 and math.isfinite(w.start) and math.isfinite(w.end):
            clean.append((t[0], w))
    clean.sort(key=lambda pair: pair[1].start)
    index = defaultdict(list)
    for i in range(len(clean) - 2):
        seq = clean[i:i+3]
        # Prevent joining words across independently decoded audio windows.
        if any(seq[k+1][1].start - seq[k][1].end > 1.25 for k in range(2)):
            continue
        key = tuple(p[0] for p in seq)
        index[key].append((seq[0][1].start, min(p[1].confidence for p in seq)))
    pairs = []
    for c, key in zip(cues, prefixes):
        if len(key) != 3 or counts[key] != 1:
            continue
        hits = index.get(key, ())
        if len(hits) != 1 or hits[0][1] < .65:
            continue
        speech, _ = hits[0]
        # Modest subtitle lead, not a claim that every subtitle starts exactly
        # at the word boundary. Robust fit absorbs normal editorial variation.
        pairs.append((c.start, speech - .10))
    return sorted(pairs)

def estimate(cues, words):
    pairs = anchors(cues, words)
    def reject():
        return Fit(1., 0., len(pairs), 0, 0., "insufficient-confidence")
    if len(pairs) < 6 or not cues:
        return reject()
    span = cues[-1].start - cues[0].start
    if span < 30 or pairs[-1][0] - pairs[0][0] < max(30, .60 * span):
        return reject()
    # Require all thirds of the movie/episode to contribute evidence. A fit
    # from only the opening credits must not extrapolate to the entire file.
    def covers(points):
        return all(any(lo <= x <= hi for x, _ in points)
                   for lo, hi in [(cues[0].start, cues[0].start+span/3),
                                  (cues[0].start+span/3, cues[0].start+2*span/3),
                                  (cues[0].start+2*span/3, cues[-1].start)])
    if not covers(pairs):
        return reject()
    slopes = [(y2-y1)/(x2-x1) for i,(x1,y1) in enumerate(pairs)
              for x2,y2 in pairs[i+1:] if x2-x1 >= 20]
    if not slopes:
        return reject()
    scale = median(slopes)
    offset = median([y-scale*x for x,y in pairs])
    if not .95 <= scale <= 1.05 or abs(offset) > 30:
        return reject()
    good = [(x,y) for x,y in pairs if abs(y-(scale*x+offset)) <= .45]
    if len(good) < max(6, math.ceil(.80*len(pairs))) or not covers(good):
        return reject()
    # Reject discontinuities even if one coherent section dominates.
    # Outliers above 1 second may be incorrect edition/cut, not a single delay.
    if any(abs(y-(scale*x+offset)) > 1 for x,y in pairs):
        return reject()
    errors = [abs(y-(scale*x+offset)) for x,y in good]
    err = median(errors)
    # Deadband is evaluated over the entire timeline, not only at t=0.
    change = max(abs(scale*x+offset-x) for x in (cues[0].start,cues[-1].start))
    if change <= .30:
        return Fit(1., 0., len(pairs), len(good), err, "already-aligned")
    return Fit(scale, offset, len(pairs), len(good), err, "corrected")

def recognize_wav(path, model_path, seconds_per_window=60):
    """Read three bounded windows (at most 180 seconds), off playback path.
    Input is a local mono 16-bit PCM WAV. No recognition occurs on Shield.
    """
    from vosk import Model, KaldiRecognizer, SetLogLevel
    SetLogLevel(-1)
    model = Model(str(model_path))
    result = []
    with wave.open(str(path), "rb") as audio:
        rate, n = audio.getframerate(), audio.getnframes()
        if audio.getnchannels() != 1 or audio.getsampwidth() != 2:
            raise ValueError("expected mono 16-bit PCM WAV")
        length = min(n, int(seconds_per_window*rate))
        starts = [0] if n <= 3*length else [0,(n-length)//2,n-length]
        if n > length and len(starts) == 1:
            length = n
        for begin in starts:
            audio.setpos(begin)
            recog = KaldiRecognizer(model, rate)
            recog.SetWords(True)
            left = length
            def collect(raw):
                for item in json.loads(raw).get("result", []):
                    result.append(Word(item["word"], item["start"]+begin/rate,
                                       item["end"]+begin/rate, item.get("conf",0)))
            while left:
                block = audio.readframes(min(left, 4000))
                if not block:
                    break
                left -= len(block)//2
                if recog.AcceptWaveform(block):
                    collect(recog.Result())
            collect(recog.FinalResult())
    return result

def recognize_whisper_wav(path, model_name, seconds_per_window=60):
    """Independent, unprompted word recognition; same bounded audio budget."""
    import numpy as np
    from faster_whisper import WhisperModel
    model = WhisperModel(model_name, device="cpu", compute_type="int8",
                         cpu_threads=2, num_workers=1)
    result = []
    with wave.open(str(path), "rb") as audio:
        rate, n = audio.getframerate(), audio.getnframes()
        if rate != 16000 or audio.getnchannels() != 1 or audio.getsampwidth() != 2:
            raise ValueError("expected 16 kHz mono PCM16")
        length = min(n, int(seconds_per_window * rate))
        starts = [0] if n <= 3 * length else [0, (n-length)//2, n-length]
        if len(starts) == 1:
            length = n
        for begin in starts:
            audio.setpos(begin)
            samples = np.frombuffer(audio.readframes(length), dtype="<i2").astype(np.float32) / 32768
            segments, _ = model.transcribe(
                samples, language="en", beam_size=5, word_timestamps=True,
                condition_on_previous_text=False, vad_filter=True,
                vad_parameters={"min_silence_duration_ms":500,"speech_pad_ms":200},
                temperature=0.0)
            for segment in segments:
                for word in segment.words or ():
                    result.append(Word(word.word, word.start+begin/rate,
                                       word.end+begin/rate, word.probability))
    return result

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("srt")
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--words-json")
    g.add_argument("--wav")
    p.add_argument("--model")
    a = p.parse_args()
    if a.wav:
        if not a.model:
            p.error("--wav requires --model")
        words = recognize_wav(a.wav, a.model)
    else:
        words = [Word(**w) for w in json.loads(Path(a.words_json).read_text())]
    fit = estimate(read_srt(a.srt),words)
    print(json.dumps(fit.__dict__,indent=2))
if __name__ == "__main__":
    main()
