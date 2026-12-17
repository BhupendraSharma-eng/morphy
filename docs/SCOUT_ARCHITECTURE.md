# Morphy on Scout · Architecture and decisions

**17 December 2026 · Android 17 · LineageOS 24 · Motorola Scout**

This is a snapshot of the system before installing the Milestone 1 candidate. Read sections 1–3 for the product model, 4–7 for implementation and failure boundaries, and 8–10 for decisions, validation and source references.

## 1. What we have built

Morphy is the Home screen, an assistant and a task runner. Android still manages windows, app identities, input, notifications, audio and power. A separate privileged app, MorphyHost, can create another display on Scout and perform a bounded set of operations there. The main app can also act directly through tools or operate the visible display with permission.

**The most important distinction is between reaching an app and accomplishing a task.** A launcher can open the right conversation. A messaging agent also needs to identify the recipient, preserve the requested meaning, submit once and report the evidence it actually has. Most of the current reliability risk lies between those steps.

| Evidence level | What it means here |
| --- | --- |
| Device | Inspected on the connected Scout during this checkpoint |
| Prior pilot | Observed in an earlier run, with no guarantee about other apps or current behavior |
| Source | Implementation exists. Deployment and end-to-end behavior need separate proof |
| Proposed | A design or acceptance criterion for review |

| Question | Current answer |
| --- | --- |
| What owns Home? | **Device** · standalone bhupendra.morphy/.MainActivity. The Trebuchet experiment is paused. |
| What owns Recents? | **Prior pilot** · Launcher3 Quickstep. Home selection and Overview ownership are separate. |
| Is Morphy the system voice assistant? | **Device** · assistant and voice-interaction settings returned empty. The app has assistant components. The in-app orb has its own entry path. |
| Can it open a third-party app privately? | **Prior pilot** · WhatsApp opened on a secondary display. This does not establish recipient selection, successful sending, concurrent input isolation or safe operation in every app. |
| Is hands-free dependable? | **No** · the user reports a connection followed by a stop. The cause is open. |
| Can a clean ROM reproduce this configuration? | **No verified reproduction** · the running host uses a temporary overlay. The local product configuration excludes the current user build variant. |
| What counts as release-ready? | A reproducible signed build, measured device behavior, recovery after reboot and tested rollback. The current system is a pilot. |

## 2. Component map

```text
                        USER
        ┌─────────────────┼─────────────────┐
    Home / search     Assistant panel    Long-press orb
    typed or spoken    optional role     Gemini Live socket
        │                 │                 │
    Local matcher ─── AgentRuntime       LiveSession
        │             session + Agent       │
        │                 ↕ model           │
        └──────────── tool registry ────────┘
                          │
        ┌─────────────────┼───────────────────┐
   Android APIs      Notification reply   Operator loop
   intents, media    existing app action   observe → act → check
                                         ┌──────┴──────────┐
                                  Visible operator     QuietHostClient
                                  display 0                 │ Binder
   ───────────────────── application identity boundary ──────┼──────
                                                      MorphyHost
                                                  private display > 0
                                                  accessibility nodes
   ─────────────────────────── Android ────────────────────────────
     Package Manager · Activity/Window Manager · Display Manager
     SystemUI · Quickstep · input · audio · power · permissions
```

The diagram shows possible routes. Some local commands bypass the model. Live has a separate set of allowed tools and confirmation rules. A shared registry makes capabilities reusable, but does not guarantee that every entry point enforces the same lifecycle.

### Who owns what

