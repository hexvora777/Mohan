# ZARA AI — Comprehensive Architecture Audit & AURA Integration Blueprint

**Document Version:** 1.0.0  
**Target Platform:** Android 16 / API 36 (Vivo OriginOS 6 / Vivo T5 Pro)  
**Package:** `com.jarvis.assistant` (Application ID: `com.zara.assistant`)  
**Core Voice Engine:** Pure Gemini Live WebSocket (Native 24kHz PCM, Aoede/Puck, Tamil `ta-IN` + English)  
**Date:** November 30, 2026  

---

## 1. Executive Summary

This audit assesses the state of **ZARA AI (AetherX)** to prepare for the integration of the **AURA-Inspired Autonomous Automation & Multimodal Intelligence Engine**. ZARA AI currently provides real-time multimodal voice interactions powered by Gemini Live WebSockets, backed by custom audio pipelines, local Vosk wake-word detection, Android accessibility automation, and an extensive local capability registry.

The objective of the AURA integration is to evolve ZARA from a reactive voice companion into an **autonomous agentic companion** featuring:
- A standardized **Accessibility Tree Representation** with structured JSON output and coordinate-based gestures.
- **Screen Intelligence** integrating MediaProjection, Google ML Kit Text Recognition (OCR), and visual grounding.
- An **Autonomous Task Engine** executing multi-step planning, dynamic replanning, and verification loops (`IDLE` → `PLANNING` → `EXECUTING` → `VERIFYING` → `COMPLETED`/`FAILED`/`CANCELLED`).
- A **5-Tier Intent Routing Engine** prioritizing native intents, media/notifications, deep links, and connected services before falling back to accessibility automation.
- An **InputMethodService Custom Keyboard** for direct Unicode, Tamil, and English text injection across all apps.
- An **In-Process Model Context Protocol (MCP) Tool Server** exposing standardized tool definitions for app control, screen inspection, gestures, typing, and device settings.
- A **Security Guard & Privacy Filter** guaranteeing user consent for sensitive actions, shielding passwords and OTPs, and providing a hardware/software emergency stop.

---

## 2. Current Architecture Overview

```
                                  +------------------------------------+
                                  |         User Audio / Screen        |
                                  +-----------------+------------------+
                                                    |
                                                    v
                                    +--------------------------------+
                                    |   JarvisConversationService    |
                                    |  (Foreground Service: Mic/Med) |
                                    +---------------+----------------+
                                                    |
                    +-------------------------------+-------------------------------+
                    |                               |                               |
                    v                               v                               v
         +--------------------+          +--------------------+          +--------------------+
         |   Gemini Live WS   |          |  Vosk Wake Word    |          | SmartBargeIn & VAD |
         | (24kHz Audio/Tools)|          |   ("Zara" / "Hey") |          | (Energy + Speech)  |
         +----------+---------+          +--------------------+          +--------------------+
                    |
                    v Tool Calls
         +--------------------------------------------------------------+
         |               Tool Dispatching & Routing                     |
         |  - JarvisConversationService.handleToolCallExecution()       |
         |  - ZaraCommandRouter.routeToolCall()                         |
         +------------------------------+-------------------------------+
                                        |
                    +-------------------+-------------------+
                    |                                       |
                    v                                       v
         +----------------------+               +-----------------------+
         |  ZaraActionExecutor  |               | JarvisAccessibility   |
         | (40+ Local Intents)  |               | (2418-line UI Driver) |
         +----------------------+               +-----------------------+
```

### 2.1 Core Services & Components

