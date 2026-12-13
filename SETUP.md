# Setup

You need: a private GitHub repo + a secret Gist (the launcher's cloud channel), a GitHub token,
Android Studio (or a JDK 17+ and the Android SDK), and the child's phone (Android 12+, API 31).

## 1. GitHub side (one time)

1. Create a **private** repo, e.g. `child-monitor`. Put `examples/users.cfg` at its root and one
   `<name>.cfg` per child next to it (start from `examples/Alex.cfg`; the file name must equal
   the `name` in `users.cfg`). The phone fetches these about every 15 minutes.
2. Create a **secret Gist** with a placeholder file (e.g. `device_heartbeat.json` containing
   `{}`). Copy only the ID (the long hex string), not the whole URL. The phone writes photos,
   messages and logs here.
3. Create a **classic** personal access token with `repo` and `gist` scopes and a real
   expiration date (fine-grained tokens cannot use the Gists API). The launcher warns when it
   is within 14 days of expiring; renewal is a QR rescan.

## 2. Build and install

```
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk   # first install: no -r
```

Set it as the default Home app when Android asks (or Settings > Apps > Default apps > Home app).
On Android 13+, a sideloaded app needs: Settings > Apps > Lockdown Launcher > ⋮ > *Allow
restricted settings* before Accessibility / Notification access can be enabled.

## 3. Provision the phone

Edit `examples/qr_payload.json` with your token, Gist ID and repo URL
(`https://api.github.com/repos/<you>/<repo>`), turn it into a QR code with any QR generator, and
scan it on first launch. Pick the child's profile when asked. The app derives
`users.cfg`/`<name>.cfg` from `repo_url`.

Then, from Settings (parent PIN, set on first use): enable Device Admin (uninstall protection),
Accessibility protection and Message monitoring, and accept the battery-optimization prompt.

## 4. Schedule calendar (optional)

Create a separate calendar the child cannot see, with events titled by keyword (`School`,
`Bedtime`, `Sick`, ...). Put its private ICS URL in the bundle's `calendar_ics_url`. Keyword rules
in `examples/Alex.cfg` decide what each keyword unlocks; override rules replace the base rule,
and rule order is priority.

## What `examples/` contains

| File | Purpose |
|---|---|
| `qr_payload.json` | The three fields the QR code carries |
| `users.cfg` | List of child profiles |
| `Alex.cfg` | A per-child bundle: whitelist, keyword rules, rules-reading config |

`ExamplesContractTest` parses these with the app's own code, so they stay valid.
