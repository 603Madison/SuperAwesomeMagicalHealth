#!/usr/bin/env python3
"""Records the guided meditations' voices, ahead of time, with Kokoro-82M (see README.md).

The Kotlin scripts are the one source of truth: `./gradlew :server:meditationScripts` writes
them as JSON (every voice, every different thing said, the file each goes in, and how to record
it), and this only renders that. It writes one mono MP3 per (voice, text) into
server/src/main/resources/meditation-audio/<voice>/<file>, records how long each plays in
manifest.json beside them, and deletes recordings nothing uses any more.

    python -I tools/meditation-audio/render.py --model-dir /path/to/kokoro

Only what's missing is rendered, so running it again after changing a few lines is quick.
"""

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time

import numpy as np
import soundfile as sf

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
DEFAULT_SCRIPTS = os.path.join(ROOT, "server", "build", "meditation-scripts.json")
DEFAULT_OUT = os.path.join(ROOT, "server", "src", "main", "resources", "meditation-audio")

# What this tool knows how to make: the server's MeditationAudio.Render must match.
SUPPORTED_VERSION = 1
SUPPORTED_MODEL = "kokoro-82m-v1.0"

# libsndfile's MP3 compression level for each constant bitrate (MPEG-2 Layer III at 24 kHz).
MP3_LEVEL = {24: 0.9, 32: 0.85, 40: 0.8, 48: 0.75}


