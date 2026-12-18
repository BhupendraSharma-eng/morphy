# Morphy as the OS: deep system integration plan

**Target:** LineageOS 24.0 (Android 17) on the Motorola Edge 60 Fusion (`scout`, MT6878). We build the ROM and own its platform key.
**Goal:** a showcase of what an agent-native phone can be today. Morphy stops being an app that *asks* the OS for access
and becomes part of the OS itself, while staying more trustworthy than a normal app, not less.

> Status: design. API and config names marked † must be checked against the lineage-24.0 source before implementation
> (Android 17 renamed or added several of them).

---

## 1. Where Morphy stands today

Morphy already uses most of the access a normal app can get. Each of these pieces works around a missing system privilege:

| Today (user-granted, app-level) | Limitation |
|---|---|
| `OperatorService` (AccessibilityService) taps and types in the **foreground** | Takes over your screen, so you can't use the phone while it works. Fragile UI-tree scraping. Blind to `FLAG_SECURE` apps. |
| `NotificationFeedService` (listener) plus reply actions | Sees notifications only after they post. Can't add actions to them or re-rank them. |
| `MorphyVoiceService` / `MorphySessionService` (assistant role) | Needs manual role setup. No always-on wake word. |
| `LiveService` foreground service | Subject to Doze, app standby and OEM killers. |
| Manual permission setup on first run | Six-plus settings screens before it's useful. |
| ROADMAP decision "No root, stock phone" | Out of date: the phone now runs our own ROM with an unlocked bootloader (see §9). |

## 2. Architecture overview

```
                    ┌──────────────────────── Morphy (priv-app, platform-signed) ────────────────────────┐
  user ──voice/text──▶ Agent runtime (System 1 triage · System 2 LLM) ──▶ Capability router              │
                    │      ▲ context                                       │                             │
                    │      │                                               ├─▶ App Functions        (§5)   │
                    │  Context fabric (§6)                                 ├─▶ Intents / deep links        │
                    │  content capture · notif assistant                   ├─▶ Notification actions        │
                    │  smartspace · app events                             ├─▶ Shadow Operator (virtual    │
                    │                                                      │      display, §4)            │
                    │                                                      └─▶ Foreground Operator (a11y)  │
                    └───────────────▲──────────────────────────────────────────────────────▲─────────────┘
                                    │ binder (permission-checked)                           │
                    ┌───────────────┴─────────── system_server: MorphySystemService (§7) ─┴─────────────┐
                    │ capability grants · global kill switch · tamper-evident audit log · virtual-display │
                    │ lifecycle · task handoff between displays · policy (banking/FLAG_SECURE exclusions) │
                    └──────────────────────────────────────────────────────────────────────────────────────┘
                    SystemUI: agent status chip · QS kill tile · peek window · hardware kill chord (§8)
```

**Principle:** prefer the most *semantic* path. The capability router tries the options in this order:

1. **App Functions:** typed, reliable, no UI.
2. **Intents and deep links.**
3. **Notification actions.**
4. **Shadow Operator:** drives the app's UI on a hidden virtual display.
5. **Foreground Operator:** only when the user wants to watch, or for single-display apps.

Every path writes to the same audit log, and the same kill switch stops all of them.

---

## 3. Phase 0: ship Morphy inside the ROM (foundation)

**Repository:** a new private repo `motorola-scout/vendor_morphy`, checked out at `vendor/morphy`.

```
vendor/morphy/
  Android.bp                 android_app_import { name: "Morphy", apk: "Morphy.apk",
                             certificate: "platform", privileged: true, system_ext_specific: true,
                             required: [perm/sysconfig/defaults modules] }
  Morphy.apk                 release build from the morphy repo (scripts/export-for-rom.sh)
  permissions/privapp-permissions-morphy.xml
  sysconfig/morphy.xml       allow-in-power-save, allow-in-data-usage-save, hidden-api-whitelisted-app†
  default-permissions/morphy.xml   runtime perms pre-granted (mic, contacts, SMS, notifications…)
  overlay/                   RRO for framework/SystemUI config: role and service defaults (§3.2)
  morphy.mk                  PRODUCT_PACKAGES += Morphy …; inherited by device.mk (guarded by MORPHY_ENABLE)
```

