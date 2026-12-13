# Lockdown Launcher

A custom Android HOME-screen replacement for parental control on a child's phone — strict
whitelist ("default-deny"), no third-party paid cloud service, private GitHub repo/Gist for
config sync and monitoring telemetry.

This is the **Android** half of a 2-repo system. The paired **Parent Desktop Manager** app
(Python/Tkinter, not in this repo) is where a parent edits the whitelist, keywords, categories,
and pushes config to the device.

> Full technical build history and design decisions live in [`CLAUDE.md`](CLAUDE.md) — this
> README is the short version.

## What it does

In plain terms, for anyone not reading the code:

- **Replaces the home screen entirely.** Instead of the normal Android app drawer, the kid sees a
  locked-down grid of just the apps the parent has approved. Everything else — including every
  web browser — is invisible and unreachable from this screen.
- **Schedule-aware unlocking.** The parent keeps a separate, private calendar (one only they can
  edit, never the child's own) with events like "School," "Church," "Bedtime," "Sick." The phone
  watches that calendar and automatically changes what's unlocked based on which event is active
  right now — School locks it down tight, Church might swap in a scriptures app, Bedtime silences
  the phone. A "Sick" event layered on top of "School" can override the school rules for that day
  without the parent touching anything else. Events can repeat daily or weekly; skipping or
  editing a single day of a repeating event is honored. The most specific keyword wins, so an
  "After School" event does not also trigger the "School" rule.
  See `SETUP.md` for how to set up the private schedule calendar.
- **Grounded mode.** Add a **Grounded** event to the lockdown calendar (set as an *Override* rule)
  and the home screen shows an orange **GROUNDED** banner, only the apps in that rule open, and
  the Phone and Texts buttons become one-tap **Call Daddy** / **Call Mommy** buttons (names and
  numbers come from the parent list in the Rules Reading tab). No 911 button — the lock screen's
  own emergency call still works.
- **Phone and Messages follow the schedule too.** They are locked like any other app unless the
  active rule lists them. The one exception is a call already in progress, so the child can always
  answer or hang up.
- **Text notifications are removed when Messages is locked** — after the message has been
  captured for the parent's dashboard — except texts from the parents in the call-a-parent list.
  Only text-message notifications are touched, not other apps'.
- **Real apps, not reinvented ones.** Camera, Phone, and Texting open the actual system apps the
  phone already has — spam filtering, RCS, portrait mode, all of it keeps working exactly like a
  normal phone — whenever the schedule allows them.
- **A real app drawer, just filtered.** A proper icon grid with search — it only ever shows apps
  currently approved, not literally everything installed on the phone.
- **Controlled from a parent-side app, desktop or Android.** A separate control app manages the
  whole thing — the approved app list, the schedule, PIN settings — and pushes updates to the
  device automatically, plus a manual "pull updates now" button on the device itself. See "Paired
  project" below for where each half of this currently stands.
- **Monitoring, fed back to the parent.** Photos, videos (as preview snapshots, not full files),
  texts (including RCS, which most monitoring apps can't see), call history (who, not contact
  details), and on-screen message content sync to a private GitHub Gist — no third-party
  monitoring service involved.
- **Sound control on a schedule.** During something like Bedtime, the phone can automatically go
  silent or vibrate-only (optionally still letting real phone calls through), and restores
  whatever the device's own settings were the moment that window ends. Note that a "silent"
  rule is *enforced*: if the child turns Do Not Disturb off, the launcher turns it back on the next
  time it runs (it re-checks every time the home screen opens and about every two minutes).
- **A safety net if things break.** After 5 crashes, the launcher drops to a hardcoded emergency
  screen (Phone/Calendar/Tasks/Camera) that doesn't depend on any of the dynamic/whitelist/calendar
  logic that might be the actual thing that's broken. Requires the parent PIN to clear.
- **PIN-protected settings.** A parent PIN guards the sensitive stuff — temporarily disabling all
  blocking, reassigning which app a button opens, protecting the app from being uninstalled.
- **Tamper awareness.** Notices if someone tries to uninstall the app, turn off its permissions,
  or switch the phone to a different home screen, and reacts.
- **Handles real-world flakiness gracefully.** If the phone loses its connection to the cloud
  account, it assumes an outage first rather than panicking — only falling back to a locked-down
  minimal state after multiple days unreachable, recovering automatically the moment it
  reconnects.
- **Provisioning**: one QR-code scan (github token + gist id + repo URL) sets up a device; the
  parent picks which child profile it belongs to from a list fetched off GitHub.

## Requirements

- **minSdk 31** (Android 12) — this is intentional, not a typo; see `CLAUDE.md`'s "minSdk = 31,
  NOT 33" note if you're tempted to bump it.
- **compileSdk 37** / **targetSdk 36**
- A real Android device to test on — this app is a HOME launcher and an emulator can't exercise
  most of what makes it interesting (Accessibility Service, Do Not Disturb access, camera
  capture, real installed-app resolution).

## Building

Open in Android Studio, or from the command line:

```
./gradlew assembleDebug
```

Install with `adb install -r app/build/outputs/apk/debug/app-debug.apk`. **Use a plain
`adb install` (no `-r`) for the very first sideload onto a fresh device** — a genuinely fresh
install exercises a different code path than reinstalling over an existing copy, and this
project has been bitten by that once already (see `CLAUDE.md`, Stage 2's install-failure note).

## Repo layout

| Path | What's there |
|---|---|
| `app/src/main/java/com/rtvance/lockdownlauncher/` | All Kotlin source |
| `FUNCTIONS.md` | Function registry — every non-trivial function, one row each |
| `SETUP.md` | Step-by-step: GitHub repo + Gist + token, build, install, provision |
| `examples/` | Ready-to-copy `users.cfg`, per-child config bundle, and QR payload |

## Paired project

The launcher is configured by a separate **parent-side manager app** (not in this repo) that
edits the whitelist/schedule rules, pushes them to your private GitHub repo and generates the
provisioning QR code. You can also skip it entirely and author the small JSON files in
`examples/` by hand — see `SETUP.md`.

## Screenshots

_TODO — pending real device screenshots (home grid, App Tray, Settings)._
