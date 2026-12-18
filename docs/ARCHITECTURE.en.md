[Русский](ARCHITECTURE.md) | **English**

# AVM: core architecture (1.0.0-b1, "raw" build)

The native core `libavmcore` (C++17, NDK) implements all the logic: settings, logs, modules, crash reports, information gathering.
Kotlin is responsible only for the UI and for system APIs that are not available from native code (`PackageManager`, `Activity`).

```
app/src/main/cpp/
  core/        common, log, fs, json, archive(tar+gzip), exec, platform, settings,
               supervisor, crash, core (+ headers paths.h, rootsock.h)
  modules/     device, security, virt, support
  helper/      avm_root.cpp  (a tiny executable that su runs during the root check)
  jni/         jni_bridge.cpp  <->  Native.kt
  tests/       test_main.cpp  (runs on a computer, no Android needed)
kotlin/        Native, Core, AvmApp, HomePage, AppSettings (wrapper), LogExporter ...
```

## Data in /data/data/ru.zhenya3415.androidvm/

| Path | What |
|---|---|
| `settings.json` | settings (the schema is validated; an invalid value falls back to the default; a corrupted file becomes `settings.json.corrupt` + reset) |
| `logs/latest.log` | application log for the current run (`.1` — older part, `.prev` — previous run) |
| `logs/modules.log` | module log for the current run (`.1`, `.prev` — the same) |
| `tmp/app-logcat.log`, `system-logcat.log` | logcat recordings of the app and (with root) the system (`.1`, `.prev` — the same) |
| `updater/latest_apk.apk` | the latest APK from GitHub (see "Updates") |
| `updater/latest_apk.apk.part` | a partially downloaded APK; it becomes `latest_apk.apk` only after the size and SHA-256 check |
| `updater/meta-data.json` | APK metadata: `version`, `channel`, `sha256`, `changelog` |
| `containers/<id>/settings.json` | container settings (a placeholder for the future); `<id>` is the name the user enters |
| `machines/<id>/settings.json` | VM settings (a placeholder for the future); `<id>` is the name the user enters |
| `evidence/` | evidence around failed checks (logcat, dmesg, tombstone) |
| `crash-pending/` | emergency dump from the signal handler (it cannot write to `/sdcard`), picked up on the next launch |

## Data in /sdcard/AVM/

Needs all files access. It is mandatory: the initial setup does not go past the "Permissions" step without it, and if access is revoked later `MainActivity` returns to that step.

| Path | What |
|---|---|
| `logs/logs-yyyy-mm-dd-hh-mm.tar.gz` | a folder for manually saved logs. There is no "Save" button in the UI right now: "Send logs" opens the system share sheet right away. Auto-delete and "Clear cache" still handle this folder |
| `crash-reports/crash-yyyy-mm-dd-hh-mm.tar.gz` | crash reports and startup-failure reports (see "Auto-delete" below) |

The archives are plain `.tar.gz` (tar inside gzip) with files inside. If the name is taken (two reports within a minute) a suffix is added: `...-hh-mm-2.tar.gz`, `-3`, and so on. The name is chosen and the file written under one lock (`saveArchive`), so parallel reports never overwrite each other.

File writes are atomic (tmp -> fsync -> rename).

## Logs

Levels match the settings: Off / Info / Warning / Error / Debug. Files are written according to the setting (applied immediately).
**Module** records always go into a ring buffer (4096 entries) at Debug level, regardless of the setting.
Log messages are written in English so that exported reports are consistent.

## Crash report

`crash-2026-12-07-10-30.tar.gz` (in `/sdcard/AVM/crash-reports/`) contains:
`latest.log`, `modules.log` (the whole module buffer at Debug level), `session/...` (the phone snapshot and logcat recordings), `settings.json`,
`containers/*/settings.json`, `machines/*/settings.json`.

A startup-failure report (a stage or a module did not make it) is the same kind of archive with a single `bug-report.txt` file.