### 3.1 Signing and updates

- **Signing:** Morphy release builds are signed with the **ROM platform key** (`~/scout_keys_backup`), so `adb install -r`
  updates the system copy in place and its data is kept. CI never sees the key: CI keeps producing debug builds, and
  platform-signed builds are made locally.
- **Rollback:** `adb uninstall` returns to the version in the ROM, so a bad build is always one command away from recovery.

### 3.2 Defaults wired by the ROM (no setup screens)

| Role / service | Mechanism | Morphy component |
|---|---|---|
| Home | Default role holder (RoleManager default†) | `MainActivity` |
| Assistant + voice interaction | `config_defaultAssistant`† / role default | `MorphyVoiceService` |
| Notification listener | `config_defaultListenerAccessPackages`† | `NotificationFeedService` |
| Accessibility (Foreground Operator) | Enabled on first boot by Morphy itself via `WRITE_SECURE_SETTINGS` | `OperatorService` |
| Notification **assistant** | `config_defaultAssistantAccessComponent`† | new `MorphyNotificationAssistant` (§6) |
| Content capture | `config_defaultContentCaptureService`† | new `MorphyContentCaptureService` (§6) |
| Smartspace | `config_defaultSmartspaceService`† | new `MorphySmartspaceService` (§6) |
| Text classifier | `config_defaultTextClassifierPackage`† | new `MorphyTextClassifier` (§6) |
| Call screening | Role default | new `MorphyCallScreening` (§6) |
| Autofill (non-password fields only) | `config_defaultAutofillService`† | optional |

### 3.3 Privileged permissions (allow-listed)

| Permission | Unlocks |
|---|---|
| `INJECT_EVENTS` | Input to any display. The core of the Shadow Operator. |
| `ADD_TRUSTED_DISPLAY` †, `CAPTURE_VIDEO_OUTPUT` | Trusted virtual displays that apps render to normally. |
| `CAPTURE_SECURE_VIDEO_OUTPUT` | **Not granted by default.** Policy keeps `FLAG_SECURE` apps out of scope (§9). |
| `MANAGE_ACTIVITY_TASKS`, `START_ACTIVITIES_FROM_BACKGROUND` | Launch and move tasks across displays. |
| `WRITE_SECURE_SETTINGS`, `WRITE_SETTINGS` | Toggle connectivity and modes. Self-provisioning. |
| `READ_PRIVILEGED_PHONE_STATE`, `MODIFY_PHONE_STATE` | Call screening. Smarter "is the user on a call" logic. |
| `PACKAGE_USAGE_STATS`, `INTERACT_ACROSS_USERS` | Context. Work profile. |
| `EXECUTE_APP_FUNCTIONS` † | Call apps' App Functions (§5). |
| `MANAGE_HOTWORD_DETECTION`, `CAPTURE_AUDIO_HOTWORD` | Wake word (§6.5). |
| `SUBSTITUTE_NOTIFICATION_APP_NAME`, `STATUS_BAR_SERVICE` | Native-looking agent notifications and the status chip. |

**Exit criteria:**
- After a clean flash and the setup wizard, Morphy is the home screen and the assistant.
- It survives 48 h without being killed (`dumpsys deviceidle` whitelist).
- `adb install -r` updates it in place.

---

## 4. Phase 1: Shadow Operator (the showcase)

**Idea:** the agent works in a **second, invisible display**. You ask "book the cheapest cab home and send the ETA to Mom".
Morphy launches the cab app on its private display, drives it with real input, reads the screen with accessibility and a
vision model, and finishes. Meanwhile you keep using your phone. A small *peek* window shows the work live, and you can
**take over** at any point.

### 4.1 Building blocks

