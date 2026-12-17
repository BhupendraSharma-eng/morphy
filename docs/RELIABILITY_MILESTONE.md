# Morphy reliability checkpoint · 17 December 2026

## Scope and baseline

Keep standalone Morphy Home on Scout. Pause Launcher3 migration, new features, cloud builds and ROM changes while we establish one reliable task path. The goal is to follow the full instruction and report an outcome the user can trust.

| Area | Evidence | Remaining risk |
| --- | --- | --- |
| Home | Scout resolves Home to bhupendra.morphy. Floating search and inline composer were exercised in the prior pilot. | This does not establish animation parity or long-term stability. |
| Pilot | Installed APK hashes match the platform-test pair. Morphy starts with 1eff2049 and MorphyHost with b768a50e. Source baseline fe40558 uses a build-time host certificate pin. | The privileged host is a temporary root overlay. A reboot can remove it and leave the companion pinned to a different signer. Verify the pair before every device test. |
| Isolated apps | A previous run reached WhatsApp on a secondary display. | Opening an app proves neither task execution nor isolation under concurrent input. Quiet confirmations currently return false. |
| Messaging | The user saw a contact open without the requested message. Source allowed shortcut handoff and an unsupported done result. | No trace proves which route the reported turn used. Exact name matching alone cannot establish the intended channel. |
| Hands-free | User reports connecting then stopping. No fresh microphone start or close code was captured during this inspection. | Both local startup and provider connection remain open hypotheses. |

## M0 · Establish repeatable tests

Keep tests offline with synthetic contacts. Exercise explicit open versus send, a failed action, declined approval, no recipient, ambiguous identity and a duplicate attempt. A passing mock is evidence for that code path only. Preserve the signed pilot and never use a real contact as a test fixture.

## M1 · One complete messaging task

Use the request “Send hi to Jalaj and ask him how he’s doing.” Preserve both parts in one draft such as “Hi Jalaj, how are you doing?” Resolve the account, channel and exact recipient before acting. If the channel is ambiguous, ask once. Never infer SMS as a substitute. Distinguish open, draft, submit and verify. A shortcut may finish an open request only.

1. Carry a structured goal from the original turn through every tool and replan. The first English command guard is temporary and cannot enforce arbitrary paraphrases or model rewrites.
2. Validate the conversation and complete draft against the goal. Respect autonomy and require real approval wherever policy demands it. Provide an explicit pending state for quiet sessions. A denial ends the action.
3. Record one submission attempt per goal across all backends. A timeout after submission is unknown. Reconcile before any retry, including after a restart. Never switch to the visible screen silently.
4. Require observed outbound content in the intended conversation or a trusted provider receipt. Distinguish submitted, sent, delivered and unknown. Bind the final user-facing answer to that evidence, including streamed output.

Exit only after scripted failures and a controlled test account demonstrate both clauses, correct recipient and channel, one submission, honest failure and zero duplicate sends. No production contact is needed.

## M2 · Restore hands-free independently

Test the same signed companion with the correct host pin. Capture only stage, time and numeric status. Check gesture, start policy, microphone foreground promotion, audio capture, socket setup, ready, first reply and teardown. Compare a minimal session to the full tool schema with the same account and network. Keep hands-free external-action limits in place. Test five starts, a two-turn conversation, app switching, connection loss, lock and Stop. Require clear errors, no stale notification, no lingering mic and successful restart.

## M3 · Integration

Combine voice and one read-only isolated task while typing on the main display. Verify no focus theft, interference, wrong profile, secure-window leakage or orphan task. Check explicit cancellation and host loss. Only then evaluate persistent ROM packaging. Revisit launcher work separately after user review.

For each stage record commit, signed artifact hash, device setup, scenario, expected and observed results, residual failures and rollback. Do not promote a stage on build success alone.
