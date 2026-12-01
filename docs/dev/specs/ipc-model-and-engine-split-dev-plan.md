# Dev plan: typed IPC model (#266) and the engine split (#265)

> **Status: draft of 2026-12-01, prepared against `origin/main` `c8a20563`.** Work in progress: the measured sections are filled in as the three read-only investigations finish. Nothing in the code has been changed for this plan.

Two issues from the architecture review of 2026-10-31, both P2, `ready for development`, both decided by the owner on 2026-11-21 (questionnaire index #870):

- **#266** — the daemon's wire contract is hand-concatenated JSON; `error` mixes stable tokens with free exception text. Decided: typed DTOs in `:app:ipc-model` now (option B), verb by verb.
- **#265** — every daemon builds the mirror engine as its `MountHost`; the daemon infrastructure lives in `:app:sync`. Decided: the full engine split now (option A), in several PRs.

This plan is for coding agents working in parallel: it gives the slices, the order, the files each slice touches, the gate every slice must pass, and the places where two agents would collide.

## 1. Constraints that do not move

_(filled in below — ground truth, slices, gates, risks, decisions)_
