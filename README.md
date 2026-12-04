# WA AI Caller (Android)

An Android app that runs WhatsApp Web inside a desktop-mode WebView and lets an AI voice
handle a WhatsApp voice call for you: the AI's voice is used as the call's microphone and the
other person's audio is fed to the AI, with a live transcript.

## Engines

- **On-device (offline):** Vosk speech recognition (Italian or English), Qwen 2.5 1.5B Instruct via
  MediaPipe LLM Inference, and Android's built-in text-to-speech. Nothing leaves the phone.
  Expect a 2–4 s pause before each reply.
- **Gemini Live (cloud):** natural real-time voice using your own Gemini API key (free tier works).

## Setup

1. Build with Android Studio (or `./gradlew assembleDebug`) and install the APK.
2. On the WhatsApp Web screen, choose **Log in with phone number** and link it from WhatsApp on
   your phone (Linked devices → Link with phone number).
3. In ⚙ settings: set your name and call language, then **Download offline models** (~1.7 GB),
   or choose Gemini Live and paste your API key.
4. Open a chat, write a brief for the AI, tap **Arm AI**, then press WhatsApp's voice-call button.

## How it works

- `assets/page-hook.js` runs in WhatsApp Web before its own code: it hands WhatsApp an
  AI-generated audio track instead of the microphone, taps the call audio WhatsApp plays, and
  plays the AI's replies into the call.
- `assets/app-bridge.js` relays audio and events to the app and detects when the call is answered.
- `CallBrain.kt` keeps call state, time limits and transcripts; `LocalEngine.kt` and
  `GeminiEngine.kt` are the two AI voices.

The AI always says it is an AI calling on your behalf and never claims to be human.

## Caveats

- This automates a personal WhatsApp account through WhatsApp Web, which is unofficial and against
  WhatsApp's terms of service. Use it for occasional personal calls only, never for bulk or
  marketing calls.
- With Gemini's free tier, Google may use the audio sent to it to improve its products.
- WhatsApp Web changes can break the audio hooks.

Companion project: [whatsapp-ai-caller](https://github.com/Fais1994/whatsapp-ai-caller) (Chrome extension).

## License and credit

Licensed under the [Apache License 2.0](LICENSE). Copyright 2026 Faissal El Idrissi.
If you redistribute this project or build on it, keep the attribution in [NOTICE](NOTICE).
To cite it, use GitHub's "Cite this repository" button (from [CITATION.cff](CITATION.cff)).

Offline models downloaded by the app at runtime (Vosk speech models, Qwen 2.5 1.5B Instruct) are
distributed under their own licenses by their authors.