1. **Display:** `DisplayManager.createVirtualDisplay`, sized to the phone (1220×2712 at 450 dpi). It uses the flags
   `TRUSTED | OWN_DISPLAY_GROUP | OWN_FOCUS | SHOULD_SHOW_SYSTEM_DECORATIONS=false`. Rendering goes into an
   `ImageReader` surface, plus an optional second consumer for the peek view.
   - Alternative path: **VirtualDeviceManager** (Android 14+). This gives a virtual device with its own displays, input
     devices and audio policy, which is the system's cleaner "agent sandbox" model. It needs a CompanionDevice
     association or a privileged role†. Prototype both and choose by stability.
2. **Launching:** `ActivityOptions.setLaunchDisplayId(shadowDisplayId)` together with `FLAG_ACTIVITY_NEW_TASK |
   MULTIPLE_TASK`.
3. **Seeing:**
   - The AccessibilityService reads the window tree of **all displays** (`getWindowsOnAllDisplays()`).
   - Frames come from the `ImageReader` and go to the vision model when the tree is unhelpful, for example canvas or
     game UIs.
   - Frames are only grabbed on change, not streamed continuously, to save battery and tokens.
4. **Acting:** `InputManager.injectInputEvent` with `displayId` set (via `INJECT_EVENTS`) for taps, swipes and key
   events. The accessibility `performAction` path is kept where it's more robust, for example `setText`.
5. **Audio:** the shadow display's apps are routed to a silent or private mix (VirtualDevice audio policy, or a
   per-display focus policy†), so a video on the hidden display doesn't play through the speaker.
6. **Peek and take-over:**
   - The peek view is a floating, scaled-down live mirror. Tapping it runs **Take over**: the task moves to the main
     display (`moveRootTaskToDisplay`, through MorphySystemService §7) and the agent stops.
   - **Hand back** works in reverse.
7. **Single-instance apps:** apps such as WhatsApp can't run on two displays at once. MorphySystemService arbitrates:
   - If the app is on screen, Morphy uses App Functions or notification actions instead.
   - If none of those exist, Morphy asks before moving the app.

### 4.2 Agent changes

- **Operator tools:** existing tools (`tap`, `type`, `scroll`, `read_screen`) get a `display` parameter. New tools:
  `open_app_in_shadow(app)`, `take_screenshot(display)`, `handoff_to_user()`.
- **Parallel tasks:** two shadow displays, each owned by an `AgentRuntime` job. For example, "compare prices in Amazon
  and Flipkart" runs side by side.
- **Evals:** extend `evals/` with ~20 shadow tasks (cab booking dry run, message forwarding, settings changes, shopping
  cart compare). Exit criterion: ≥ 85 % success with the foreground left untouched.

### 4.3 Risks

- Some apps check `Display.isDefault`/focus or refuse secondary displays. Fall back to the Foreground Operator.
- MediaTek's HWC and GPU handle extra virtual displays fine (the camera's DC pipeline already uses one), but measure
  power: the target is < 150 mW extra while a shadow task runs.
- Banking and payment apps are **excluded by policy** (§9), not by accident.

---

## 5. Phase 2: App Functions and the capability graph

- **App Functions** (Android 16+†): apps expose typed functions such as `createNote(title, body)` or
  `sendMessage(to, text)`. Morphy:
  1. indexes the available functions through AppSearch,
  2. maps them to agent tools *dynamically* (schema in, JSON args out),
  3. executes them with `EXECUTE_APP_FUNCTIONS`.

  This is the most reliable path and needs no screen at all.
- **Morphy provides functions too:** Morphy's own abilities (summarise, triage, draft reply, plan) are exposed as App
  Functions, so other apps and SystemUI can call them.
- **Capability graph:** a single registry, built at boot and on package changes, holds for each app:
  - its functions,
  - its exported intents and deep links,
  - its notification actions seen so far,
  - whether it operates well on a shadow display (learned from task outcomes).

  The router ranks paths per request.
- **Reality check:** few third-party apps ship App Functions yet. The graph makes Morphy degrade gracefully and lights up
  automatically as apps adopt them.

---

## 6. Phase 3: context fabric (official system hooks, not scraping)