| Component | Path | Current Role | Status |
| :--- | :--- | :--- | :--- |
| **JarvisConversationService** | `app/.../background/JarvisConversationService.kt` | Foreground service running mic recording, PCM playback, Gemini Live WS connection, Vosk wake word, and tool dispatch. | **Healthy & Working** (4124 lines). Pure Gemini Live WebSocket audio. |
| **GeminiLiveWebSocket** | `app/.../network/GeminiLiveWebSocket.kt` | Raw WebSocket client connecting to `wss://generativelanguage.googleapis.com/...` with `BidiSetup`, audio streaming, and tool calls. | **Healthy & Working** (1466 lines). High-fidelity 24kHz bidirectional audio. |
| **JarvisAccessibilityService** | `app/.../automation/accessibility/JarvisAccessibilityService.kt` | Accessibility service managing node hierarchies, clicks, text typing, WhatsApp actions, and YouTube controls. | **Working** (2418 lines), but needs structured JSON tree serialization and unified AURA gesture API. |
| **ZaraCommandRouter** | `app/.../action/ZaraCommandRouter.kt` | Routes spoken commands and tool calls to appropriate execution modules. | **Healthy & Working**. Foundation for the 5-Tier Action Router. |
| **ZaraActionExecutor** | `app/.../action/ZaraActionExecutor.kt` | Executes 40+ device capabilities (calls, contacts, alarms, volume, torch, apps). | **Healthy & Working**. Handles Tier 1 and Tier 2 actions. |
| **ScreenCaptureManager** | `app/.../vision/ScreenCaptureManager.kt` | MediaProjection screenshot and video streaming pipeline. | **Healthy & Working**. Foundation for Screen Intelligence. |
| **VisualTaskOrchestrator** | `app/.../vision/VisualTaskOrchestrator.kt` | Orchestrates screen inspection and Spotify/Google Flow flows. | **Working**, requires integration with ML Kit OCR. |
| **UiGroundingEngine** | `app/.../vision/UiGroundingEngine.kt` | Grounding and element summarization from accessibility nodes. | **Working**, requires bounding box coordinate normalization. |

---

## 3. What Works (Preserve Without Regressions)

1. **Gemini Live 24kHz PCM Audio Engine**:
   - Zero Android `TextToSpeech` engine; purely native Gemini Live WebSocket streaming.
   - Dual voice model (`Aoede` / `Puck`) supporting Tamil (`ta-IN`) and English (`en-IN`).
   - Bidirectional real-time full-duplex communication with barge-in interruption.
2. **Single Microphone & Single Audio Pipeline**:
   - Thread-safe audio recording via `AudioRecorder.kt` and low-latency playback via `AudioPlayer.kt`.
   - Vosk offline keyword detection seamlessly handing off audio to Gemini Live.
3. **Core Device Control Capabilities (40+ Capabilities)**:
   - Direct calling, contact saving/searching, SMS/WhatsApp messaging, WhatsApp calls.
   - Torch/Flashlight, Volume, Brightness, Bluetooth, Wi-Fi, Hotspot, Battery status.
   - Alarms, Timers, Reminders, Calendar events, App launching.
4. **Origin Island & Status Notifications**:
   - Vivo Origin Island dynamic status pill and notification service (`ZaraIslandNotificationService`).
5. **Security Gates & Confirmation**:
   - `MessageExecutionGate`, `IntelligentConfirmationManager`, and `ActionRiskClassifier`.

---

## 4. What Is Broken, Stubbed, or Missing

1. **Missing Standardized Accessibility JSON Engine (`com.jarvis.assistant.accessibility.ZaraAccessibilityService`)**:
   - `JarvisAccessibilityService` exists in `com.jarvis.assistant.automation.accessibility`, but lacks a structured JSON hierarchy representation (`package`, `elements`: `[id, type, text, clickable, bounds, editable]`) with normalized coordinates.
   - Missing dedicated gesture APIs: `tap(x, y)`, `scroll(direction, distance)`, `swipe(x1, y1, x2, y2)`, `longPress(x, y)` exposed via a clean singleton interface.
2. **Missing Google ML Kit OCR & Visual Grounding**:
   - `app/build.gradle.kts` does not yet declare `com.google.mlkit:text-recognition:16.0.1`.
   - Screen inspection relies predominantly on accessibility node labels. Screens with custom vector canvases (games, Flutter canvases, banking apps) cannot be read without OCR.
   - Missing `ZaraScreenCaptureManager`, `ZaraScreenReader`, `ZaraOCRManager`, `ZaraVisualGroundingEngine`, and `ZaraScreenContext`.
3. **Missing Explicit Task State Machine**:
   - While `AutonomousTaskAgent` and `SerializedActionExecutor` exist, there is no formal state engine transitioning across `IDLE` → `PLANNING` → `EXECUTING` → `VERIFYING` → `COMPLETED`/`FAILED`/`CANCELLED` with step limits, rollback, and verification callbacks.