def export_scripts():
    """Runs the server's exporter (no Android SDK needed) and returns the JSON's path."""
    env = dict(os.environ, SAMH_SERVER_ONLY="1")
    cmd = [os.path.join(ROOT, "gradlew"), "-q", "--no-daemon", ":server:meditationScripts"]
    print("Exporting the scripts:", " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=ROOT, env=env, check=True)
    return DEFAULT_SCRIPTS


def load_kokoro(model_dir, voice_names, scratch):
    """Kokoro with the voices it needs: raw float32 .bin files (510, 1, 256), or a voices npz."""
    from kokoro_onnx import Kokoro

    model = next((os.path.join(model_dir, n) for n in ("model.onnx", "kokoro-v1.0.onnx") if os.path.exists(os.path.join(model_dir, n))), None)
    if model is None:
        sys.exit(f"No model.onnx (or kokoro-v1.0.onnx) in {model_dir}")
    voices = {}
    for name in voice_names:
        path = os.path.join(model_dir, f"{name}.bin")
        if os.path.exists(path) and os.path.getsize(path) == 510 * 256 * 4:
            voices[name] = np.fromfile(path, dtype=np.float32).reshape(510, 1, 256)
    missing = [n for n in voice_names if n not in voices]
    if missing:
        for npz in ("voices-v1.0.bin", "voices.npz"):
            path = os.path.join(model_dir, npz)
            if os.path.exists(path):
                with np.load(path) as packed:
                    for n in list(missing):
                        if n in packed:
                            voices[n] = packed[n]
                            missing.remove(n)
    if missing:
        sys.exit(f"No voice files for {', '.join(missing)} in {model_dir}")
    packed = os.path.join(scratch, "voices.npz")
    np.savez(packed, **voices)
    return Kokoro(model, packed)


def frames_db(audio, sr, ms=10):
    """Loudness of each short frame, in dBFS."""
    n = max(1, int(sr * ms / 1000))
    count = len(audio) // n
    if count == 0:
        return np.array([-120.0]), n
    rms = np.sqrt(np.mean(audio[: count * n].reshape(count, n) ** 2, axis=1))
    return 20 * np.log10(np.maximum(rms, 1e-6)), n


def trim(audio, sr, floor_db=-50.0, keep=0.03):
    """Cuts the quiet off each end, keeping a few milliseconds so no word is clipped."""
    db, n = frames_db(audio, sr)
    loud = np.nonzero(db > floor_db)[0]
    if len(loud) == 0:
        return audio
    start = max(0, loud[0] * n - int(keep * sr))
    end = min(len(audio), (loud[-1] + 1) * n + int(keep * sr))
    return audio[start:end]


def fade(audio, sr, ms=8):
    n = min(len(audio) // 2, int(sr * ms / 1000))
    if n > 0:
        ramp = np.linspace(0.0, 1.0, n, dtype=np.float32)
        audio[:n] *= ramp
        audio[-n:] *= ramp[::-1]
    return audio


def render_clip(kokoro, voice, sentences, settings):
    sr = settings["sampleRate"]
    parts = []
    for i, sentence in enumerate(sentences):
        samples, rate = kokoro.create(sentence, voice=voice["kokoro"], speed=voice["speed"], lang=voice["lang"])
        if rate != sr:
            sys.exit(f"Kokoro gave {rate} Hz, expected {sr}")
        parts.append(fade(trim(np.asarray(samples, dtype=np.float32), sr), sr))
        if i < len(sentences) - 1:
            parts.append(np.zeros(int(voice["sentenceGap"] * sr), dtype=np.float32))
    speech = np.concatenate(parts)
    # Even loudness across clips and voices: the voiced parts to speechDbfs, peaks kept under peakDbfs.
    db, n = frames_db(speech, sr)
    voiced = db > -40.0
    if voiced.any():
        frames = speech[: len(db) * n].reshape(len(db), n)[voiced]
        level = 20 * np.log10(max(1e-6, float(np.sqrt(np.mean(frames ** 2)))))
        gain = 10 ** ((settings["speechDbfs"] - level) / 20)
        peak = float(np.max(np.abs(speech))) * gain
        ceiling = 10 ** (settings["peakDbfs"] / 20)
        if peak > ceiling:
            gain *= ceiling / peak
        speech = speech * gain
    lead = np.zeros(int(settings["lead"] * sr), dtype=np.float32)
    tail = np.zeros(int(settings["tail"] * sr), dtype=np.float32)
    return np.concatenate([lead, speech, tail]).astype(np.float32)


def write_mp3(path, audio, settings):
    level = MP3_LEVEL.get(settings["bitrateKbps"])
    if level is None:
        sys.exit(f"No MP3 setting for {settings['bitrateKbps']} kbps (have {sorted(MP3_LEVEL)})")
    tmp = path + ".part"
    sf.write(tmp, audio, settings["sampleRate"], format="MP3", bitrate_mode="CONSTANT", compression_level=level)
    os.replace(tmp, path)


def seconds_of(path):
    return round(sf.info(path).duration, 2)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--model-dir", default=os.environ.get("KOKORO_MODEL_DIR"), help="model.onnx and the voices (or $KOKORO_MODEL_DIR)")
    p.add_argument("--scripts", help="the exported scripts (default: run ./gradlew :server:meditationScripts)")
    p.add_argument("--out", default=DEFAULT_OUT)
    p.add_argument("--voice", action="append", help="only this voice id (repeatable); others are left as they are")
    p.add_argument("--force", action="store_true", help="render everything again")
    p.add_argument("--check", action="store_true", help="render nothing: say what's missing and how long each meditation runs")
    args = p.parse_args()

    scripts = json.load(open(args.scripts or export_scripts(), encoding="utf-8"))
    settings = scripts["settings"]
    if settings["version"] != SUPPORTED_VERSION or settings["model"] != SUPPORTED_MODEL:
        sys.exit(f"The server asks for render v{settings['version']} with {settings['model']}; this tool makes v{SUPPORTED_VERSION} with {SUPPORTED_MODEL}. Update the tool first.")

    voices = {v["id"]: v for v in scripts["voices"]}
    chosen = set(args.voice or voices)
    unknown = chosen - set(voices)
    if unknown:
        sys.exit(f"No such voice: {', '.join(sorted(unknown))}")

    manifest_path = os.path.join(args.out, "manifest.json")
    old = json.load(open(manifest_path, encoding="utf-8")) if os.path.exists(manifest_path) else {}
    same_render = old.get("render") == scripts["render"]
    durations = {v: dict(old.get("voices", {}).get(v, {})) if same_render else {} for v in voices}

    wanted = {v: {} for v in voices}
    for clip in scripts["clips"]:
        wanted[clip["voice"]][clip["file"]] = clip

    todo = []
    for v in sorted(chosen):
        os.makedirs(os.path.join(args.out, v), exist_ok=True)
        for file, clip in wanted[v].items():
            path = os.path.join(args.out, v, file)
            if args.force or not os.path.exists(path) or file not in durations[v]:
                todo.append(clip)

    if args.check:
        missing = len(todo)
        print(f"{missing} recording(s) to make" if missing else "Every recording is up to date")
    else:
        if todo:
            with tempfile.TemporaryDirectory() as scratch:
                if not args.model_dir:
                    sys.exit("Say where the model is: --model-dir (or $KOKORO_MODEL_DIR)")
                kokoro = load_kokoro(args.model_dir, sorted({voices[c["voice"]]["kokoro"] for c in todo}), scratch)
                began = time.time()
                for i, clip in enumerate(todo, 1):
                    path = os.path.join(args.out, clip["voice"], clip["file"])
                    write_mp3(path, render_clip(kokoro, voices[clip["voice"]], clip["sentences"], settings), settings)
                    durations[clip["voice"]][clip["file"]] = seconds_of(path)
                    if i % 10 == 0 or i == len(todo):
                        print(f"  {i}/{len(todo)} ({time.time() - began:.0f} s)", flush=True)
        # Recordings nothing uses any more go, so the jar carries only what's said.
        for v in sorted(chosen):
            folder = os.path.join(args.out, v)
            for name in sorted(os.listdir(folder)):
                if name not in wanted[v]:
                    os.remove(os.path.join(folder, name))
                    print(f"  removed {v}/{name}")
            durations[v] = {f: s for f, s in durations[v].items() if f in wanted[v]}
        manifest = {"render": scripts["render"], "voices": {v: dict(sorted(durations[v].items())) for v in sorted(voices)}}
        with open(manifest_path + ".part", "w", encoding="utf-8") as f:
            json.dump(manifest, f, indent=1, sort_keys=True)
            f.write("\n")
        os.replace(manifest_path + ".part", manifest_path)

    # How long each runs in each voice: recordings to their end, then the pacer, then the quiet.
    size = 0
    for v in sorted(voices):
        folder = os.path.join(args.out, v)
        if os.path.isdir(folder):
            size += sum(os.path.getsize(os.path.join(folder, n)) for n in os.listdir(folder))
    print(f"\nRecordings: {size / 1e6:.1f} MB in {args.out}")
    print(f"{'meditation':<18}" + "".join(f"{v:>14}" for v in sorted(voices)))
    for m in scripts["meditations"]:
        row = f"{m['id']:<18}"
        for v in sorted(voices):
            total, known = 0.0, True
            for s in m["steps"]:
                file = next((c["file"] for c in wanted[v].values() if c["text"] == s["say"]), None)
                spoken = durations[v].get(file)
                known &= spoken is not None
                total += (spoken or 0.0) + s["pacerSeconds"] + s["pauseSeconds"]
            row += f"{total / 60:>9.1f} min" + (" " if known else "?") + "  "
        print(row + f"(of {m['minutes']})")


if __name__ == "__main__":
    main()
