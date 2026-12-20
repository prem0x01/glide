# Glide

A Skydive-style assistant for Android that runs **entirely on the phone**: a floating bubble you
talk to, Gemma 4 E2B on the GPU (LiteRT-LM) deciding what to do, and an accessibility service
that reads the screen and taps, types and scrolls.

## Use
- **Tap the bubble**: speak a request. Tap again while it works to stop.
- **Hold the bubble**: type a request.
- **Drag**: move it; it snaps to the nearest edge.

Bubble colours: yellow idle · red listening · aqua thinking · green acting · grey loading.

## How it works
1. `ScreenReader` turns the accessibility tree into a short numbered list (`[3] button "Send"`).
2. `Agent` asks Gemma for ONE short command (`tap 3`, `type 4 hi`, `open WhatsApp`, `say …`, `done …`).
3. The command runs, the agent waits until the screen stops changing, and the loop repeats (max 15 steps).
4. "open X" on its own skips the model entirely.

## Build and install
```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
# model (2.5 GB, from huggingface.co/litert-community/gemma-4-E2B-it-litert-lm):
adb push models/gemma-4-E2B-it.litertlm /sdcard/Android/data/dev.glide.assistant/files/
```
Then open Glide, allow the microphone, and turn Glide on under Settings → Accessibility.

Logs: `adb logcat -s Glide GlideLlm GlideAgent GlideVoice`

## Getting started after cloning

The speech models and the sherpa-onnx library are too large for git, so fetch them first:

```bash
./scripts/fetch-models.sh        # ~250 MB: wake word, speech recognisers, sherpa-onnx AAR
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then on the phone: allow the microphone, turn Glide on under Accessibility, and pick a brain in the app's
**Brain** card: a Gemma model on the phone (E2B ships first; E4B is an optional download) or your own
Gemini / Claude / OpenAI API key. Keys are encrypted with the Android Keystore and never leave the phone
except in calls to the provider you choose.

With a cloud brain selected, your commands and the text on your screen are sent to that provider.