| Hook | What Morphy gains | Replaces |
|---|---|---|
| **ContentCaptureService** | Privacy-scoped, structured stream of what's on screen system-wide: text, view structure, URLs. This is how Android System Intelligence works. | Accessibility polling for context |
| **NotificationAssistantService** | Morphy sees notifications *before* they post. It can add native **smart replies and actions to every notification**, re-rank and bundle them, and quietly hold non-urgent ones (the "For You" model, built into the shade itself). | Post-hoc listener |
| **SmartspaceService** | "At a glance" on the lock screen and home: what people need from you, next commitment, emergency state. | Morphy's in-app For You card only |
| **TextClassifierService** | Long-press any text, anywhere, and get a Morphy action ("Plan this", "Reply", "Add to calendar"). | None |
| **CallScreeningService** + on-device STT | The urgent-screening feature now works on *calls*: Morphy answers unknown or urgent callers, asks what it's about, and rings through only if it holds up. | None |
| **App usage events and context** | Routine learning (commute, work, sleep) feeds proactivity without polling. | `UsageStats` polling |

### 6.5 Voice: "Hey Morphy" without the screen

- **HotwordDetectionService** runs in Android's sandboxed hotword process, with **SoundTrigger** on the DSP if the stock
  MTK SoundTrigger HAL exposes a usable model. Otherwise a low-power CPU model at a 16 kHz duty cycle.
- Detection wakes `MorphyVoiceService` straight into a voice session, with the screen on or off.

### 6.6 On-device System 1

- The decision model (triage: emergency, urgent, routine) moves **on device**, on the MT6878 APU via NeuroPilot /
  LiteRT GPU delegate. The device tree already grants APU access (`apusys_device`) for the camera.
- Benefits: triage works offline, costs nothing per message, and notification contents never leave the phone unless
  System 2 is needed.
- Target: under 50 ms per message, with the same accuracy as the cloud triage on the existing eval set.

---

## 7. Phase 4: MorphySystemService (framework anchor)

A small service in `system_server`, shipped as a `frameworks/base` patch on the `motorola-scout` fork, published as
`morphy` service, with its AIDL in a system API stub. It exists so that **trust doesn't depend on the app behaving**:

- **Capability grants:** per-capability switches (input injection, shadow displays, secure settings, call screening)
  that the *system* enforces. Morphy calls `requestCapability()`. Revoking one cuts it off even if Morphy is
  compromised. For example, `INJECT_EVENTS` is checked against the grant, so the permission alone isn't enough.
- **Global kill switch:** one call that:
  1. revokes every grant,
  2. destroys all shadow displays,
  3. disables the accessibility service,
  4. kills Morphy's background jobs.

  It's reachable from SystemUI (§8) and a hardware chord, even if Morphy's process hangs.
- **Tamper-evident audit log:** every agent action (who, what, which app or display, why), hash-chained and stored by
  `system_server`, which Morphy can't rewrite. Morphy's Activity log UI reads from it.
- **Display and task broker:**
  - creates shadow displays with the right flags,
  - moves tasks between displays for take-over and hand-back,
  - arbitrates single-instance apps,
  - enforces the exclusion policy (§9).
- **SELinux:** Morphy runs in its own `morphy_app` domain (`seapp_contexts` by package and seinfo), so policy can allow
  exactly what it needs and nothing else. For example: no raw block devices, no `/data/misc` beyond its own.

---

## 8. Phase 5: SystemUI surfaces

- **Agent status chip** in the status bar, styled like the privacy indicators. Shows when an agent task runs in the
  background, with a count of shadow tasks. Tapping it opens the peek windows and the stop controls.
- **Quick Settings tile:** Morphy on / paused / autonomy level. Long-press for the kill switch.
- **Hardware kill chord:** for example, hold Volume Up + Volume Down for 2 s. Handled in `PhoneWindowManager`, so it
  works even when the UI is wedged. It calls the MorphySystemService kill switch.
- **Lock-screen emergency surface:** Morphy's emergency detection uses a full-screen intent plus a SystemUI-native
  emergency card that's reachable without unlocking.
- **Power-button long-press and assist gesture** go to Morphy (already the assistant). Squeeze, or chop-chop through
  MotoActions, can be mapped to "Morphy, what's on my screen?".

---

## 9. Trust, safety and privacy (non-negotiable)