| Component | Responsibility | Failure a user might see |
| --- | --- | --- |
| MainActivity, HomeScreen, HomeViewModel | Compose Home, Glance, For You, media, Spaces, Conversations, search overlay and inline composer | Keyboard moves content, wrong state resumes, search steals a conversation draft |
| AppCatalog, Search, Habits, LocalIntents | Discover apps and shortcuts, rank suggestions, handle supported local commands | A shortcut opens the right place but leaves the task unfinished |
| MorphyApp / AppGraph | Constructs settings, providers, tools, runtime and services. Supplies prompt and context | A registration or configuration error can affect many entry points |
| AgentRuntime | App-scoped conversation sessions, active and background work, pending questions, cancellation and rendering | A card can outlive the work or a new request can cancel an unfinished one |
| Core Agent, ToolRegistry, Autonomy | Model rounds, tool selection, risk gates, return results and history | Early completion, repeated actions, or approval attached to the wrong step |
| Surface, canvas, workspace | Typed cards, forms, controls and the visible state of an ongoing task | A reassuring card can appear before the external effect is verified |
| DeviceTools, NotificationFeed, ForYou | Device actions, recent chats, notification replies and app handoffs | Stale notification, duplicate contact names or unsupported reply action |
| OperatorTool, OperatorLoop | Choose a screen backend, inspect nodes, request one action, then observe again | UI changes, unseen dialogs or missing labels defeat the plan |
| LiveSession, LiveService, GeminiLive | Audio focus, microphone foreground service, streaming connection, playback, tools and interruptions | Connecting then stopping, stale mic, or a lost response |
| MorphyHost | Separate app identity, client checks, display/session lifecycle and app interaction | Signer mismatch, denied launch, lost accessibility binding or stuck display |
| LineageOS | Owns process lifetime, activity placement, input, permissions, focus, power and Overview | An APK feature can compile yet remain unavailable under platform policy |

## 3. Follow one instruction through the system

**Example** · “Send hi to Jalaj and ask him how he’s doing.”

| Step | Required outcome | What must never be inferred |
| --- | --- | --- |
| Understand | One send goal with two content requirements. “Hi Jalaj, how are you doing?” is one possible draft. | That a search for Jalaj is the goal |
| Resolve | Identify the person, app, account and profile. Ask one focused question when ambiguous. | That a partial name match is enough or SMS is an acceptable fallback |
| Choose | Prefer an exact reply action if it reaches the intended conversation. Otherwise use an eligible operator route. | That opening a chat on display 0 prepares a different display |
| Prepare | Match the active conversation and complete draft. Show the user the pending action whenever policy requires it. | That approving one draft authorizes a modified one |
| Commit | Record an attempt before dispatch. Allow one submission. | That a timeout means nothing happened |
| Observe | Look for the new outgoing content in the intended conversation or a trusted receipt. | That a tap, empty composer, old matching message or model summary proves sending |
| Report | Give the strongest supported state and a next step for uncertainty. | That submission proves delivery or reading |

**What went wrong previously.** The prompt rewarded the fastest route. Shortcuts were considered early. A separate operator loop accepted a model's done call. In the quiet path, the initial confirmation implementation returned false. Any of these could prevent completion. The historical Jalaj turn lacks a full trace, so its exact branch remains unknown.

**Target state model** · requested → resolved → prepared → awaiting approval when needed → attempted → submitted → sent → delivered if independently evidenced. Declined, blocked and cancelled are valid outcomes. After a potentially effective action, interruption leads to unknown until reconciliation. An unknown result must never trigger a blind resend.

**Milestone 1 boundary.** This candidate adds goal checks, evidence-aware replies and duplicate protection. The app-side attempt marker uses a digest of the original normalized request in app-private no-backup storage. It guards recognized user turns against repeated tool attempts and prompts before a later identical request. It cannot prove equivalence between paraphrases, infer what a remote service did, or provide exactly-once delivery across devices. Test Live, proactive automation, direct card actions and typed requests separately.

## 4. Where intelligence and data live

- **Local first.** Home checks onboarding, demo and local matches before a network-backed turn. Supported device actions can work without an AI provider. This is useful when offline. It also creates an alternate execution path that needs the same outcome checks.
- **Conversational agent.** The runtime supplies the user request, recent history, tool schemas and context to the configured provider. The core loop streams answers, runs tools and returns observations for another round. Model choices include OpenAI-compatible backends, Anthropic and a configurable local endpoint. A local endpoint can still be on another machine.
- **Voice.** A short spoken turn can enter the ordinary request path. Holding the orb starts a separate Gemini Live session with its own key, spending limit, connectivity checks, audio policy and websocket. A working text provider does not establish a working Live session.
- **Context.** Depending on settings and the tool, app usage, replyable chat names, notifications, screen text, images and voice may reach a provider. Background display isolation does not imply local inference. Screen and notification text are untrusted inputs.
- **Persistence.** Settings use DataStore and key encryption helpers. The conversation file, archived conversations, canvas, Spaces, Later, usage and activity ledger have distinct lifetimes. A task shown in history need not still be running. A ledger entry records what a tool reported. It is not a transactional receipt.
- **Privacy review.** Ledger and diagnostic paths can include tool arguments, content and observations. Restrict release logging to state transitions, timing, non-sensitive identifiers and error classes. Review retention, clear-history behavior, backups and what is sent to each provider before widening access.