Who creates a report:
1. A **critical module** ran out of attempts -> `Core::crash`: critical data is flushed (hooks, each with a 2 s timeout), the archive is built, the process exits.
2. An **unhandled Java exception** -> `Native.nativeCrash`, then the system's standard handler.
3. A **signal** (SIGSEGV, SIGABRT, SIGBUS, SIGFPE, SIGILL): the handler only makes async-signal-safe calls — the reason goes into `latest.log` and the buffer dump into `crash-pending/`; the archive is built on the next launch (compression inside a signal handler is unsafe, and it cannot create folders or write to `/sdcard`). If writing to `/sdcard` fails (access revoked), the dump and that run's `latest.log` stay in `crash-pending/` until access is available. The signal is passed on to the previous handler, so Android's tombstone is preserved.

## Modules and the supervisor

Each module runs in its own thread. The supervisor:
- starts modules according to their dependencies; a dead dependency does not block (the module runs without its data);
- watches the heartbeat (`ctx.beat()`); without it for longer than `heartbeatTimeoutMs` (8 s by default, 6 s for the `settings` service) the module is considered **hung**: the thread is abandoned (it cannot be killed), the generation changes, and late results from the abandoned thread are ignored;
- on failure (exception, `false`, hang) restarts the module up to **3 times** (300 ms pause x attempt number); the failure counter is reset if the module then stays in `Ready` for more than 5 minutes;
- after the third failure: a **non-critical** module is marked `dead` (the others keep working), a **critical** one -> graceful shutdown of the whole program;
- reports state changes to a listener (Kotlin refreshes the screen).

| Module | Critical | Depends on | What it does |
|---|---|---|---|
| `storage` | yes | — | data directories exist and are writable |
| `settings` | yes (service) | storage | background writes of `settings.json`, merging quick edits |
| `device` | no | — | model, Android, kernel, CPU/ABI |
| `security` | no | — | SELinux, root, root manager |
| `virt` | no | security | hypervisor, AVF |
| `support` | no | device, virt | verdict: supported / partial / not supported |

A new module: a `bool run(ModuleContext&)` function + a `ModuleSpec` in `Core::registerModules()`.

## How information is obtained (Home screen)

- System properties: `__system_property_find/read_callback` (libc) instead of spawning `getprop`.
- Kernel and architecture: `uname()`; ABI: `ro.product.cpu.abilist`.
- SELinux: `/sys/fs/selinux/enforce` (EACCES = policy is enforced), refined with `getenforce` when root is available.
- Root: the indicator is the kernel reporting `uid=0` for the process that connected to our socket. The app listens on an abstract unix socket with a random name (`avm.root.<hex>`) and runs the helper `libavmroot.so` via `su -c`; the helper only connects to the socket, and `SO_PEERCRED` supplies the connecting uid. The text printed by `su` is not trusted. The helper is built as an executable named `lib*.so`, so it ships in the APK and lands in `nativeLibraryDir` next to `libavmcore` (hence `useLegacyPackaging = true`: libraries are extracted to disk). It is started without `POSIX_SPAWN_SETSIGDEF`: on bionic that flag killed the child with `_exit(127)` before su even ran. Several ways of invoking su are tried (`su`, `/system/bin/su` — KernelSU intercepts exactly this path, `/system/xbin/su`, `/debug_ramdisk/su`, `/sbin/su`, `/data/adb/ksu/bin/su`), with a 20 s timeout for the root prompt, a heartbeat while waiting, and cleanup of the process group. An explicit refusal from the manager or an undismissed prompt stops the sweep so the prompt is not shown again. Manager: Magisk answers `su -v`/`-V` by itself, without a root prompt, so its type and version are known even without permission; with root, `su -v` is used, then the files `/data/adb/ksud|apd|magisk`.
- Re-check: when the user returns to the app (`Core.refreshInfo`, at most once every 3 s) `Supervisor::rerun("security")` restarts `security` and its dependents `virt` and `support`; the old values stay on screen until the new ones arrive.
- Hypervisor: `ro.boot.hypervisor.*` (with root, if SELinux hides the property from the app, the value is read via `su -c getprop`), nodes `/dev/kvm|gunyah|gzvm` (via `su` with root, otherwise `access()`).
- Principle of honesty: every statement is Yes / No / Unknown. "No" is allowed only after a real check (ENOENT, an AVF answer, a `/dev` sweep with root); an access denial or "could not check" means "unknown", not "absent".
  - Support for regular VMs is confirmed only by: the `vm info` answer (it outranks everything, "no" is also an answer), or a `/dev/kvm|gunyah|gzvm` node plus the property. `ro.boot.hypervisor.*` properties and the `virtualization_framework` feature alone are a claim: at most "unverified".
  - With root and no node in `/dev` there is nothing to run VMs on: the verdict is "not supported". Without root the node cannot be checked (SELinux), so the verdict there is "unverified", not "no".
  - The hypervisor name derived from a node is a fact; derived from a version string it is a claim: the screen shows "(unverified)".
  - `vm info` counts when the exit code is 0 and the wording matches AVF exactly; arbitrary error text is not treated as an answer.
  - Root: `granted` (uid=0), `denied` (the manager refused), `unknown` (the prompt was not dismissed, or the helper could not connect to the socket, e.g. because of SELinux), `missing` ("not granted": su exists, but root was not granted to this app), `nosu` ("su not found": no way of calling su started at all), `unsupported` (SuperSU). Root is optional: without it the app runs in limited mode and the home screen shows a "Root not granted: the check is incomplete" banner.
  - AVF and support verdicts: `full / partial / unverified / none / unknown`.