4. **Missing 5-Tier Action Routing Framework**:
   - Tool routing in `JarvisConversationService` is partially monolithic. An explicit 5-tier router (`ZaraActionRouter.kt`) prioritizing Tier 1 (Intents) → Tier 2 (Media/Notifications) → Tier 3 (Deep Links) → Tier 4 (Services) → Tier 5 (Accessibility fallback) is missing.
5. **Missing Custom Keyboard / IME (`ZaraKeyboardService`)**:
   - `InputMethodService` is not implemented or registered in `AndroidManifest.xml`. ZARA cannot directly inject Unicode Tamil or English text via `InputConnection` when accessibility text insertion fails.
6. **Missing In-Process MCP Tool Server**:
   - No standardized Model Context Protocol (MCP) tool registry exposing typed JSON schemas (`ZaraMCPServer.kt`, `ZaraToolRegistry.kt`, `ZaraToolExecutor.kt`, `ZaraToolResult.kt`).
7. **Missing Comprehensive Privacy & Sensitive Data Shield**:
   - OTP and password fields are partially filtered, but require an explicit `ZaraSecurityGuard.kt` and `ZaraSensitiveDataFilter.kt` with immediate redaction and emergency stop triggers.

---

## 5. Dependency Conflicts & Build Status

- **Build System**: Gradle 8.x with Kotlin DSL (`app/build.gradle.kts`).
- **Target SDK**: `targetSdk = 34` / `compileSdk = 34`. Needs upgrade or compatibility layer for Android 16 (`API 36`).
- **Dependencies Status**:
  - `com.google.mlkit:text-recognition:16.0.1`: Needs to be added.
  - `androidx.room`: Healthy (`2.6.1`).
  - `com.squareup.okhttp3`: Healthy (`4.12.0`).
  - `com.alphacephei:vosk-android`: Healthy (`0.3.75@aar`).
  - No conflicting duplicate libraries detected.

---

## 6. Android 16 (API 36) Compatibility Matrix

| Feature / Subsystem | Android 16 Requirement | Current Compliance | Action Required |
| :--- | :--- | :--- | :--- |
| **Foreground Services** | Strict type enforcement (`microphone`, `mediaPlayback`, `mediaProjection`) | Declared in `AndroidManifest.xml` | Fully compliant. Verify runtime permission checks. |
| **Notification Listener** | API 36 background restriction compliance | Uses `ZaraIslandNotificationService` | Fully compliant. |
| **Accessibility Service** | API 36 security flags & interactive gesture permissions | `android:canPerformGestures="true"` in XML | Ensure `accessibility_service_config.xml` enables all flags. |
| **Input Method Service** | `android.permission.BIND_INPUT_METHOD` | Not declared yet | Declare `ZaraKeyboardService` in `AndroidManifest.xml`. |
| **MediaProjection** | Requires foreground service type `mediaProjection` with user consent | Implemented in `ScreenCaptureManager` | Ensure persistent notification and prompt handling. |

---

## 7. Step-by-Step Integration Plan (Phase by Phase)

### Phase 1 — Zara Accessibility Engine
- Package: `com.jarvis.assistant.accessibility`
- Implement `ZaraAccessibilityService.kt` (delegating to or unifying with `JarvisAccessibilityService`):
  - Structured JSON hierarchy serialization: `{ "package": "...", "elements": [ { "id": "...", "type": "...", "text": "...", "clickable": true/false, "bounds": [x1, y1, x2, y2], "editable": true/false } ] }`.
  - Coordinate extraction (bounds center).
  - Gesture suite: `tap(x, y)`, `scroll(direction, distance)`, `swipe(x1, y1, x2, y2)`, `longPress(x, y)`.
  - Foreground package and window change listener.

### Phase 2 — Screen Intelligence
- Add `com.google.mlkit:text-recognition:16.0.1` to `app/build.gradle.kts`.
- Implement `ZaraScreenCaptureManager.kt` (MediaProjection screen capture).
- Implement `ZaraOCRManager.kt` (ML Kit Text Recognition on bitmaps).
- Implement `ZaraScreenReader.kt` and `ZaraVisualGroundingEngine.kt` (merge OCR text bounds with accessibility node tree).
- Implement `ZaraScreenContext.kt` (multi-modal JSON context generator).

