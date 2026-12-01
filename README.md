# Zara AI — Next-Generation Unified Android AI Assistant

<p align="center">
  <img src="logo.jpg" alt="Zara AI Logo" width="180"/>
</p>

<p align="center">
  <b>Zara AI — The Master Android AI Assistant & Autonomous Phone Agent (Project Mohan)</b><br/>
  Combines the best of <b>AURA</b> (autonomous agent UI/UX, in-phone MCP server, hybrid OmniParser vision) and <b>ZARA AI</b> (Gemini Live full-duplex voice, Vivo Origin Island, biometric security, and Tamil-first intelligence).
</p>

---

## 🌟 Creator & Lead Architect

### **MOHANRAJ**
**AI Developer | Independent Creator | Technology Innovator**  
📍 *Pudukkottai, Tamil Nadu, India 🇮🇳*  
- **GitHub:** [@Hexvora777](https://github.com/Hexvora777)  
- **Telegram:** [@Hexvora777](https://t.me/Hexvora777)  

> *"Rooted in Tamil Heritage. Driven by Innovation. Built for the Future."*

---

## ⚡ Unified Core Capabilities

### 1. Modern Glassmorphic UI/UX & Assistant Controls (from AURA)
- **Glassmorphic Chat & Floating Overlay**: Full conversational UI with markdown, code copy, and non-blocking floating assistant overlay with pause-on-touch.
- **Slash Commands**: Instant chat control via `/goal` (multi-turn autonomous execution), `/btw` (side questions during tasks), `/model` (instant LLM switcher), `/find`, and `/files`.
- **In-App Headless Browser**: 11 DOM-level tools (`browser_open`, `browser_read`, `browser_act`, `browser_extract`, `browser_wait`, etc.) for web scraping and interaction without pixel tapping.

### 2. Autonomous Agent & Model Context Protocol (from AURA)
- **Embedded MCP Server (`:mcp-server`)**: Pure Kotlin MCP server hosted directly inside the Android phone exposing 50+ automation tools.
- **LAN WebRTC Desktop Bridge (`mcp-connect`)**: Connect your laptop (Claude Code, Cursor, Windsurf, Aider) over local Wi-Fi with PIN pairing to remotely control the phone.
- **Hybrid Vision Grounding**: Combines Accessibility Tree with on-device **OmniParser (YOLOv8 ONNX)** + ML Kit OCR. Numbered Set-of-Mark (`som_ids`) allow clicking buttons inside WebViews, canvases, and games.
- **13+ BYOK Providers**: Use Anthropic Claude, OpenAI GPT-4o, Google Gemini, Groq Whisper, DeepSeek, Cerebras, Mistral, Moonshot, Qwen, or custom endpoints.

### 3. Voice Intelligence & Hardware Bridge (from ZARA AI)
- **Gemini Live Full-Duplex PCM Voice**: Ultra-low latency bidirectional voice streaming over WebSockets.
- **Single Voice Output Arbiter**: Audio lock preventing concurrency overlap between Gemini Live PCM streaming and Android TTS.
- **Vivo Origin Island & Android 16 Support**: Native punch-hole dynamic capsule docking into Vivo OriginOS 6 (Vivo T5 Pro) and Android 16 Promoted Ongoing Notification (ID 41).
- **Offline Biometric Voice Core**: Embedded Vosk acoustic recognition with speaker voice print enrollment for offline Tamil/Tanglish wake-word verification.

### 4. Advanced Safety & Anti-Duplication
- **Single Confirmation Policy (Category A/B/C)**:
  - *Category A*: Immediate execution (<50ms) for safe commands.
  - *Category B*: Single natural confirmation prompt in colloquial Tamil/Tanglish ("Rahul-kku message send pannava?").
  - *Category C*: Explicit challenge for destructive operations.
- **30-Second TTL Idempotency Cache**: Guarantees zero duplicate message dispatches or accidental repeated actions on AI tool retries.
- **Taint Tracking**: Fences untrusted web and screen data against prompt injection attacks.

---

## 📁 Project Structure

```
Mohan/
├── logo.jpg                         Official Master Logo
├── build.gradle.kts                 Root build script
├── settings.gradle.kts              Gradle settings (rootProject.name = "Mohan")
├── gradle/                          Gradle wrapper & version catalogs
├── gradlew, gradlew.bat
├── app/                             Main Application Module
│   └── src/main/java/com/aura/aura_ui/
│       ├── presentation/            Glassmorphic Chat UI & ViewModels
│       ├── overlay/                 Floating Assistant Overlay
│       ├── agentcore/               Koog Agent Loop, SafetyGate, IntelligentConfirmationManager
│       ├── island/                  Vivo Origin Island & MohanNotificationManager (ID 41)
│       ├── voice/                   Gemini Live Streaming, AudioPlayer, WakeWord
│       └── accessibility/           Screen Reading & Gesture Automation
├── mcp-server/                      Pure Kotlin MCP Server (50+ phone tools)
├── mcp-connect/                     Node.js Desktop Bridge (LAN WebRTC pairing)
└── models/                          OmniParser YOLOv8 ONNX vision model
```

---

## 🚀 Building the Project

```bash
# Build Debug APK
./gradlew :app:assembleDebug

# Run Unit Tests
./gradlew :app:testDebugUnitTest :mcp-server:test
```

---
*© 2026 Mohanraj. All Rights Reserved.*