- AVF: the system side (`PackageManager.hasSystemFeature`, APEX `com.android.virt`, the `vm info` answer with root) + support for **unprotected** VMs. "Full" = system AVF + regular VMs; protected VMs (pVM) are not required for it. "Partial" — only one of the two, "none" — neither.

## Build and verification

APK: Android Studio / `./gradlew assembleDebug` (requires the Android SDK, NDK and CMake 3.22.1 from the SDK Manager). Only `arm64-v8a` is built: AVF runs on arm64. Native libraries are linked for 16 KB memory pages (`-Wl,-z,max-page-size=16384`, Android 15+).

Core tests on a computer:
```
cd app/src/main/cpp
cmake -S . -B /tmp/avm-build -DAVM_BUILD_TESTS=ON -G Ninja && cmake --build /tmp/avm-build && /tmp/avm-build/avm_tests
```

## Updates

- Check: GitHub Releases (`UpdateChecker`), the "Releases" or "Beta" channel. The APK (size, SHA-256 from `digest`) and the description (Markdown -> plain text) are taken from the release.
- A manual check opens the update dialog (`UpdateDialog`): a title as in "About", the APK size in the centre, the changelog on the left, "Update" and "Remind later". The automatic check at launch shows a banner on the home screen; tapping it opens the same dialog.
- "Update": the download shows a blue bar with the percentage on the right. When it finishes, the package installer asks to confirm the installation (once VMs exist it will offer to shut them down, `VmGuard`) or to cancel.
- Cancelling: the APK stays in `<app data>/updater/latest_apk.apk` (next to `meta-data.json`). On the next check the file is reused if it is not stale (its tag matches the latest release) and not damaged (size, SHA-256, package, version, signature identical to the installed app). Otherwise it is deleted and downloaded again. At launch an already installed APK is deleted (`UpdateStore.cleanupInstalled`).
- "Remind later": the banner and the automatic check stay silent about that version until the interval passes (3 days by default, configurable 1–30 days, key `update_remind_days`). A newer version resets the deferral. The reminder arrives as a notification (`UpdateReminder`: an inexact alarm `setAndAllowWhileIdle`, restored after a reboot by `BootReceiver`; Android 13+ needs the notification permission) and as a banner when the app is opened. A stale `latest_apk.apk` (its version differs from the latest release) is deleted, the current one is downloaded again with all the checks.
- `glassphysics` module: physically based liquid glass (refraction, Fresnel, absorption, dispersion, caustics), see `docs/PHYSICAL_GLASS.md`. Not wired into the UI yet.
- "Interface graphics" (Theme and style): presets Low (no effects), Medium (blur), High (blur + Liquid Glass), Maximum (+ physical glass `glassphysics` on the dock and indicator). The preset is not a separate key: it is derived from blur / liquid_glass / physical_glass and shows "Custom" when they differ.
- The initial setup (AOSP-style): animated welcome with language choice → theme and style → permissions → "All set". It sends no requests to GitHub: the auto-check is enabled in Settings.