| Rule | Enforcement |
|---|---|
| Never type passwords or OTPs; never complete payments without explicit confirmation | Agent policy, plus MorphySystemService blocks injection into password fields and known payment activities |
| `FLAG_SECURE`, banking, UPI and payment apps are never operated or captured | System-side deny list plus the secure flag; `CAPTURE_SECURE_VIDEO_OUTPUT` withheld |
| Every action is logged and attributable | Hash-chained system audit log (§7) |
| One action stops everything | Kill switch in QS, the status chip, a hardware chord and in-app |
| Untrusted content (web, messages, app text) can't command the agent | Existing injection defences, plus content from shadow displays tagged as untrusted |
| Minimise cloud exposure | On-device System 1 (§6.6); redaction of numbers, OTPs and addresses before System 2 |
| Autonomy dial still rules | Shadow and background execution follow the dial; "Ask first" forces a confirmation surface |

**Banking/UPI reality:** with an unlocked bootloader and a custom ROM, Play Integrity's strong verdict fails, so many
banking and UPI apps may refuse to run or limit features. This is independent of Morphy. It needs a decision on the phone
setup (keep those apps on another device, or accept the limits). The old ROADMAP line "No root, stock phone" should be
updated to match.

---

## 10. Phase 6: the showcase

These are scripted demos that each prove one capability, recorded for the README and talks:

1. **"Do it while I watch something else":** a YouTube video plays full-screen while Morphy books a cab on a shadow
   display. The peek window shows progress, and the ETA is sent to Mom through an App Function or notification action.
2. **Parallel shopping:** "Find this charger cheapest". Two shadow displays (two stores) run side by side and the result
   comes back as a native comparison card.
3. **The inbox that thinks:** the notification shade shows smart replies drafted by Morphy on every chat notification.
   Non-urgent ones are held, and a real emergency breaks through Do Not Disturb.
4. **Call screening:** an unknown caller says it's urgent; Morphy asks why and decides whether to ring.
5. **"Hey Morphy" with the screen off:** set a reminder, read the last message, toggle the torch.
6. **Kill switch:** mid-task, the volume chord stops everything instantly, and the audit log shows exactly what happened.
7. **Offline triage:** airplane mode on; emergency detection still works through the on-device model.

---

## 11. Milestones

| # | Milestone | Main work | Est. |
|---|---|---|---|
| M0 | Morphy in the ROM | `vendor_morphy`, platform signing, defaults, privapp perms, power allowlist | 2–3 days |
| M1 | Shadow Operator MVP | Virtual display, cross-display input and accessibility, peek, take-over (app-side, using privileged APIs) | 1–2 weeks |
| M2 | MorphySystemService v1 | Framework service, grants, kill switch, audit log, task broker, SELinux domain | 1–2 weeks |
| M3 | Context fabric | Notification assistant, content capture, smartspace, text classifier | 1–2 weeks |
| M4 | Voice and on-device | Hotword service, on-device triage on the APU | 1–2 weeks |
| M5 | SystemUI surfaces | Status chip, QS tile, hardware chord | 3–5 days |
| M6 | App Functions + capability graph | Indexing, dynamic tools, router | 1 week |
| M7 | Showcase | Demos, eval suite (shadow plus semantic tasks), recordings | 1 week |

**Sequencing:** M0 → M1 → M2 is the critical path. The Shadow Operator works with app-level privileged APIs first. M2
then moves the dangerous parts behind the system service before anything ships beyond this one phone. M3–M6 can run in
parallel afterwards.

## 12. Open questions

1. VirtualDeviceManager or plain trusted VirtualDisplay for the Shadow Operator? Decide by prototype: app compatibility,
   audio isolation, focus.
2. Does the stock MTK SoundTrigger HAL accept a custom model, or do we need a CPU fallback?
3. Should Morphy's System 2 stay cloud-only, or add an on-device small model for offline answers?
4. Keep Morphy updates independent of ROM builds (platform-signed APK updates) or ship them in nightly ROM builds?
5. Banking/UPI: which apps are required day to day, and how do they behave on this ROM today?
