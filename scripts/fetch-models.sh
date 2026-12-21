#!/usr/bin/env bash
# Downloads the speech models and the sherpa-onnx library that are too big to keep in git,
# and puts them where the app expects them. Run once after cloning:  ./scripts/fetch-models.sh
set -euo pipefail
cd "$(dirname "$0")/.."

BASE=https://github.com/k2-fsa/sherpa-onnx/releases/download
KWS=sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01
ASR=sherpa-onnx-streaming-zipformer-en-20M-2023-02-17
MOON=sherpa-onnx-moonshine-base-en-quantized-2026-02-27
ASSETS=app/src/main/assets

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
mkdir -p "$ASSETS/kws" "$ASSETS/asr" "$ASSETS/moon" app/libs

# Gives up on a stalled connection after 60 s and retries (resuming) instead of hanging forever.
fetch() {
  echo "downloading $2 ..."
  curl -fL --progress-bar --connect-timeout 20 --speed-limit 20000 --speed-time 60 \
       --retry 8 --retry-delay 3 --retry-all-errors -C - "$1/$2" -o "$tmp/$2"
}
unpack() { tar -xjf "$tmp/$1.tar.bz2" -C "$tmp"; }

# Wake word ("Jarvis") detector
fetch "$BASE/kws-models" "$KWS.tar.bz2"; unpack "$KWS"
cp "$tmp/$KWS/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" "$ASSETS/kws/encoder.onnx"
cp "$tmp/$KWS/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"      "$ASSETS/kws/decoder.onnx"
cp "$tmp/$KWS/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"  "$ASSETS/kws/joiner.onnx"

# Streaming speech recogniser (decides when you have finished talking)
fetch "$BASE/asr-models" "$ASR.tar.bz2"; unpack "$ASR"
cp "$tmp/$ASR/encoder-epoch-99-avg-1.int8.onnx" "$ASSETS/asr/encoder.onnx"
cp "$tmp/$ASR/decoder-epoch-99-avg-1.onnx"      "$ASSETS/asr/decoder.onnx"
cp "$tmp/$ASR/joiner-epoch-99-avg-1.int8.onnx"  "$ASSETS/asr/joiner.onnx"

# Moonshine (accurate transcription of the command)
fetch "$BASE/asr-models" "$MOON.tar.bz2"; unpack "$MOON"
cp "$tmp/$MOON/encoder_model.ort"          "$ASSETS/moon/encoder_model.ort"
cp "$tmp/$MOON/decoder_model_merged.ort"   "$ASSETS/moon/decoder_model_merged.ort"

# sherpa-onnx Android library
fetch "$BASE/v2.0.4" "sherpa-onnx-2.0.4.aar"
cp "$tmp/sherpa-onnx-2.0.4.aar" app/libs/sherpa-onnx-2.0.4.aar

echo "done. The Gemma model is downloaded inside the app (Brain card) or pushed with adb, see README."