## Permissions

One is mandatory: access to all files (crash reports and logs in `/sdcard/AVM`; setup does not continue without it). The rest are optional: notifications (update reminder), root (full logs and an exact hypervisor check), running without battery restrictions (so the system does not stop the manager), installing apps (requested when an update is installed). Status and re-granting: Settings -> Permissions.

## Check without root

Improved: without root, a `/dev/kvm|gunyah|gzvm` node that SELinux hides (stat returns EACCES instead of ENOENT) counts as existing. Control: a name that certainly does not exist in `/dev` must honestly return ENOENT, otherwise an access denial proves nothing.

### Idea: Shizuku or wireless ADB (not implemented)

The idea: Shizuku or wireless debugging instead of root for `vm info`. The AOSP documentation (`custom_vm.md`) runs `/apex/com.android.virt/bin/vm` after `adb root` and says nothing about running it as the shell user, so this has to be verified on a device before building anything.

## Log storage

Every log (`latest.log`, `modules.log`, the logcat recordings in `tmp/`) has three files:

- `name` — the **current run**, newest at the end;
- `name.1` — the older part of the current run. When `name` reaches the limit it becomes `name.1` (the old `.1` is deleted) and a new `name` starts;
- `name.prev` — the **previous run**. At app start the old `name` is renamed to `name.prev` and `name.1` is deleted.

So:

- the history is always at least one segment long, and writing never stops or wipes everything at once;
- restarting the app does not lose the previous run (it is in `.prev`), and `latest.log` is always about the current run and starts with a `-- session start ... --` mark;
- logcat recordings have no time limit; if the logcat process ends by itself after running for at least 10 seconds it is restarted after 3 seconds. One that fails right away (no `su`, denied) is not restarted.

The segment limit is fixed in code: 16 MB (`logstore::kDefaultSegment`), there is no setting for it. Maximum disk use: 3 × 16 MB per log. All three files go into the export; the crash archive takes the last 2 MB of each.

## Auto-delete

The "Auto-delete logs and reports" setting (`autodelete_days`: off, 1, 3, 7, 14, 30, 90 days, default 30) sets how long crash reports (`crash-reports/`) and saved logs (`logs/`) in `/sdcard/AVM` are kept. The cleanup runs at launch (`Core::autoCleanup`), not when a crash happens, so the user can be told about it. Only `crash-*.tar.gz` and `logs-*.tar.gz` are removed, other files are left alone. A changed setting takes effect on the next launch. "Off" disables deletion by age, but the cap of 100 crash reports (protection against crash loops) stays.

If anything was deleted, the home screen shows a card: "An **auto-delete** of all crash reports and logs for all time was performed." (the word "auto-delete" in red) plus a line with the number of files and the retention. Tapping hides it, and it comes back only after a new auto-delete. Manual "Clear cache" does not trigger it.

## Data and cache (Settings)

- **Reset settings to factory defaults**: every `settings.json` value returns to its default, including `setup_done`: the app walks through the first-run setup again. Language, theme and log size apply immediately. Containers, VMs and a downloaded update are untouched.
- **Clear cache and temporary files**: wipes the logs (`latest.log`, `modules.log` with `.1` and `.prev`), the logcat recordings, the phone snapshot, all crash reports (`/sdcard/AVM/crash-reports`) and saved logs (`/sdcard/AVM/logs`) for all time with nothing left behind, the crash dump, evidence and the export cache (`cache/shared`, `cache/bugreport`). Settings, `containers/`, `machines/` and a downloaded update (`updater/`) stay. Logging continues into the same files.

Both actions ask for confirmation in a separate dialog. The update reminder interval is chosen from a list: 1 day, 3 days, 1 week, 2 weeks, 1 month.
