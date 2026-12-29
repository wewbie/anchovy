# Anchovy — a Skydive-style visual task agent for Android

**Goal:** type a natural-language task, and a vision LLM looks at the screen, taps, types and swipes until the task is done. No root.

Decisions already made with you:
- Perception: **screenshot is the primary input**; a compact accessibility-tree element list is attached as a supplement (toggle in Settings).
- LLM: **any OpenAI-chat-compatible vision endpoint** (base URL + model + API key in Settings). Nothing is hard-coded to a vendor.

## What was taken from `idea.md` (DeepSeek's document)

| idea.md point | In this version |
|---|---|
| Loop: perceive → decide → act → verify | Yes. Each step re-captures the screen; the next capture reports whether the previous action changed the UI |
| Send a compact snapshot, not the full tree/history | Yes. Max 60 elements, max 6 lines of history, screenshot downscaled to a configurable max side (default 768 px) |
| Privacy filter before upload | Password fields never leave the device as text; card numbers / ID numbers are redacted; a screen with a password field or a banking/payment app is **not uploaded** until you approve |
| Confirmation for irreversible actions | Taps on elements labelled send/pay/delete/confirm… are paused for approval; optional "confirm every step" |
| Retry limits / stuck detection | Same action with no screen change twice in a row → stop; step limit (default 15); invalid output twice → stop |
| Task state object instead of full history | Yes: goal + short step log + current screen, sent fresh each step (stateless requests) |
| `ask_user` for missing input | Yes: agent pauses, you answer in the chat box |
| Service silently dying | Checked before every step; the app shows a banner and a button to re-enable it |
| Prove one closed loop first | Phase 1 below is exactly that |

Deliberately **not** in the basic version (see Roadmap): on-device OCR, MediaProjection, a keep-alive foreground service, per-vendor ROM guidance, frame-stability detection, state rollback.

## Architecture

```
MainActivity (Compose)  ── observes ──▶  AgentEngine (StateFlow)   ◀── stop ── notification action
                                                │
                         ┌──────────────────────┼──────────────────────┐
                         ▼                      ▼                      ▼
                 ScreenReader          LlmClient (HTTP)       AgentAccessibilityService
                 compact element list   POST /chat/completions  takeScreenshot · dispatchGesture
                 + privacy filter       text + image (base64)   performAction · ACTION_SET_TEXT
```

- `AgentAccessibilityService` — the only privileged component. Android 11+ lets an accessibility service take screenshots (`canTakeScreenshot`) and inject gestures (`canPerformGestures`), so no MediaProjection consent dialog and no root. minSdk 30.
- `AgentEngine` — the loop and a small state machine: `Idle → Running ⇄ WaitingConfirmation / WaitingForUser → Done | Failed | Cancelled`. Lives in a process-wide scope so the task keeps running while the agent app is in the background.
- `LlmClient` — plain `HttpURLConnection`, no SDK. 3 attempts with backoff on network errors.
- `ScreenReader` — depth/size-bounded tree walk; keeps only nodes that have text or are actionable; renders `[e12] "Label" | Button | clickable | x,y,w,h` in screenshot pixels.
- `SettingsStore` — SharedPreferences.

### Action vocabulary (the model returns one JSON object per step)

`tap`, `long_press` (by element id or screenshot coordinates) · `type` · `swipe` · `back` · `home` · `open_app` · `wait` · `ask_user` · `done` · `fail`

Element taps use `ACTION_CLICK` on the node or its nearest clickable ancestor, falling back to a gesture at the element's centre. Typing uses `ACTION_SET_TEXT`, which works for Chinese/IME text that gestures cannot produce.

## Build steps

1. Project skeleton: Gradle KTS (AGP 8.13.0, Kotlin 2.2.0, Compose BOM 2025.06.01), minSdk 30 / targetSdk 36, manifest with accessibility service + `<queries>` for launcher apps.
2. Accessibility service: screenshot capture and scaling, gestures, node click, set text, global actions.
3. Screen reader + privacy filter.
4. LLM client and prompts (system prompt, per-step state message).
5. Engine loop with confirmations, user questions, stuck detection, step limit.
6. UI: chat/transcript with step thumbnails, approve/reject card, settings screen, accessibility banner, stop notification.
7. Verify: `gradlew assembleDebug` and JVM unit tests for the pure logic (JSON parsing, redaction, risk matching). No device is attached, so the on-device loop still has to be exercised by you.

## Safety summary

| Risk | Handling |
|---|---|
| Screenshots contain private content | Stays on-device unless you start a task; sensitive screens need approval before upload |
| Passwords | Never typed by the agent (prompt rule); fields flagged, text not sent |
| Irreversible actions | Keyword-based approval prompt; optional per-step approval |
| Runaway agent | Step limit, stuck detection, Stop button in app and in the notification, hard 1–50 step cap |
| API key | Stored in private SharedPreferences only (`allowBackup=false`); sent only to your configured base URL |

## Known limits of the basic version

- Coordinate precision depends on the vision model; the element list mitigates this when apps expose one.
- Risk detection is keyword-based (zh + en) and will produce both false positives and false negatives. It is a guard rail, not a guarantee.
- OEM battery savers may kill the accessibility service mid-task; the engine then stops with a clear message.
- No support for screens the accessibility service cannot see (e.g. secure/DRM windows) — screenshots come back black there.

## Roadmap (after you have tried it)

1. Tune prompts from real transcripts; record per-step latency and token usage.
2. Overlay "stop" bubble and keep-alive guidance for MIUI / HarmonyOS / ColorOS.
3. Per-app "always allow" for sensitive screens; user-editable block list.
4. Optional OCR/vision grounding fallback when the element list is empty.
5. Task persistence across process death.