## 5. Two ways to interact with another app

| Property | Visible operator | Quiet operator |
| --- | --- | --- |
| Interaction surface | The screen the user is using | A separate host-created virtual display |
| Executor | Morphy OperatorService | MorphyHostAccessibilityService through QuietHostClient and Binder |
| Main benefit | User can see and take over | User can keep using the primary display |
| Main risk | Interruption or a wrong visible tap | Wrong task placement, hidden prompts, focus leakage or a stale target |
| Required failure behavior | Explain what needs user action | Stop, explain and offer an explicit visible choice. No silent switch |

### Inside the quiet path

1. RouteFacts inspects app capabilities and host availability. QuietHostClient checks the host identity and binds to the service. The host must independently validate its caller. Availability, compatibility and user consent are different facts.
2. Protocol 2 adds third-party operations alongside the catalog pilot. The catalog renderer and synthetic fixture exercise controlled content. They cannot establish how WhatsApp behaves.
3. VirtualAppDisplay requests a 720 × 1280 display at 240 dpi. With the relevant grants it requests a trusted display, its own group and focus, and protection against stealing top focus. ActivityOptions carries the target display ID. Android decides whether to permit the launch.
4. The host accessibility service reads windows for the secondary display, exposes bounded node data and maps handles to actions. A generation distinguishes observations. The operator can tap, type, scroll or use Back. A changed screen requires fresh observation.
5. Stop, lock, timeout, loss of the client or a protected surface must release work. Test each separately, including a late callback after cancellation. Verify the primary display, keyboard, media and foreground app remain unchanged.

**Critical limitations.** The virtual display shares Android user and app state. It is not a separate device, account or security sandbox. A single-task app may reuse an existing activity. Background activity launch permission does not guarantee focus isolation. Sensitive-node checks and password redaction are present. The reviewed node path does not establish complete window-level FLAG_SECURE enforcement. In particular, a display secure flag is different from a window secure flag. Keep sensitive flows out of the pilot until tested.

## 6. What changed in LineageOS

| Layer | Actual change | Deployment status |
| --- | --- | --- |
| Device product | device.mk includes morphy/product.mk. SCOUT_MORPHY selects a host or matched pair, host permission XML and optional debug fixture. It defaults off and restricts the pilot to regular Scout eng/userdebug. | **Source** · device eff898c. The installed ROM reports user. Resolve this mismatch before claiming reproducibility. |
| Host packaging | The host module specifies privileged and system_ext placement. The matched pair can also use prebuilt APKs. Package placement, permission XML, signer and client trust must agree. | **Device** · platform-signed host running via RAM overlay. The source module alone does not specify the same platform certificate. |
| Display power patch 0001 | LogicalDisplayMapper can preserve a separate display group behind resource, setting and ownership checks. | **Source** · dedicated grouping is conditional. It does not redefine the power key or guarantee independent sleep. |
| Identity and focus patch 0002 | Adds a host display registry and narrow RootWindowContainer exclusions for accepted displays during primary focus selection. | **Source** · designed to leave unregistered displays on upstream behavior. |
| Registration patch 0003 | Enables wiring gates and adds registration and user-switch hooks in DisplayManagerService. | **Source** · verify patch application, registration timing, token death, user switching and group assignment on a booted build. No evidence of deployment from the APK update. |
| SystemUI | Separate default-off workspace status patch observes a qualifying catalog notification behind resource, signer and presentation gates. | **Source** · proposed indicator. An app notification alone does not demonstrate this SystemUI path. |
| Home motion | Separate framework, Shell and Quickstep pilot for standalone Home transitions. A second experiment embeds Morphy-style surfaces inside Trebuchet. | **Paused** · Quickstep de90547 was tested. Standalone Morphy remains selected. |
| Audio | The framework tree contains an audio review. Live uses app-level focus, microphone, route and interruption logic. | **Design** · no verified private audio routing or always-on wake word. |

