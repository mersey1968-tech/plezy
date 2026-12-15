"""End-to-end speech benchmark using synthesized spoken WAV and unprompted ASR.
Ground truth is the audio insertion time, not recognized word timestamps.
Synthetic speech is a first gate only; real TV dialogue is a separate gate.
"""
import argparse
import json
from pathlib import Path
import random
import subprocess
import tempfile
import time
import wave
from dataclasses import replace
from align import Cue, estimate, recognize_wav, recognize_whisper_wav, anchors
from test_align import LINES

def run(model, engine):
    with tempfile.TemporaryDirectory() as d:
        p=Path(d)
        rate=16000
        # deterministic background noise at low level, distinct utterances
        import array
        rnd=random.Random(2718)
        samples=array.array("h",(rnd.randint(-65,65) for _ in range(190*rate)))
        truth=[]
        for i,line in enumerate(LINES):
            src=p/f"line{i}.wav"
            converted=p/f"mono{i}.wav"
            subprocess.run(["espeak","-v","en-us","-s","145","-w",str(src),line],check=True)
            subprocess.run(["ffmpeg","-loglevel","error","-y","-i",str(src),"-ac","1","-ar",str(rate),"-c:a","pcm_s16le",str(converted)],check=True)
            with wave.open(str(converted),"rb") as w:
                x=array.array("h")
                x.frombytes(w.readframes(w.getnframes()))
            begin=8+12*i
            pos=int(begin*rate)
            for k,v in enumerate(x):
                samples[pos+k]=max(-32768,min(32767,v+samples[pos+k]))
            truth.append(Cue(begin,begin+len(x)/rate,line))
        wav=p/"speech.wav"
        with wave.open(str(wav),"wb") as out:
            out.setnchannels(1)
            out.setsampwidth(2)
            out.setframerate(rate)
            out.writeframes(samples.tobytes())
        t=time.monotonic()
        words=(recognize_whisper_wav if engine=='whisper' else recognize_wav)(wav,model)
        elapsed=time.monotonic()-t
        reports=[]
        for label,scale,offset in [("aligned",1.,0.),("early",1.,2.),("late",1.,-2.),("drift",.96,1.3)]:
            corrupted=[replace(c,start=(c.start-offset)/scale,end=(c.end-offset)/scale) for c in truth]
            fit=estimate(corrupted,words)
            error=max(abs(fit.map(c.start)-t.start) for c,t in zip(corrupted,truth))
            reports.append({"case":label,"status":fit.status,"anchors":fit.anchors,"inliers":fit.inliers,"max_start_error_seconds":round(error,3),"scale":fit.scale,"offset":fit.offset})
        print(json.dumps({"engine":engine,"matched_anchor_pairs":anchors(truth,words),"recognized_transcript":" ".join(w.text for w in words),"recognition_seconds":round(elapsed,2),"recognized_words":len(words),"audio_seconds":190,"cases":reports},indent=2))
        # Never report a success based solely on an inferred fit.
        assert reports[0]["status"]=="already-aligned", reports[0]
        for result in reports[1:]:
            assert result["status"]=="corrected" and result["max_start_error_seconds"] <= .45, result

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("model")
    p.add_argument("--engine", choices=["vosk","whisper"], default="vosk")
    args=p.parse_args()
    run(args.model,args.engine)
