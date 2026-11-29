# Meditation voices

The guided meditations are heard in natural voices recorded once, ahead of time, with
[Kokoro-82M](https://huggingface.co/hexgrad/Kokoro-82M) (an open speech model, Apache-2.0). The
recordings ship in the server's jar (`server/src/main/resources/meditation-audio/<voice>/`), with
`manifest.json` saying how long each one plays. The server only serves them: it needs no Python,
runs no model and contacts no voice service.

The scripts live in one place, `server/src/main/kotlin/com/health/server/modules/Meditations.kt`,
and the voices and how they're recorded in `MeditationAudio.kt` beside it. Each recording is named
by a hash of its words, its voice and those settings, so **after changing a script or a voice, run
this tool again**. `MeditationTest` fails until you have, and says so.

## Running it

You need Python 3.10+ with `kokoro-onnx` and `soundfile` (libsndfile 1.1 or later, for MP3), and
the model:

```bash
python3 -m venv ~/kokoro && ~/kokoro/bin/pip install kokoro-onnx soundfile
```

From [onnx-community/Kokoro-82M-v1.0-ONNX](https://huggingface.co/onnx-community/Kokoro-82M-v1.0-ONNX),
put `onnx/model.onnx` and the voices the server uses (`voices/af_bella.bin`, `voices/af_nicole.bin`)
in one folder. (kokoro-onnx's own `kokoro-v1.0.onnx` and `voices-v1.0.bin` work too.)

Then, from the repository's root:

```bash
~/kokoro/bin/python -I tools/meditation-audio/render.py --model-dir /path/to/that/folder
```

It runs `./gradlew :server:meditationScripts` (with `SAMH_SERVER_ONLY=1`, so no Android SDK is
needed), which writes the scripts as JSON to `server/build/meditation-scripts.json`, then records
whatever is missing, deletes recordings nothing says any more, rewrites `manifest.json`, and prints
how long each meditation runs in each voice. Only new lines are rendered, so small changes are
quick; everything takes about 20 minutes on a laptop's CPU.

- `--scripts FILE` uses JSON you've already exported instead of running Gradle.
- `--voice warm` records only that voice (repeatable).
- `--force` records everything again.
- `--check` records nothing: it says what's missing and how long each runs.

Each meditation's pauses are stretched a little to land on its length using the default voice's
real durations, so export once more after recording to see the final timings (or just run the
server's tests).

## How a recording is made

Each sentence of a step is rendered on its own, trimmed, and joined to the next with a short quiet
(the voice's `sentenceGap`) for a calm, unhurried pace; then the voiced parts are levelled to
-20 dBFS (peaks under -1.5 dBFS), with a moment of quiet before and after, and written as mono MP3
at 24 kHz, 32 kbps. All of it is set in `MeditationAudio.Render`, which this tool reads from the
exported JSON; it refuses settings it doesn't know how to make.

## Licence

Kokoro-82M is under the Apache License 2.0 (`licenses/Kokoro-Apache-2.0.txt`, and `NOTICE`).
