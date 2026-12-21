<p align="center">
  <img src="docs/images/banner.png" alt="Glide: say Hey Jarvis, your phone does the rest" width="100%">
</p>

<p align="center">
  An always-on voice assistant for Android that can see your screen and operate your phone.<br>
  Say <b>“Hey Jarvis, open Instagram and scroll reels”</b> and it just does it.
</p>

---

## Contents

1. [What it is](#what-it-is)
2. [Features](#features)
3. [What you can say](#what-you-can-say)
4. [Setup guide](#setup-guide)
5. [Choosing the brain](#choosing-the-brain)
6. [Controlling Jarvis](#controlling-jarvis)
7. [How it works](#how-it-works)
8. [Project layout](#project-layout)
9. [Privacy and security](#privacy-and-security)
10. [Troubleshooting](#troubleshooting)
11. [Developing](#developing)
12. [Status and roadmap](#status-and-roadmap)
13. [Credits](#credits)

## What it is

Glide is an Android app in the spirit of OpenAI's *Skydive* computer-use agent, built from open-source
parts. It runs as an **accessibility service**, so it can read what is on screen and tap, type and scroll
for you. A small floating orb shows what it is doing, and an offline wake word (“Jarvis”) means you never
have to touch the phone to start a command.

Two kinds of requests are handled differently, because speed matters:

- **Everyday commands are matched directly** (open an app, search Brave, scroll reels, set a timer, go back…).
  They take milliseconds and never go through an AI model, so they cannot be misunderstood by one.
- **Open-ended requests go to a language model** that reads the screen as text and decides one action at a
  time. The model can be **Gemma running on your phone** or a **cloud model with your own API key**.

<p align="center">
  <img src="docs/images/app-home.png" alt="Glide home screen" width="260">
  &nbsp;&nbsp;
  <img src="docs/images/app-brain.png" alt="Choosing the brain" width="260">
</p>

## Features

| | |
|---|---|
| **Always listening, offline** | The wake word *“Jarvis”*, *“Hey Jarvis”* or *“OK Jarvis”* is detected on the phone with [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx). No audio leaves the phone for this. |
| **Accurate transcription** | After the wake word, a streaming model works out when you stopped talking and [Moonshine](https://github.com/moonshine-ai/moonshine) writes down what you said (about 0.2–0.3 s). |
| **Instant commands** | Apps, web search, sites, YouTube, timers, alarms, torch, navigation, camera, screenshots, back/home/recents and more. Volume, Wi-Fi, Bluetooth and calls are available as shortcuts the model can pick. |
| **Reels and Shorts** | Opens Instagram Reels or YouTube Shorts, scrolls on a timer you choose, and **skips ads** (Sponsored, Ad, Paid partnership…). |
| **Screen-aware agent** | For anything else, reads the screen and acts step by step (up to 15 steps), with loop and “going in circles” protection. |
| **Pick your brain** | Gemma E2B or E4B on the phone (LiteRT-LM on the GPU), or **Gemini, Claude or OpenAI** with your own API key. |
| **Floating orb** | Draggable, snaps to the edge, reacts to your voice. Two themes: **Classic JARVIS** (glowing HUD core, plain text) and **Cute** (a face that blinks, squints, smiles and sleeps, with emoji). |
| **Text by default, voice on request** | Replies are text. Say *“activate voice mode”* to have them spoken. |
| **Full control** | Sleep (mic off), hide the orb, or power off completely and unload the model from memory. |
| **Headset aware** | Uses a connected headset's microphone (wired, USB or Bluetooth) and recovers when it disconnects. |

## What you can say

Say the wake word, pause a moment, then the command. Or tap the orb and just speak.

| Say | What happens |
|---|---|
| “Hey Jarvis, **open Brave and search best budget phones 2026**” | Searches Brave for exactly those words |
| “Jarvis, **open github dot com in Brave**” | Opens the website |
| “Jarvis, **open Instagram and scroll reels every 5 seconds**” | Opens Reels, scrolls on schedule, skips ads. Say *“stop”* to end |
| “Jarvis, **search YouTube for lofi music**” | YouTube search |
| “Jarvis, **set a timer for 10 minutes**” | Starts a timer (alarms and the torch work the same way) |
| “Jarvis, **scroll down**” / **go back** / **go home** / **take a screenshot** | Gestures and system actions |
| “Jarvis, **what is the capital of Japan**” | Answered by the model |
| “Jarvis, **go to sleep**” / **wake up** | Mic off / mic on |
| “Jarvis, **hide yourself**” / **show yourself** | Hide or show the orb (it keeps listening while hidden) |
| “Jarvis, **activate voice mode**” / **deactivate voice mode** | Spoken replies on / off |
| “Jarvis, **classic theme**” / **cute theme** | Switch the look |
| “Jarvis, **use phone mic**” / **use headset mic** | Choose the microphone |
| “Jarvis, **power off**” | Everything off and the model unloaded (turn on again from the app) |

Anything that is not recognised as one of these goes to the language model.

## Setup guide

### What you need

- An **Android 11+ phone, 64-bit ARM** (`minSdk 30`, `arm64-v8a` only). A phone with **8 GB RAM or more** is
  recommended for the on-device model: Glide uses about 2.2 GB with Gemma E2B loaded.
- A laptop with **JDK 21**, the **Android SDK (platform 36)** and **adb**, with USB debugging turned on in
  the phone's Developer options.
- Internet for the first setup (about 250 MB of speech models, plus the Gemma model if you run it locally).

Built and tested on a MediaTek Dimensity 8300 phone with 12 GB RAM running Android 16 (ColorOS).
Other phones should work but are untested.

### 1. Get the code and the models

```bash
git clone https://github.com/prem0x01/glide.git
cd glide
./scripts/fetch-models.sh
```

The speech models and the sherpa-onnx library are too large for git, so this script downloads them
(wake word, speech recognisers, `sherpa-onnx-2.0.4.aar`, about 250 MB) and puts them where the app expects.
It retries stalled downloads and can be re-run safely.

Create `local.properties` if Android Studio has not, so Gradle can find the SDK:

```properties
sdk.dir=/path/to/Android/Sdk
```

### 2. Build and install

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. Turn it on (on the phone)

1. **Open Glide.** The home screen shows a checklist of what is missing.
2. **Allow the microphone** when asked.
3. **Turn Glide on in Accessibility:** Settings → Accessibility → Downloaded apps → **Glide** → On.
   Glide needs this to read the screen and to tap, type and scroll. It also draws the orb, so no
   “display over other apps” permission is needed.
   > If the switch is greyed out (Android blocks this for apps installed outside the Play Store):
   > Settings → Apps → Glide → ⋮ → **Allow restricted settings**, then try again.
4. **Pick a brain** in the **Brain** card (see below). The default is Gemma E2B.
5. The orb appears and greets you. Say **“Hey Jarvis, what is the capital of France?”**

### 4. Keep it alive (recommended)

Android and phone makers like to stop background apps. For an always-on assistant:

- Settings → Battery → Glide → **Allow background activity** (wording varies by phone).
- Do not “swipe away and force stop” Glide. Use Glide's own sleep or power-off instead.
- On ColorOS/OxygenOS, an **App Lock** on another app (for example your browser) makes it open behind a
  password screen, so Jarvis cannot get past it until you unlock it.

## Choosing the brain

Open the Glide app and use the **Brain** card. Switching unloads the old model first, so memory is freed.

| Brain | Good for | Notes |
|---|---|---|
| **Gemma E2B** (on phone) | Fast, private, works offline | 2.5 GB. Download it from the card, or `adb push` it (below). |
| **Gemma E4B** (on phone) | Smarter answers | 3.5 GB download. Slower and warmer than E2B. |
| **Gemini** (API key) | Free tier available | Get a key at <https://aistudio.google.com/apikey>. The Gemini *app* has no API, so it cannot be used directly. |
| **Claude** (API key) | Following instructions well | Key from the Anthropic console. |
| **OpenAI** (API key) | GPT models | Key from the OpenAI platform. |

**Adding a key:** tap the provider, paste the key (the model name is editable), then **Test, save and use**.
Glide makes a real test call first and only switches if it works, so a wrong key or model name shows a clear
message instead of breaking Jarvis. Keys are stored encrypted with the Android Keystore.

**Downloads** from the card use Wi-Fi by default; there is a separate button if you want mobile data.

Manual model install instead of the in-app download:

```bash
# E2B from https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm
adb push gemma-4-E2B-it.litertlm /sdcard/Android/data/dev.glide.assistant/files/
```

> **Cloud brains and privacy:** with Gemini, Claude or OpenAI selected, your command and the text on your
> screen are sent to that provider for each step. Choose a Gemma model if you want everything to stay on
> the phone.

## Controlling Jarvis

| You want to | Do this |
|---|---|
| Start a command | Say **“Hey Jarvis …”**, or tap the orb and speak |
| Type a command | Hold the orb → **Type** |
| Stop what it is doing | Tap the orb, or say **“stop”** |
| Mute the mic but keep the orb | **“Go to sleep”**, or hold the orb → **Sleep**. Tap the orb to wake it |
| Hide the orb (still listening) | **“Hide yourself”**. Bring it back with **“show yourself”** or by opening the Glide app |
| Turn everything off | The **Turn off completely** button in the app, or **“power off”**. The mic stops, the orb disappears and the model is unloaded (memory drops from about 2.2 GB to about 0.4 GB) |
| Turn it back on | Open the app → **Turn on** (the model reloads in about 5 s) |
| Change the look | App → Theme, or say **“classic theme” / “cute theme”** |

The orb: **IDLE** breathing · **LISTENING** pulses with your voice · **THINKING** spins fast · **ACTING** ice-blue ·
**SLEEPING** dim.

## How it works

```
 microphone ──► wake word "Jarvis" (sherpa-onnx KWS, offline)
                      │
                      ▼
          stream until you stop talking (sherpa-onnx streaming ASR)
                      │
                      ▼
          write down the command (Moonshine, ~0.25 s)
                      │
                      ▼
   Router ── matched? ──► run it directly (apps, search, reels, timers, gestures…)  ~ms
        │ no
        ▼
   Agent loop (max 15 steps):
     ScreenReader ─► numbered list of what is on screen
     Brain (Gemma on phone, or Gemini / Claude / OpenAI) ─► ONE short command
     run it (tap / type / scroll / open …), wait for the screen to settle, repeat
```

Design choices that matter:

- **Words you say are passed through verbatim.** The router takes the search text or website straight from
  what you said, so “search best budget phones” can never turn into a different query.
- **The model only ever outputs one short line** (`tap 3`, `type 4 hello`, `open WhatsApp`, `say …`, `done …`),
  and generation stops at the first newline. That keeps on-device answers fast.
- **The system prompt is prefilled once** and each request clones that conversation, so the phone does not
  re-read the instructions every time.
- **Wake word replay:** audio is kept in a short ring buffer, so the words right after “Jarvis” are not lost
  while detection catches up.
- **Reels mode has its own loop** that checks which tab is selected and watches for ad markers, so it does not
  depend on a model understanding the feed.

## Project layout

All source is in `app/src/main/java/dev/glide/assistant/`.

| File | What it does |
|---|---|
| `GlideService.kt` | The accessibility service: owns the orb, wiring, sleep/hide/power state, replies |
| `Hotword.kt` | Always-on mic: wake word, streaming recogniser, Moonshine, headset routing, mic watchdog |
| `Router.kt` | Instant commands (regex rules) and control words (sleep, hide, themes, power…) |
| `Shortcuts.kt` | Intents for YouTube, web, timers, alarms, torch, navigation, volume, camera… |
| `Reels.kt` | Instagram Reels / YouTube Shorts scrolling and ad skipping |
| `Agent.kt` | The see → think → act loop, prompts, loop protection |
| `ScreenReader.kt` | Turns the accessibility tree into a compact numbered list |
| `Llm.kt` | On-device Gemma through LiteRT-LM (GPU first, CPU fallback), load and unload |
| `Cloud.kt` | Gemini, Claude and OpenAI calls over HTTPS |
| `Models.kt`, `Secrets.kt` | Which brain is selected; API keys encrypted with the Keystore |
| `BrainCard.kt`, `MainActivity.kt` | The app screen: power, brain, theme, settings |
| `Bubble.kt`, `Orb.kt`, `Personality.kt` | The floating orb, its two looks, friendly replies |
| `Voice.kt`, `AppIndex.kt`, `GlideTile.kt` | Spoken replies (text-to-speech) and Google's recogniser as a fallback, installed-app lookup, Quick Settings tile |

`scripts/fetch-models.sh` downloads the large binaries. `scripts/make-logo.py` redraws the logo and banner.

## Privacy and security

- **Stays on the phone:** wake-word detection, speech-to-text and (with a Gemma brain) all reasoning.
  Nothing is sent anywhere unless you choose a cloud brain.
- **Cloud brains:** commands and screen text go to the provider you picked, under your own account and key.
- **API keys** are encrypted with a key held in the Android Keystore, never written to disk in plain text,
  and never logged.
- **Accessibility is powerful.** An accessibility service can read everything on screen. Glide only reads it
  while handling a request, and the source is here to inspect. Only install builds you trust.
- **Debug hooks** (`adb shell am broadcast …`) exist in **debug builds only** and require the `DUMP`
  permission, which only adb has.
- Apps that block screen reading or screenshots (banking apps and similar) are opaque to Glide by design.

## Troubleshooting

| Problem | Try this |
|---|---|
| “Hey Jarvis” does nothing | Check the orb has open eyes (not asleep) and the app says **Listening**. Pause for a moment after “Jarvis”, speak at normal volume, within a couple of metres. Open the app and tap the orb twice (sleep, then wake) to restart listening. |
| Worse with Bluetooth earbuds | Bluetooth sends mic audio as narrow phone-call quality. Say **“use phone mic”**, or turn off *Use headset mic* in the app. |
| The orb vanished | Open the Glide app: it always brings a hidden orb back. |
| “Model didn't load” | Open the Brain card: download the model, or add a key. Make sure there is free storage and RAM. |
| Cloud brain says the key was rejected | Re-copy the whole key. “Doesn't know that model” means the model name is wrong for your account: edit it in the card. “Too many requests or no credit” is a quota or billing limit on the provider's side. |
| Slow or hot phone | Use E2B instead of E4B, close heavy apps, or use a cloud brain (it also frees about 2 GB of RAM). |
| Reels does not scroll | Keep the app in front. Glide stops if you leave Instagram/YouTube for more than a few seconds. |
| It misunderstands a word | Speak a little slower. Names of apps are matched against the apps installed on the phone. |
| Stops working after a while | Allow background activity for Glide in battery settings (see Setup, step 4). |

Logs while developing: `adb logcat -s Glide GlideHotword GlideLlm GlideCloud`

## Developing

Toolchain: **AGP 9.5.3, Gradle 9.9.4, Kotlin 2.4.21, JDK 21**, `compileSdk`/`targetSdk` 36.
Main libraries: [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) (`litertlm-android`),
sherpa-onnx (local AAR), kotlinx-coroutines. No other dependencies: HTTP uses `HttpURLConnection`.

Debug builds accept these over adb:

```bash
# run a request as if you had said it
adb shell am broadcast -a dev.glide.assistant.ASK --es q "open settings"

# replay a recording through the real wake-word pipeline (logs what it heard, runs nothing)
adb shell am broadcast -a dev.glide.assistant.HOTTEST --es file /sdcard/Android/data/dev.glide.assistant/files/test.wav

# check a cloud key and model name
adb shell am broadcast -a dev.glide.assistant.CLOUDTEST --es p GEMINI --es k YOUR_KEY
```

Re-install while testing, then restart the service so the new build is used:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings delete secure enabled_accessibility_services
adb shell settings put secure enabled_accessibility_services dev.glide.assistant/.GlideService
```

## Status and roadmap

Glide is a **personal project**. It works on the author's phone and has rough edges elsewhere.

Known limits:
- The small on-device model is weak on long, open-ended, multi-step tasks. Common commands avoid it entirely.
- It reads the screen as **text**, so it cannot see pictures, video or layout.
- The Quick Settings tile is unreliable on some ColorOS versions; opening the app always works.
- Battery use of the always-on microphone has not been measured.

Ideas, roughly in order:
1. A “what's on my screen?” mode: summarise, explain or reply using the full screen text.
2. Vision: give the model a screenshot as well as the text (needs checking against the on-device model).
3. More built-in skills (messages, calls, notifications) so fewer requests need a model.
4. Memory for names and habits (“Mom is Amma”).
5. Logging commands and outcomes to build a set for evaluating or fine-tuning a model.

## Credits

Built on [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (wake word and speech recognition),
[Moonshine](https://github.com/moonshine-ai/moonshine) (transcription), Google's
[Gemma](https://ai.google.dev/gemma) models and [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) (on-device
language model). Each is under its own licence; Gemma is subject to Google's Gemma terms. Inspired by OpenAI's
Skydive.
