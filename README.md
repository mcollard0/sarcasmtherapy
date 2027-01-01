# Sarcastic AI Therapist 🤖💬

An interactive voice and command-line AI companion built with **Python 3.11**, **faster-whisper** (STT), **Ollama** (`qwen2.5:3b`), and **Piper TTS**. This companion blends active listening and dialectical behavior therapy (DBT) skills—or cognitive behavioral therapy (CBT) reframing via `config.json`—with a heavy dose of playful sarcasm and wit.

<p align="center">
  <img src="./Screenshot_20260820_102316.png" alt="Therapy Bot Demo 1" />
</p>

## Features

- 🎙️ **Local Voice Pipeline (Default)**: Chained speech-to-text (`faster-whisper`), streaming LLM (`ollama`), and neural text-to-speech (`piper-tts`) with real-time barge-in interruption detection (`webrtcvad`).
- ⌨️ **Text Mode Bypass (`--text`)**: Pure terminal text chat with streaming responses, bypassing audio hardware and models completely.
- 🎭 **Playful & Sarcastic Tone**: Empathetic yet dry, witty snark to keep dialogue engaging while challenging unhelpful thought patterns.
- 🗣️ **Configurable Voices**: Switch voices on the fly (`--voice`) with automated on-demand downloading of Piper ONNX voice models.
- 🛡️ **Crisis Detection**: Hardcoded regex pattern matching intercepts crisis keywords and immediately provides official support resources (Lifelines & Helplines).
- 💬 **Interactive Session**: Continuous multi-turn dialogue with memory management.

---

## Prerequisites

1. **Python 3.11** (required for prebuilt native wheels of `pyaudio` and `webrtcvad`).
2. **System Audio Libraries** (required by PyAudio):
   - **Debian / Ubuntu**: `sudo apt install libasound2-dev portaudio19-dev`
   - **Arch Linux**: `sudo pacman -S portaudio alsa-lib`
   - **Fedora / RHEL**: `sudo dnf install portaudio-devel alsa-lib-devel`
3. **Ollama** installed and running on your system ([ollama.com](https://ollama.com)):
   ```bash
   ollama pull qwen2.5:3b
   ```

---

## Installation & Setup

1. **Clone or navigate to this repository**:
   ```bash
   cd sarcasmtherapy
   ```

2. **Create and activate a Python 3.11 virtual environment**:
   ```bash
   python3.11 -m venv .venv
   source .venv/bin/activate
   ```

3. **Install Python dependencies**:
   ```bash
   pip install -r requirements.txt
   ```

> [!NOTE]
> Piper TTS voice models (`.onnx` and `.onnx.json`) are downloaded automatically into `models/` the first time you run voice mode.

---

## Usage

### 1. Voice Mode (Default)
Run the application directly inside your activated virtual environment:
```bash
python src/main.py
```
- Speak into your microphone when you see `Listening...`.
- If the bot is speaking, speak for >0.5s to trigger barge-in interruption.
- Say *"stop"*, *"exit"*, *"quit"*, or press `Ctrl+C` to end the session.

#### Optional Voice Flags:
- **Select a voice**:
  ```bash
  python src/main.py --voice en_US-lessac-medium
  # Or using aliases: 'ryan', 'lessac'
  python src/main.py --voice lessac
  ```
- **Debug audio drivers**:
  ```bash
  python src/main.py --debug
  ```

### 2. Text Mode (`--text`)
To bypass audio input/output and chat directly via the terminal prompt:
```bash
python src/main.py --text
# Override config.json therapy modality ('dbt' default, or 'cbt'):
python src/main.py --text --therapy-mode cbt
```

```text
Therapy mode on (Text mode). Type 'exit', 'quit', or 'stop' to end.

: Therapy: How original of you to show up on my schedule — clearly more inspired by a power outage than a client appointment.

?: I am having a bad day.

: Therapy: Oh joy, another entry in the cosmic tragedy log! But seriously, what specific minor disaster kicked off this tragic masterpiece today?
```

### 3. Android App (Text + Gemini Live Voice · No STT/TTS)

#### Mobile interface preview

DBT mode in the Android app, showing the active Gemini model, the non-clinical disclaimer, conversation controls, and the chat composer.

<p align="center">
  <img src="./docs/images/sarcasmtherapy-voice-mode.jpg" alt="Sarcasm Therapy Android app in DBT mode with Gemini 2.5 Flash" width="360" />
</p>

An Android app lives in [`android/`](./android), built with **Kotlin**, **Jetpack Compose (Material 3)**, **Gemini REST SSE streaming** (Text mode, `gemini-2.5-flash`), and **Gemini Live API `BidiGenerateContent` WebSockets** (Live Voice mode, `gemini-live-1` / `gemini-4-live`).

- **Features**:
  - **Gemini Live Voice Mode (Native Audio WebSocket)**: Streams 16 kHz microphone PCM directly to Gemini Live (with hardware `AcousticEchoCanceler` / `NoiseSuppressor`) and plays 24 kHz native spoken audio with instant barge-in interruption and synchronized live chat transcripts—skipping local STT/TTS engines entirely.
  - **Text Chat Mode**: Real-time SSE token streaming with dynamic opening greeting and 6-turn sliding context window + anti-drift reminder.
  - **Config-Backed DBT / CBT Switch**: Bundled `android/app/src/main/assets/config.json`, top-bar quick toggle, and Settings sheet (automatically reconnects Live Voice with the updated system prompt when toggled).
  - **Crisis Detection**: Local regex intercepts crisis phrases across both typed text and spoken Live Voice transcripts, halting the session and displaying one-tap `988` / helpline actions.
  - **Encrypted API Key Storage**: On-device `EncryptedSharedPreferences` for your Google AI Studio Gemini API key.

- **Build APK locally**:
  ```bash
  cd android
  ./gradlew testDebugUnitTest assembleRelease
  # Output APK: android/app/build/outputs/apk/release/app-release.apk
  ```

---

## Disclaimer ⚠️

This project is a non-clinical AI experiment for educational and entertainment purposes. It is **not** a licensed human therapist and cannot diagnose conditions or prescribe treatments. If you or someone you know is in distress, please consult professional mental health services or contact a local crisis hotline.

---

## Out of Scope

With RLHF & Safety Alignment Bias and in-context drift, the responses are not as consistent as I would have liked. In order to have fixed this...:

I would prefer to use an obliterated model and have it give really really bad advice. But of course I cannot share this with the world. Although I might receive it in stride, all I need is a kid to take out a busload of nuns on my conscience... 

## Demo

<p align="center">
  <img src="./Screenshot_20260820_102842.png" alt="Therapy Bot Demo 2" />
</p>