### Why root alone did not solve the display problem

The earlier debug-signed host could create a display, but Android denied a third-party launch there. Privileged placement enabled some permissions. Platform signing was also needed for the tested grant set. The current host is a separate UID with broad capabilities. The ordinary Morphy client uses its pilot signer and must pin a trusted host certificate.

**Device check** · Android 17, LineageOS 24.0-20261217-UNOFFICIAL-scout, user variant, SELinux enforcing. Both accessibility services were bound. The host had ADD_TRUSTED_DISPLAY, INTERNAL_SYSTEM_WINDOW, INJECT_EVENTS, START_ACTIVITIES_FROM_BACKGROUND and QUERY_ALL_PACKAGES. These grants are powerful. Restrict operations by caller, user, target package, active session and display. Re-evaluate each grant before production.

**Fragile deployment** · the system_ext partition is read-only EROFS. Temporary overlays cover priv-app and permissions, and the built-in host copy is masked. A full reboot loses this arrangement. Recheck active APK paths, certificate pins, grants, service bindings and display eligibility after any restart. A newly installed client cannot make the framework patches permanent.

## 7. Failure map

| Priority | Boundary | Early warning | Required check or mitigation |
| --- | --- | --- | --- |
| Critical | User goal → tool | Opens a chat, omits the question, wrong app | Check recipient, channel and all clauses against original input before committing |
| Critical | Submission → retry | Timeout, repeated send or contradictory status | Persist attempt first, suppress retries, compare fresh evidence, ask before repeating |
| Critical | Voice → operator | A general-purpose tool could bypass a voice restriction | Enforce policy at the final action across every backend. Test indirect sends and spoken approval refusal |
| Critical | Host → system | Another caller, profile or display receives input | Verify caller, session ownership, token death and display ID. Reject stale handles and protected content |
| High | Live startup | Connects then stops | Distinguish foreground promotion, audio capture, socket acceptance, first response and teardown using redacted events |
| High | Quiet approval | Task appears to stall or returns a refusal | Surface an actionable pending state. Never equate host availability with consent |
| High | Reboot → host | Ordinary host returns or required grants disappear | Verify the matched pair after cold boot. Fail closed and preserve ordinary Home |
| High | Notification → chat | Same name in multiple accounts or expired reply action | Require exact identity and channel. Ask when uncertain. Never silently substitute another transport |
| High | Background work → foreground | Keyboard disappears, app moves, audio pauses | Test concurrent typing, playback and task reuse. Verify Stop releases each resource |
| Medium | Home → system gestures | Jank or missing return animation | Preserve the preferred layout, profile at matched refresh rates, keep launcher experiments separate |

## 8. Incremental roadmap

| Stage | Deliverable | Evidence needed to move on |
| --- | --- | --- |
| M0 · baseline | Known artifacts, repeatable tests and rollback | Record hashes, device state and known failures. Keep a working Home. |
| M1 · messaging | One complete goal from request through evidence | Synthetic success and failure tests plus a controlled test account. Verify both clauses, correct recipient/channel, one submission and truthful status even after interruption. |
| M2 · hands-free | Reproducible voice startup and recovery | Five starts, sustained two-turn conversation, app switching, network loss, interruption, lock, Stop and clean restart. Compare minimal and full tool declarations. |
| M3 · combined operation | Voice plus a read-only isolated task | Main-screen typing and media continue. No wrong-display input, stale service, leaked display or silent visible fallback. |
| M4 · durable OS integration | A repeatable image with least privilege | Verify package signing, cold boot, update, retained data, rollback, SystemUI status, stop behavior, power and thermal measurements. |
| Later · product choices | Evaluate deeper native integration | Compare structured app functions, a smaller system broker, user-visible controls and native transitions one experiment at a time. |

The earlier integration proposal includes a system-server broker, richer context collection, a global kill control and broader default permissions. These are ideas requiring separate review. Do not treat them as deployed capabilities or as prerequisites for M1.

## 9. Decisions for product review