### Phase 3 — Zara Automation Engine
- Implement state machine in `com.jarvis.assistant.automation.agent`:
  - `ZaraTaskStateManager.kt` (`IDLE`, `PLANNING`, `EXECUTING`, `VERIFYING`, `COMPLETED`, `FAILED`, `CANCELLED`).
  - `ZaraTaskPlanner.kt` (decomposing goals into actionable steps).
  - `ZaraActionVerifier.kt` (verifying post-action UI changes).
  - `ZaraAgent.kt` (main autonomous agent orchestrator).

### Phase 4 — Five-Tier Action Routing
- Implement `ZaraActionRouter.kt`:
  - Tier 1: System Intents (Alarms, timers, dialer, settings, torch).
  - Tier 2: Media & Notification controls (MediaSession, NotificationListener).
  - Tier 3: Deep links (YouTube, Spotify, Maps, Chrome).
  - Tier 4: Connected services.
  - Tier 5: Accessibility UI Automation fallback.

### Phase 5 — Custom Keyboard / IME
- Package: `com.jarvis.assistant.keyboard`
- Implement `ZaraKeyboardService.kt` extending `InputMethodService`.
- Implement direct Unicode text typing (Tamil + English) via `InputConnection`.
- Register in `AndroidManifest.xml` with `android.permission.BIND_INPUT_METHOD`.

### Phase 6 — Advanced Voice Engine Refinements
- Preserve pure Gemini Live 24kHz audio in Tamil (`ta-IN`) and English.
- Verify single mic pipeline, smart barge-in, and continuous listening.

### Phase 7 — In-Process MCP Tool Server
- Package: `com.jarvis.assistant.mcp`
- Implement `ZaraMCPServer.kt`, `ZaraToolRegistry.kt`, `ZaraToolExecutor.kt`, `ZaraToolResult.kt`.
- Define standardized schemas for:
  - App Tools (`launch_app`, `close_app`, `get_installed_apps`).
  - Screen Tools (`capture_screen`, `read_screen_elements`, `ocr_screen`).
  - Gesture Tools (`tap`, `scroll`, `swipe`, `long_press`).
  - Text Tools (`type_text`, `clear_text`, `press_key`).
  - System & Notification Tools (`get_notifications`, `adjust_volume`, `toggle_setting`).

### Phase 8 — Security Engine & Privacy Shield
- Implement `ZaraSecurityGuard.kt`, `ZaraActionPolicy.kt`, `ZaraConfirmationManager.kt`, `ZaraSensitiveDataFilter.kt`.
- Block passwords, PINs, OTPs, CVVs from screen context and memory.
- Human confirmation modal for high-risk actions.
- Emergency stop hardware button / floating kill-switch.

### Phase 9 — Manifest & Android 16 Updates
- Declare `ZaraKeyboardService` and `ZaraAccessibilityService` in `AndroidManifest.xml`.
- Ensure all permissions, intent filters, and metadata are configured.

### Phase 10 — UI & Settings Integration
- Add toggles in Settings for Screen Intelligence, Accessibility, Keyboard IME, MCP Tools, and Security Shield.

### Phase 11 — Verification, Build & Release Deliverable
- Bump version to `5.9.0` (versionCode `590`).
- Build release APK via Gradle / GitHub Actions.
- Deliver APK to `/sdcard/Download/Zara-v5.9.0-release.apk` with SHA-256 verification.

---

## 8. Risk Assessment & Mitigation

| Risk | Impact | Mitigation Strategy |
| :--- | :--- | :--- |
| **Breaking Gemini Live WebSocket** | High | Never alter `GeminiLiveWebSocket.kt` core connection, audio streaming, or PCM format. Extend tool handling without modifying socket lifecycle. |
| **Microphone / Audio Conflicts** | High | Maintain single microphone ownership in `JarvisConversationService.kt`. No secondary audio recording instances. |
| **Accessibility Service Conflicts** | Medium | Delegate `ZaraAccessibilityService` to the active `JarvisAccessibilityService` instance or consolidate into a unified service to avoid dual service registration conflicts on Android. |
| **ML Kit Download / Offline Failure** | Low | Implement graceful fallback: if ML Kit is not ready, rely on the accessibility node tree for visual grounding. |
| **Unbounded Automation Loops** | Medium | Enforce strict max-step thresholds (default 10 steps), timeout limits, and the emergency stop kill-switch. |