| Decision | Recommended starting point | What would change it |
| --- | --- | --- |
| If a person has several channels, what should Morphy do? | Ask once and offer a remembered per-person preference | A clearly specified channel or a user-confirmed default |
| When should it say “sent”? | Require new outgoing evidence or a trusted provider receipt. Say “submitted” when only dispatch is known. | A provider gives a stronger delivery or read receipt |
| How much autonomy should voice have? | Let it prepare a draft. Require a real review control for sensitive final actions. | A separately reviewed authorization design with clear identity and revocation |
| Should quiet work interrupt the user? | Show progress and Stop. Request attention only for a decision or failure. | The user explicitly chooses to watch or take over |
| Should we replace Home? | Keep the standalone experience and treat native motion as a separate investigation | Demonstrated feature parity, measured improvement and acceptance of the layout |
| What should live in Android itself? | Keep reasoning and credentials in the app. Put only necessary enforcement in a narrowly scoped trusted component. | Evidence that an app boundary cannot enforce a required invariant |

**Suggested review exercise.** Pick a task, name the exact final state, identify which component can observe it, and decide how Morphy should behave if observation fails. This exposes design disagreements before another feature is added.

## 10. Source and evidence index

Paths below are relative to the two sibling project roots. The client repository is morphy. Platform experiments are under Scout.

| Start here | What to inspect |
| --- | --- |
| [Reliability milestone](RELIABILITY_MILESTONE.md) and [client architecture](ARCHITECTURE.md) | Test gates and client implementation |
| [Earlier system integration proposal](SYSTEM_INTEGRATION.md) | Long-range ideas. This file is a local draft and may be absent in a clean checkout. |
| [AppGraph](../app/src/main/kotlin/bhupendra/morphy/MorphyApp.kt) and [AgentRuntime](../app/src/main/kotlin/bhupendra/morphy/agent/AgentRuntime.kt) | Registration, context, prompts, session state and approvals |
| [Agent](../core/src/main/kotlin/bhupendra/morphy/core/agent/Agent.kt) and [Operator](../core/src/main/kotlin/bhupendra/morphy/core/operator/Operator.kt) | Model and action loops |
| [LiveSession](../app/src/main/kotlin/bhupendra/morphy/agent/LiveSession.kt) and [GeminiLive](../core/src/main/kotlin/bhupendra/morphy/core/llm/GeminiLive.kt) | Audio lifecycle and network transport |
| [Quiet client](../app/src/main/kotlin/bhupendra/morphy/operator/QuietHostClient.kt) and [route facts](../app/src/main/kotlin/bhupendra/morphy/operator/RouteFacts.kt) | IPC, session and backend selection |
| [Host](../../Scout/Source/android_packages_apps_MorphyHost/host/src/org/morphy/host/) and [framework](../../Scout/Source/android_packages_apps_MorphyHost/framework/README.md) | Host 0219bf4, Binder, accessibility, display policy and patch ordering |
| [Product selection](../../Scout/Lab/morphy-scout-device/morphy/product.mk) and [SystemUI](../../Scout/Source/android_packages_apps_MorphyHost/framework/systemui/README.md) | Packaging restrictions and status indicator gates |
| [Launcher3 experiment](../../Scout/Source/android_packages_apps_Launcher3/quickstep/src/com/android/launcher3/morphy/) | Paused Trebuchet integration |

The pre-update client SHA-256 begins 1eff2049 and the host begins b768a50e. These identify pilot artifacts, not the platform source revision. Record each candidate separately so later observations stay attributable.

## 11. Installed M1 candidate · 105c7dd

Scout accepted the optimized client update. The installed SHA-256 was 0827514e94c30f2162b6483651cf237d0a6341bd4dc2a37e9fc21434f1435f53. The host still matched b768a50e. Home remained Morphy and both accessibility services were bound. The local run passed 231 core and 47 application tests.

The core agent keeps structured attempt records in memory per session. The app ledger separately persists attempt markers in no-backup storage. For tracked sends, SendGoalContext carries the original goal fingerprint through clarification and tool dispatch. This matters when the second turn is just “WhatsApp”. The marker stores no receipt and a later identical request can require manual reconciliation. The full file-backed core journal is tested separately and is not the active Android store.

**Still open** · verify a controlled recipient, actual outgoing text, an interrupted submission, account selection and safe restart on hardware. The parser is rule-based and cannot guarantee coverage for every language or phrasing. No real message was sent during the build and installation checks. M2 hands-free diagnosis remains separate.
