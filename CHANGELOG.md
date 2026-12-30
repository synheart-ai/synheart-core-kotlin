# Changelog

All notable changes to this package will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.10.0] - 2026-12-30

Requires runtime 0.50.0 or newer, as 0.9.0 does; written against 0.51.0.

### Added

- `CloudConfig.dataHostUrl`: an optional origin for data calls when a
  project's data lives in another region. Uploads (HSI, lab sessions, lab
  metadata) and HSI window reads go there; device registration, consent and
  platform calls stay on the main API origin. It reaches the runtime as
  `enterprise.cloud_url`, with trailing slashes trimmed. Leave it null for a
  single-region project: the runtime config is then unchanged.

### Added — HSI sharing across a sync space (runtime 0.47.0)
- **`Synheart.spaceTimeline(from, to, origins, members, maxPoints)`** returns a
  typed `SpaceTimeline`: one `SpaceTimelineSeries` per device in the sync
  space, bucketed by minute, half hour or day (the finest that fits
  `maxPoints`). It reads only the local database, so it is cheap on every
  chart redraw. A bucket with no windows is absent, not zero.
- **`Synheart.setSpaceSharing(enabled)`** (`suspend`) turns sharing with the
  other devices on or off. The runtime doesn't remember it: call it at every
  launch once sync is set up. It throws `SyncNativeException` with the first
  unmet condition (`CONFIGURATION_MISSING`, `DEVICE_REGISTRATION_REQUIRED`, …).
- **`Synheart.spaceSyncNow()`** runs the exchange now instead of at its next
  minute, for foreground and sync pushes.
- **`Synheart.spaceSharingSupported`** says whether this build can share:
  runtime 0.47.0 or later, and the key-agreement callback registered.
- **Key agreement for space sharing.** Every time the SDK sets the crypto
  callbacks it now registers a P-256 ECDH callback with
  `synheart_core_sdk_set_key_agreement_callback` right after them. The
  runtime's `<device_id>.space.agreement` key is created in the Android
  Keystore with `PURPOSE_AGREE_KEY`, and the shared secret is computed there;
  the private key never leaves it. Keystore has key agreement from Android 12
  (API 31): below it the callback is not registered and
  `spaceSharingSupported` is false. Signing with the agreement key is refused.
- `mobileHostAbiSupport` reports `setKeyAgreementCallback`, `spaceTimeline`,
  `spaceSetSharing`, `spaceSyncNow`, `spaceInsights` and
  `spaceTimelineBackfill`.

### Added — insights across a person's devices (runtime 0.49.0)
- **`Synheart.spaceInsights(span, utcOffsetMin, lastDay, experiments, weights, maxFacts)`**
  (`suspend`, on `Dispatchers.IO`) returns a typed `SpaceInsights`: ranked
  facts about a day, week, month or right now, across the devices of the sync
  space, read from the local timeline. Each `SpaceInsightFact` carries the
  runtime's `kind`, `member`, `scope`, `band`, `z`, `direction`, `maturity`,
  `meaning`, `confidence`, `salience`, `evidence` and `detail`; the runtime
  ships no words, so the host words each fact itself. `shouldHedge` is true for
  a `beta` fact or a usual on fewer than seven days. `SpaceInsights.data` keeps
  the answer exactly as the runtime returned it, for a consumer that takes it
  untouched.
- **`Synheart.spaceTimelineBackfill(docs, replace)`** (`suspend`) folds HSI
  documents the host kept into this device's timeline, so comparisons work
  from the first day. At most 1000 documents per call; returns
  `SpaceTimelineBackfillResult(folded, skipped)`.
- **`Synheart.spaceInsightsSupported`** says whether the loaded runtime has
  both calls.
- `spaceInsightsQuery(...)` builds the runtime query and throws
  `IllegalArgumentException` for anything the runtime would refuse (an unknown
  span, a `now` query with a last day or experiments, an offset outside ±840,
  more than 16 experiments, a weight outside 0–2, `maxFacts` outside 1–50).

### Added
- **`Synheart.currentHSIPayload`**: the latest HSI payload exactly as the
  runtime emitted it, decoded once per window and cached, or null before the
  first window.
- **`TypingSessionData`** gains `activeTypingSec`, `keysPerActiveMin`,
  `ikiMedianMs` and `holdMedianMs`, sent as `active_typing_sec`,
  `keys_per_active_min`, `iki_median_ms` and `hold_median_ms`. The runtime
  already reads these from a typing event; without them a mobile host's
  `keyboard.press_per_active_min`, `keyboard.iki_median_ms` and
  `keyboard.hold_median_ms` baselines never receive a window and stay empty.
  Compute them as the engine does from raw keys: active time is the sum of
  inter-key gaps each capped at 2 s; keys per active minute is
  keys × 60 / active seconds; the IKI median is over gaps under 2 s, from 5
  such gaps up; the hold median is over holds of 10 ms to 2 s, from 5 up. All
  optional; unset fields are left out, as before.

### Changed

- **Syni gets the full HSI payload as `hsi.current`.** syni-runtime 0.8.0
  refuses the old `{focus, capacity, arousal}` snapshot there.
  `SyniContextBuilder` takes a new `livePayload` (default
  `Synheart.currentHSIPayload`) and sends it as `current`; a payload with no
  axes is left out.

### Deprecated
- `SyniContextBuilder(liveState = …)` is ignored: a parsed `HSIState` can't
  give back the full payload Syni needs. Pass `livePayload` instead.

## [0.9.0] - 2026-12-18

Requires runtime 0.50.0 or newer; written against 0.51.0. Install it with
`synheart install runtime --version 0.51.0`.

### Fixed

- **Daily scores reach the cloud on runtime 0.50 and later.** From 0.50 the
  runtime no longer puts the sleep, recovery and readiness scores on emitted
  frames; it queues each one for upload as its own daily snapshot, and only
  when the attach call names the day. This SDK could not name it and had no
  recovery or readiness upload at all, so on 0.50+ no daily score left the
  device.
- **The runtime minimum is 0.50.0** (it was 0.45.0). Earlier runtimes upload
  a daily score only on an emitted frame, which this SDK no longer arranges.
  0.49 reports the same ABI as 0.50, so the version decides: it is refused
  at load.
- `Baselines`' local 7-night ring keeps one entry per night, in day order,
  whatever order nights arrive in. Caching a night again (a re-pull after a
  relaunch, a corrected score) replaces its entry instead of counting it
  twice, as the runtime does.

### Added

- `Synheart.attachSleepScore(result, wakeCalendarDate)`: the optional
  `wakeCalendarDate` is the night's local wake date as days since 1970-01-01.
  With it the night is queued for upload as that day's snapshot; without it
  the night is counted in the 7-night median but not uploaded. The return
  stays `Boolean` (`false` without a runtime, with no pipeline, or for a
  result the runtime does not accept). `attachSleepScoreJson` uploads only
  when the JSON carries `wake_calendar_date`.
- `Synheart.attachRecoveryScore(input)` and
  `Synheart.attachReadinessScore(input)` compute the score as the compute
  calls do and queue it for upload as its day's snapshot (the night's
  `wakeCalendarDate` for recovery). Check `attachRecoveryScoreAvailable` /
  `attachReadinessScoreAvailable`; a runtime built without the physiological
  feature set returns null. `attachRecoveryScoreToday` still only feeds
  personalization.
- `ReadinessScoreInput.wakeCalendarDate` names the day a Readiness Score is
  for. Without it the runtime files the score under today, so pass it for any
  other day, such as in a backfill.
- `Synheart.drainDailySnapshots()` returns every daily snapshot built since
  the last call, oldest first, for hosts that keep daily scores in their own
  history (runtime 0.51.0; `drainDailySnapshotsAvailable` says whether the
  runtime has it). Store them by `meta.ids.hsi_id`: a day attached again keeps
  its id.
- `Synheart.localEpochDay(timestampMs, zone)`: the local calendar date as days
  since 1970-01-01, the `wake_calendar_date` encoding. `epochDayFor` counts
  UTC days and is not a wake date.
- `Baselines.cacheSleepScore` takes an optional `wakeCalendarDate` that keys
  the night in the ring. `Baselines.exportRecoveryStateJson()` /
  `loadRecoveryStateJson()` save and restore the ring with each entry's day
  (`recent_sleep_score_ring_days`), so a relaunch replaces a night instead of
  counting it twice; a ring saved without days loads as nights of unknown
  day, the first to go. After `reset()` the exported ring is empty.
- `mobileHostAbiSupport` lists `attachRecoveryScore`, `attachReadinessScore`
  and `drainDailySnapshots`.

### Changed

- After a background attach, call `Synheart.ingestion.flushIfEligible()` so the
  snapshot leaves before the process ends; no session or emitted frame is
  needed.
- `HSIAxes.sleep` is null on runtime 0.50 and later: frames no longer carry
  the Sleep Score. Read it from the compute result or from
  `drainDailySnapshots()`.

## [0.8.1] - 2026-11-17

Requires runtime 0.45.0 or newer (C ABI 4.2), as 0.8.0 does.

### Fixed
- **Health Connect backfill pushes the real resting heart rate.** It pushed the
  mean heart rate asleep as both `cardiac.overnight_hr_bpm` and
  `cardiac.resting_hr_bpm`. Resting HR now comes from Health Connect's
  resting-HR record; the asleep mean is pushed as overnight HR, and stands in
  for resting HR only on a day without a record.

### Changed
- Requires `ai.synheart:synheart-wear` 0.4.5 (was 0.4.1). That release reads
  the resting-HR record, encrypts its session cache and needs `minSdk` 26,
  which this SDK already requires.
- `compileSdk` raised to 36, which synheart-wear 0.4.4 and later need.
- The backfill now reads `android.permission.health.READ_RESTING_HEART_RATE`.
  synheart-wear 0.4.5 declares it in its manifest and requests it with heart
  rate; an app that runs its own Health Connect permission flow must request it
  too. Without it, resting HR falls back to the asleep mean.

## [0.8.0] - 2026-11-05

Requires runtime 0.45.0 or newer (C ABI 4.2), as 0.7.x does; recommends 0.46.0.

### Added

- `Synheart.reattestDeviceAuth()` refreshes the server attestation and keeps
  the same device id, key and sync membership. A refusal throws
  `SynheartNativeException`.
- `Synheart.ensureDeviceAuthRegisteredOrThrow()`: a refusal throws
  `SynheartNativeException` with the server's code instead of returning false.

### Changed

- **Install hints now recommend runtime 0.46.0.** It reports each output no
  finer than the granularity your app's HSM Schema declares: a `band` output
  carries the middle of its band (`0.17`, `0.5` or `0.83`) with the band named
  in `meta.synheart.bands`, and a `directive` output is left out of the frame
  and listed in `state_withheld`. It keeps stored windows, session summaries
  and history only as long as the schema's `retention` allows. No binding
  changes; runtimes from 0.45.0 up still initialise.

### Deprecated

- `reregisterDeviceAuth()` now calls `reattestDeviceAuth()`. The runtime
  refuses to register a device that already has an identity.

### Fixed

- **HSI reaches apps without biosignals consent.** Every completed window was
  dropped before `onHSIUpdate`, `onStateUpdate` and the session buffer unless
  biosignals consent was granted, so an app collecting only behavior or phone
  context never saw its digital axes. A window is now delivered when any
  collection category (biosignals, behavior, phone context) or research is
  granted, in the runtime's effective state or the SDK's snapshot. With
  nothing granted, windows are still dropped.
- A successful registration is no longer reported as a failure: the runtime's
  `{ok, data}` response is now unwrapped.
- `ensureDeviceAuthRegistered()` recognises an already registered device
  (`status: "registered"`) instead of registering it again, which the runtime
  refuses.
- Registration runs off the calling thread.
- **Daily values are no longer dropped when no session is running.**
  `srmPushWearableDaily` and `srmRefreshWearableReference` build the
  pipeline first, so `HealthConnectRuntimeSink` and the SRM module store
  their values too. Health Connect pulls and vendor syncs usually run with no
  session open, and the runtime refused every value with `-1`.

## [0.7.1] - 2026-11-02

Requires runtime 0.45.0 or newer (C ABI 4.2), as 0.7.0 does.

### Fixed

- `Synheart.initialize()` no longer throws when `deviceAuthConfig` is set
  without a capability token. It loads the default capabilities, as it does
  on the other platforms, until the runtime's consent token takes over;
  `allowUnsignedCapabilities` is no longer needed alongside device auth.
- `SynheartAuth.shared` is initialised with the app context before it is
  configured, so it uses Keystore keys and on-disk registration state instead
  of in-memory defaults, and no longer logs the insecure-defaults warning on
  every launch.

## [0.7.0] - 2026-10-30

Requires runtime 0.45.0 or newer (C ABI 4.2), as 0.6.0 does.

### Migrating

- **The sync calls that reach the server are `suspend`.** `syncNow`,
  `syncNowRaw`, `syncCreateSpace`, `syncGeneratePairing`, `syncJoinSpace`,
  `syncRecoverSpace`, `syncLeaveSpace`, `syncListDevices`, `syncRevokeDevice`
  and `syncDeleteSpace` run on `Dispatchers.IO`. They blocked the calling
  thread on network I/O, so a call from the main thread could freeze the app
  into an ANR. Call them from a coroutine. The local calls (`syncStatus`,
  `syncStatusSnapshot`, `checkSyncReadiness`, `syncClearLocalSpace`,
  `setSyncEnabled`) are unchanged.

### Added

- `Synheart.syncPairingStatus(token)`: whether a pairing code from
  `syncGeneratePairing()` was redeemed, as a `SyncPairingStatus` (`state`
  `WAITING` / `JOINED` / `EXPIRED` / `UNKNOWN`, the joined device, `joinedAt`,
  `expiresAt`). Poll it every 2–3 seconds while the code is shown and stop on
  a terminal state or past `expiresAt`; never infer pairing from the device
  list. An unknown token throws `SyncNativeException` (`PAIRING_INVALID`).
- `Synheart.syncStatus()`: the runtime's local sync state as a typed
  `SyncStatus`. `SyncStatus` gains `syncSpaceId`, `pendingCount`,
  `lastSuccessMs`, `srkReady`, `accountOwned` and `hasActiveSpace`; a field
  the runtime did not send is `null`, not zero. For a device count use
  `syncListDevices()`. `getSyncStatus()` fills the same fields.
- `SynheartFeature.SYNSYNC`, the cross-device sync feature, gated on
  cloud-upload consent like the sibling platform SDKs. Hosts activate it with
  `Synheart.activate(SynheartFeature.SYNSYNC)`; `CLOUD` still satisfies
  `checkSyncReadiness` so existing hosts keep working. A `when` over
  `SynheartFeature` needs the new case.

## [0.6.0] - 2026-10-30

Requires runtime 0.45.0 or newer (C ABI 4.2); older runtimes are refused at
load. Install it with `synheart install runtime --version 0.45.0`. The daily
score inputs changed shape with ABI 4.2 and neither shape parses on the other
runtime, so there is no fallback.

### Migrating

- **`ReadinessScoreInput` is the runtime's current shape.** It takes
  `recoveryScore` and `sleepScore` (both required), an optional
  `OvernightAlignment` (`hrSleepBpm`, `hrBaseBpm`, `rmssdSleepMs`,
  `rmssdBaseMs`), `recoveryColdStart`, `sleepColdStart` and
  `baselineMaturity` (`0..1`): the lower of the two confidences in
  `Synheart.dailyBaselineRefs()` (`BaselineRefs.maturity`), or `0` when it
  returns null. `AcuteWorkloadContext`, `FatigueContext`, `HistoryContext`,
  `recoveryConfidence` and `ReadinessScoreInput.fromRecovery` are removed;
  the runtime no longer reads them.
- **`ReadinessScoreResult`** gains `sleepAnchor` and `toJson()`.
  `ReadinessComponents` is `recovery`, `sleep`, `baselineAlignment`,
  `hrAlignment`, `hrvAlignment`. `ReadinessFactor` is the runtime's current
  set (`POOR_SLEEP`, `GOOD_SLEEP`, `HRV_BELOW_BASELINE`, `BASELINE_IMMATURE`,
  `SCORES_ONLY` and the rest). `ReadinessBand` reads the runtime's
  band names (`low`, `reduced`, `normal`, `high`) and `fromWire` now takes the
  score, falling back to the band the score falls in.
- **`SleepScoreInput` gains `tonightMidpointH` and `baselines`.** Pass the
  night's local sleep midpoint (null when the source gives no start and end
  time) and `Synheart.dailySleepBaselines()`; without the baselines the score
  stays in its cold-start mode. Only the two newest `priorsNewestFirst` nights
  are read now, for sleep debt.
- **`RecoveryScoreInput.baselines`**: take them from
  `Synheart.dailyBaselineRefs()` rather than building them from
  `wearableReference()`.

### Added

- `Synheart.dailyBaselineRefs()` and `Synheart.dailySleepBaselines()`: the
  daily scores' personal baselines, read after
  `srmRefreshWearableReference()`. `SleepBaselines`, `DailyRef`,
  `BaselineRefs.fromJson` and `BaselineRefs.maturity`. Both are listed in
  `mobileHostAbiSupport`.
- `DailyMetric.OVERNIGHT_HR_BPM` (`cardiac.overnight_hr_bpm`, the Sleep
  Score's heart-rate baseline), `DailyMetric.ACTIVE_MIN` (`motion.active_min`,
  pushed once the day is over) and `DailyMetric.REST_RMSSD_MS`
  (`cardiac.rest_rmssd_ms`, written by the engine; do not push it).

### Changed

- `HealthConnectRuntimeSink` pushes each night's asleep mean HR as both
  `cardiac.overnight_hr_bpm` and `cardiac.resting_hr_bpm`, so the Sleep Score
  and Recovery and Readiness all have a heart-rate baseline.
  `daysIngested` counts a day when any of its values was accepted; it counted
  only days whose sleep duration or overnight figures were.

## [0.5.0] - 2026-10-27

Requires runtime 0.42.0 or newer (C ABI 4.0); older runtimes are refused at
load, and runtime 0.42 is refused by every earlier SDK. Install it with
`synheart install runtime --version 0.42.1`. Expect one cold start on the
first launch after upgrading: 0.42 cannot read a baseline snapshot from an
earlier runtime, and refuses an earlier session-state snapshot too (the
engine logs code `7003` and starts the stateful heads cold). Neither is an
error to handle.

### Migrating

- **`Synheart.rollDay()` is removed.** The engine closes each local day itself
  at the first input of the next. Attach Strain before local midnight with
  `attachStrainScore()`, or after it with the new `attachClosedDayStrain()`.
- **Baseline snapshots.** `exportRuntimeSRMSnapshot` / `loadRuntimeSRMSnapshot`
  and `longitudinalSnapshotJson` / `loadLongitudinalSnapshot` are replaced by
  one opaque pair, `exportBaselineSnapshot()` / `loadBaselineSnapshot()`. The
  runtime now seals the baselines to its own data directory and restores them
  at startup, so a host that keeps that directory can drop its snapshot code.
- **`srmPushWearableDaily`** takes `provider`, a `DailyMetric` name and the
  local `date` the value belongs to, and returns the runtime's code (`0`,
  `1004`, `5002`, `-1`). The old dimension names (`hrv_rmssd`, `resting_hr`,
  `sleep_need`, …) are refused; each `DailyMetric` keeps the old unit.
  `confidence` and `fidelity` are gone (`vendorSummary` replaces `fidelity`).
- **`srmTriggerWearableRecompute`** is now `srmRefreshWearableReference(asOf)`:
  it rebuilds the reference from the dates before `asOf` (default today).
- **`HealthConnectRuntimeSink`.** `PushDailyCallback` takes `provider`,
  `metric`, `date`, `value` and `vendorSummary` and returns the runtime's
  code, matching `srmPushWearableDaily`. `dimensionsPushed` counts values the
  runtime stored.

### Added

- `DailyMetric`: the twelve daily metric names the runtime accepts.
- `Synheart.setInputCapture()` and `setCallActive()`, level reports that hold
  across sessions; `pushInputsJson()` for the runtime's input envelope;
  `srmSetDayType()`; `forgetBaselines()`; `drainBaselineEventsJson()`,
  `baselineProfileJson()`, `baselineRhythmJson()`,
  `baselineWindowDigestJson()` and `baselineRequirementsJson()`;
  `registerBaselineDirection()` and `beginBaselineRestBlock()`;
  `attachClosedDayStrain()`. All are optional lookups.
- `BehaviorConfig.reportInputCapture` (default on). The SDK reports capture
  running while the behaviour module tracks with consent and an Activity of
  the app is started, so a still window can be certified rest and teach the
  resting heart rate and HRV. Turn it off when the host captures input
  elsewhere and reports it itself.

### Changed

- Every sample push carries its provider and the device's UTC offset at the
  sample's own time, so samples on either side of a daylight-saving change
  land on the right local day. `pushHr` and the accelerometer pushes accept a
  `provider`; events sent through `ingest_batch` carry `utc_offset_min`.
- `device_class` defaults to `"auto"` when the host declares none: an
  undeclared class now files behaviour baselines under `unknown`. Declaring it
  no longer resets other baselines; one snapshot holds every class.
- `input_observable: false` is declared for a host without a behaviour module,
  whose still windows are input-free.

### Fixed

- **Health Connect backfill and wearable vendor events now reach the
  baselines.** Both sent their daily values as a `wearable_daily_values`
  ingest event, which the runtime never handled, so every value was dropped
  without an error. They now push each value with `srm_push_wearable_daily`
  under its provider and local date, then refresh the reference. Vendor
  recovery scores are sent as a `0..1` fraction, Garmin deep and REM sleep
  are sent in minutes, and a calendar-date event (Garmin) no longer fails to
  parse.
- **Device registration works on devices without StrongBox.** `synheart-auth`
  is now 0.1.5 (was 0.1.0), whose hardware key manager falls back to the TEE
  when StrongBox is absent; before, key generation failed and registration
  stopped at its second step. The update also fixes signing after a key
  rotation.
- Registration that fails with `STORAGE_UNAVAILABLE` (a Keystore locked at
  boot) reinstalls the crypto callbacks and re-reads the identity before
  trying again, and registers only if the device is still unregistered, so a
  second `device_id` is never minted over the first.

## [0.4.1] - 2026-10-15

### Fixed

- **Android secure storage restored from a backup no longer fails
  forever.** Backup and device-to-device transfer restore the runtime's
  `synheart_core_secure_store` but never the Keystore master key that sealed
  it, so on the new install every secure read failed
  (`AEADBadTagException`) and device registration and storage master key
  setup kept failing until the app's data was cleared. On that exception
  only, the store is now discarded and recreated empty; every other failure
  (Keystore not ready, user not unlocked, OEM faults) still keeps it and
  retries.
- **The runtime's `.smk-provisioned-<subject>` markers are cleared with it.**
  They live in plain app storage, so a restore brings them back too, and the
  runtime then refuses to mint a replacement storage master key
  (`ERR_SECURE_STORAGE_UNAVAILABLE`). Once the store is gone the keys they
  vouch for are gone, so they are removed and the runtime mints a fresh key.
- Apps should also exclude their data from backup and device transfer
  (`allowBackup="false"` plus `dataExtractionRules`): nothing sealed by
  Keystore keys can be read after a restore.

## [0.4.0] - 2026-10-14

### Changed
- **Research mode forwards raw phone motion by default.**
  `SynheartMode.RESEARCH` and `researchBaseline` now turn on the 50 Hz
  accelerometer forwarder, so the runtime receives measured samples without
  the host opting in. An explicit `BehaviorConfig.emitRawMotionSamples = true`
  still enables it in any mode (`SynheartConfig.resolvedEmitRawMotionSamples`).
- **`PhoneModule`'s collectors no longer emit fabricated data.** Motion, screen
  state, app switches and notifications came from `Random` timers; with no
  real platform source they now emit nothing. `MotionCollector`,
  `ScreenStateTracker`, `AppFocusTracker` and `NotificationTracker` keep their
  flows; see Removed for the derived getters.
- **Install hints now recommend runtime 0.38.0** (`synheart install runtime
  --version 0.38.0`). It is the release these bindings were verified against
  (`RuntimeCompat.WRITTEN_AGAINST`, was 0.31.1) and the first with
  `synheart_core_last_error_json`. Runtimes from 0.20.0 up to 0.38.0 still
  initialise; they log as older than the bindings expect.
- **BREAKING (behavior): `Synheart.initialize` now throws
  `SynheartRuntimeException` (`kind = INCOMPATIBLE`) for an incompatible
  runtime.** An ABI outside 1.0–2.x, a runtime below 0.20.0 that reports no
  ABI, or a library without `synheart_core_build_info` is refused before
  `synheart_core_new` runs. The previous gate threw `IllegalStateException`
  inside a non-fatal catch, so initialisation carried on without HSI.
  Migration: run the command in `exception.installCommand`, or catch the
  exception where you call `initialize`. A missing, wrong-architecture or
  unloadable runtime still does not throw; the reason is on
  `Synheart.runtimeError`.

### Added
- **Every runtime failure explains itself.** `Synheart.lastNativeError`
  returns a `SynheartNativeError` for the most recent runtime call that
  reported an outcome: `code`, `message`, `retryable`, plus `ownerKind`
  (`NativeErrorOwner`), `recoveryKind` (`NativeErrorRecovery`),
  `recoveryCall`, `reason`, `argument`, `hint`, `op`, `errorId` and `report`.
  A call that succeeds clears it. Requires a runtime with ABI 2.0
  (`synheart_core_last_error_json`); on older runtimes it stays null.
- **`SynheartNativeException`**, the base of `SyncNativeException`, so one
  `catch` handles every structured runtime failure. `SyncNativeError` is now a
  typealias of `SynheartNativeError`; existing code compiles unchanged.
- **`CoreRuntimeBridge.lastCreateError`** says why the runtime handle could
  not be created (`CONFIGURATION_INVALID`, `INVALID_ARGUMENT`, …).
- **`Synheart.runtimeError`** says why the runtime is unavailable
  (`NOT_INSTALLED`, `WRONG_ARCHITECTURE`, `LOAD_FAILED`), with the install
  command that fixes it.
- **ABI check.** `RuntimeCompat` reads the runtime's `abi` from `build_info`
  (0.33.0+) and accepts ABI 1.x and 2.x (`REQUIRED_ABI`, `MAX_ABI_MAJOR`).
  ABI 2.0 removed only symbols this SDK never calls.

### Removed
- `MotionCollector.currentMotionLevelValue`, `ScreenStateTracker.isScreenOn`,
  `AppFocusTracker.switchRate` and `NotificationTracker.recentNotificationCount`.
  They summarised the fabricated data and have nothing real to report.
- The unused `synheart_core_set_log_callback` binding, which ABI 2.0 removed.

## [0.3.1] - 2026-10-07

### Added
- **`SynheartInstance.createAsync`** — `create` on `Dispatchers.IO`. The native
  create (store open and migrations, cloud connector, identity restore) blocks
  for 0.5-1.5 s on a mid-range phone, which froze the UI when called from the
  main thread. Additive: `create` is unchanged.

### Fixed
- **`Synheart.initialize` no longer creates the native runtime on the caller's
  thread.** Hosts call it from `viewModelScope.launch` (the main thread), so
  the blocking create froze rendering; it now runs on `Dispatchers.IO`.
- **The wear source polls the health store once per tick instead of twice.**
  It merged `streamHR` and `streamHRV`, which both poll the same
  `readMetrics` snapshot (HRV included), so every 1 s tick ran each Health
  Connect read twice — about ten reads a second. It now uses one stream and
  drops ticks that carry no reading rather than passing empty samples to the
  runtime. With `synheart-wear` 0.4.3 the real-time Health Connect reads behind
  it are also rate-limited to one per 10 s.

## [0.3.0] - 2026-10-02

### Added — per-instance HSI delivery
- **`SynheartInstance` can now receive every HSI window it completes.**
  `setHsiListener`, `clearHsiListener`, `drainHsi` and `isHsiBuffered` are the
  per-instance equivalent of `Synheart.onStateUpdate`, which reaches the
  personal runtime only. A host reading a second instance's output had
  `tick()`'s return value alone — but `startSession` also starts the runtime's
  own 1 s background tick loop on the same pipeline, and a window that loop
  closes first never comes back from `tick()`. The listener subscribes to the
  engine's broadcast, so it sees windows from both paths; a host that also
  reads `tick()` deduplicates. Buffered delivery on runtime ≥ 0.31.1, push
  callback on older runtimes. No new native calls: the bridge was already
  per-handle.

### Added — host notification support
- **`Synheart.runtimeBehaviorEvents`.** Every behavior event in the rich form
  the personal runtime receives it, so a host feeding a second
  `SynheartInstance`, which has no collectors, can forward what it needs with
  `pushBehaviorEvent`. A facade-level flow: one collector outlives the behavior
  module being rebuilt.
- **`HostDeclarations.notificationsObservable`** sends
  `notifications_observable` (runtime ≥ 0.32.0). Absent, the runtime resolves
  it to `true` on Android, so a host without a running notification listener
  must declare `false`. Older runtimes ignore it.

### Added — worn accelerometer streams
- **`pushWristAccel` and `pushWornAccel`** on `Synheart` and `SynheartInstance`
  bind `synheart_core_push_wrist_accel` and `synheart_core_push_worn_accel`:
  a wrist stream the runtime keeps apart from the device's motion, and a
  body-worn stream tagged with its `AccelPlacement` per sample. Samples are in
  g with gravity included. Both degrade to no-ops on a runtime without the
  symbol; `mobileHostAbiSupport` reports them.

### Fixed — notification follow-ups counted as arrivals
- **A notification's later outcome no longer reaches the runtime as a new
  arrival.** The host reports a notification on arrival and again when it is
  opened; the engine counts every notification event as an arrival, so an
  opened notification counted twice, inflating the notification rate,
  Interruption Pressure and the lab `notification_count`. Follow-ups
  (`BehaviorModule.isNotificationFollowUp`) are no longer pushed to the
  runtime; `behaviorEventStream` still carries them.

### Added — keep the Health Connect reader off until it is wanted

- **`WearConfig.autoStartPlatformHealth`** (default `true`, unchanged
  behaviour). With `false`, starting the wear module — biosignals consent with
  a running session — no longer initializes or reads the synheart-wear source
  (Health Connect, and its BLE adapter) until the host calls
  `Synheart.startWearCollection()`. For hosts that push heart rate themselves
  (`pushWearHr` — a watch relay, a BLE strap) and use Health Connect only when
  the user picks it; without it, a host that re-grants a remembered consent at
  launch read Health Connect on every launch. Behind it:
  `WearModule(autoStartOnConsent =)` and `WearModule.requestCollection()`.

### Fixed — `startWearCollection()` during a running session

- It called `start()` unconditionally, which throws once a session has
  started the module. It now starts the module only when it is not running,
  then requests collection.

### Added — mobile host surface of the core-runtime C ABI

- Bindings for `push_context_event`, `push_speed`, `set_accel_placement`,
  `declare_rest_window`, `tick_all`, `flush_pending`, `roll_day`,
  `export_session_state` / `load_session_state`, `config_id`, `last_hsv` and
  `attach_strain_score_json`, each degrading to `null` when the vendored
  runtime lacks the symbol; `mobileHostAbiSupport` reports which ones it has.
  `HostDeclarations`, `BehaviorEventInput` / `TypingSessionData`,
  `ContextEventInput`, `AccelPlacement` and `HSIState` withholding metadata.
  The behavior module tries the rich path first, feeds the context channel,
  reports the foreground app on a 30 s heartbeat, and now has an accelerometer
  behind `emitRawMotionSamples` (50 Hz, m/s² → g). `tick` / `tickAll` /
  `flushPending` deliver into `onStateUpdate`; `pushWearHr` goes through
  `ingest_batch` with a provider so the source registers in provenance.
- `SynheartConfig.emitDiagnostics` publishes per-head evidence terms in
  `meta.synheart.diagnostics` (off by default — debug telemetry that roughly
  doubles every stored window); `SynheartConfig.researchBaseline` selects the
  single-visit baseline profile (`d_min = 1`) without switching the instance
  into `RESEARCH` mode and its lab-session lifecycle.
- Example app: Host tab, tick loop, rest declaration, persisted snapshots,
  daily loop with strain scored before `roll_day`, `dataSync` foreground
  service, typing micro-windows on both channels, and an opt-in simulated
  cardiac source — the only simulated input, tagged `sdk_wear`.


### Added — runtime version gate

- **The SDK now states which runtime its bindings assume and checks it at
  init.** `RuntimeCompat.WRITTEN_AGAINST` (`0.31.1`) and `RuntimeCompat.MINIMUM`
  (`0.20.0`) are compared against `build_info.core_runtime` once the bridge is
  created; the result is logged and exposed as `Synheart.runtimeCompatibility`.
  Below the minimum, `initialize` refuses with an `IllegalStateException`
  naming the fix (`synheart install runtime`); between minimum and
  written-against it warns once. Until now nothing in this package recorded
  the runtime version the hand-written JNA surface was written for, so every
  behavioural change in the runtime's `SDK-CONTRACT-CHANGES.md` was invisible
  to a consumer — the C ABI is additive, so an old vendored `.so` links fine
  and diverges silently.

### Added — research instance fan-in

- **`SynheartInstance` can now be given an app identity and keystroke
  context.** `pushAppForeground`, `pushContextEvent`, `pushContextEventJson`
  and `supportsRichBehaviorEvents` are the per-instance equivalents of the
  `Synheart.*` calls, which reach the personal runtime only. A host running a
  second (research) instance had no way to feed either, so every research
  window resolved to the `Unknown` app category — an all-zero
  interpretation-mask row — and carried `context_label: UK` with no evidence
  behind it, starving CFI / Cognitive Load's digital term, Valence's friction
  index and the behaviour-only Stress path on every research row. No new
  native calls: both route through the existing bridge symbols.

### Fixed — HSI callback lifetime (runtime ≥ 0.31.1)

- **HSI delivery is now buffered (pull-based) when the runtime supports it.**
  The push path hands the runtime a function pointer into a JNA trampoline
  whose lifetime its tokio workers know nothing about; `retiredCallbacks` kept
  that pointer valid for a handle's lifetime, but nothing could once the
  Kotlin side that owned the peer was gone while the native runtime, its
  workers and the HSI listener survived in the process — the next completed
  window was dispatched through a dangling pointer and the process aborted on
  a `tokio-rt-worker` thread. On a runtime ≥ 0.31.1 the bridge now calls
  `synheart_core_init_hsi_buffered` instead of registering a callback and
  drains `synheart_core_drain_hsi` from a daemon thread every
  `CoreRuntimeBridge.hsiDrainIntervalMs` (1 s; ring
  `CoreRuntimeBridge.hsiBufferCapacity`, default 64 — the oldest frame is
  evicted when full). `Synheart.tick` / `tickAll` / `flushPending` drain in
  the same call, so a host that ticks itself sees no added latency; delivery
  stays deduplicated by `hsi_id`. Older runtimes fall back to the push
  callback unchanged. `Synheart.isHsiDeliveryBuffered` and
  `Synheart.droppedHsiFrames` expose the mode and the runtime's eviction
  counter. Same pattern as the buffered logging path.
- **Stream callback teardown uses `synheart_core_clear_stream_callback`**
  when exported (≥ 0.31.1) and drops the peer immediately; older runtimes
  keep the retire-until-`synheart_core_free` path. The stream callback itself
  is still a pushed function pointer — 0.31.1 adds clear-only, no buffered
  mode.

### Fixed — `secure_load` no longer reports a failed read as "no such key"

- The secure-storage callbacks opened `EncryptedSharedPreferences` through a
  `lazy` that memoised a failed first attempt, and `load` returned NULL for
  every failure — Keystore not ready after boot, OEM Keystore faults, a read
  that threw. The runtime reads NULL as "absent", so one such launch minted a
  new storage master key over the existing one and orphaned every sealed
  blob. The store is now reopened on each failure, absence is decided by
  `contains`, an unavailable store is retried with a bounded ~1 s backoff, and
  the cause is logged. The callback still has to return NULL when storage is
  genuinely unavailable — the C signature has no error channel. On runtime
  ≥ 0.31.1 the provisioning marker turns that into
  `ERR_SECURE_STORAGE_UNAVAILABLE` (retryable) rather than a re-mint; older
  runtimes keep the re-mint exposure.

## [0.2.0] - 2026-09-02

### Fixed
- **Every behavior event was silently dropped.** `BehaviorEventStream` backed its
  bus with `MutableSharedFlow()` — replay 0, no extra capacity, i.e. a
  *rendezvous* flow — while every `record*` reaches it through `tryEmit`, whose
  `Boolean` result was discarded. `tryEmit` on a rendezvous flow fails unless a
  subscriber is suspended awaiting a value at that instant, and hosts record from
  synchronous UI callbacks like `dispatchTouchEvent`. So taps, scrolls and
  keystrokes never arrived: `behaviorEventStream` stayed empty, the aggregator
  saw nothing, nothing reached `synheart_core_push_behavior`, and the HSI digital
  modality never appeared. Behavior is the only source that needs no sensor, so
  this made the SDK look inert on any device without a wearable while reporting
  itself healthy. The bus is now buffered with `DROP_OLDEST`, which suits
  interaction telemetry — high-rate, lossy-tolerant, and `SUSPEND` cannot be
  honoured from a synchronous callback anyway.
- **Consent did not survive a restart, so sessions collected nothing.**
  `initialize()` never adopted the runtime's persisted consent into the SDK's own
  `consentModule` mirror; only `consentSubmitForm` did. On every launch after the
  first, the runtime reported all channels granted while `consentModule.current()`
  said none was, and everything gating on the mirror failed closed:
  `moduleManager.startAll()` started each module and `reevaluateAllFeatures()`
  stopped it a millisecond later. A session collected **nothing** while the
  consent UI showed all-granted. The cloud self-heal was dead for the same
  reason — it checks `current().cloudUpload`, which was never true, so no consent
  token was minted and every upload reported a closed gate.
  `syncConsentModuleFromRuntime()` already existed and was correct; it simply was
  not called at init.
- **The wear module fabricated biosignals by default.** `WearModule` fell back to
  `MockWearSourceHandler` whenever a host passed no sources — which on Android is
  always, since the SDK registers no real one. Its `isAvailable` is
  unconditionally `true` and it invents a heart rate and RMSSD every second.
  Those samples are not cosmetic: they reach `wearSampleStream`, where a host
  renders them as measurements, and they flow through
  `WearModuleBiosignalAdapter` into the session engine and the runtime's
  longitudinal baselines (SRM) — so a host that merely granted biosignals consent
  silently corrupted that subject's real reference ranges with fabricated beats,
  on their own device, with nothing on screen indicating the data was invented. A
  module with no source now reports no signal, which is the truth; the generator
  is opt-in via `SynheartConfig.allowSyntheticBiosignals` and logs a warning when
  active.
- **Device registration was impossible on Android.** Two defects compounded.
  `DeviceAuthCallbacks.getAttestation` was a hardcoded `null`, but the runtime's
  FFI contract is a JSON object `{"format":…,"blob":…}` and it treats a NULL
  pointer as a hard `PlatformCrypto("null callback result")` — so registration
  could never pass step 4/7 whatever the configuration. That also made
  `DeviceAuthConfig.allowUnattestedDevRegistration` unreachable: its documented
  behaviour, sending `format:"none"` with an empty blob so the server decides,
  requires the callback to *answer*. A null is not "no material available", it is
  "the callback is broken", and the runtime cannot tell a device that cannot
  attest from a host that never wired this up. Separately, every failure path in
  `DeviceAuthCrypto` was `catch (e: Exception) { null }`, so the runtime could
  only ever report "null callback result" — indistinguishable from an unwired
  callback, which has a completely different fix. The callback now reports no
  material in the shape the contract expects, and the crypto causes are logged.
- **Documentation corrections.** The README's quick-start activated features but
  never granted consent or called `startSession()`, so the first thing a
  developer copied collected nothing, silently — a feature needs all four
  authorities (activation, consent, capability, running session) and the
  README documented none of that. It also claimed a double `initialize()`
  throws (it is a no-op), documented a `CapabilityException` that does not
  exist (it is `CapabilityRequiredError`), showed `SynheartConfig` samples with
  empty `appId`/`subjectId` that `validate()` rejects, referenced an internal
  `Hsv` type by the wrong name, and stated no `minSdk` at all.
- **BREAKING (behavioural): `synheart_core_push_rr` was declared with the wrong
  arity.** The runtime takes a fourth `provider: *const c_char` argument; the
  JNA declaration had three. Every RR push read whatever happened to be in the
  provider register. `Synheart.pushRr` now takes a `provider` (default
  `"default_sensor"`).
- **`synheart_core_push_behavior` passed a `String` where the runtime takes a
  `c_int`.** Behavior events crossing the FFI boundary carried a pointer where
  an event code was expected. The code now comes from `RuntimeBehaviorEvent`.
- **`synheart_core_lab_is_available` is not a runtime symbol** — it is
  `synheart_core_is_lab_available`. `isLabAvailable` always threw
  `UnsatisfiedLinkError` internally.
- **Consent keys were not translated across the FFI boundary.** The runtime
  keys consent in snake_case (`cloud_upload`); the SDK API uses camelCase
  (`cloudUpload`). `grantConsent` / `revokeConsent` / `hasConsent` passed the
  caller's spelling through unchanged, so a grant the SDK recorded never
  reached the runtime's gate. Both spellings are now accepted and translated.
- **`Synheart.hasConsent` never consulted the runtime.** It read only the SDK's
  own snapshot, so it could not see the cloud gate and disagreed with
  `consentEffectiveState`. It now prefers the runtime, falling back to the
  snapshot when no runtime is loaded.
- **`SessionRecord` read `start_utc`, but the runtime emits `started_at_ms`.**
  Every record carried `startUtc == 0`, so orphan-session sweeps — which filter
  on `startUtc > 0` — silently matched nothing. Both spellings are now read,
  and `state` / `endedAtUtc` / `isActive` are parsed.
- **`Synheart.runtimeVersion` returned the whole diagnostics blob** instead of
  the runtime's semantic version.
- **A cleared HSI or stream callback could be collected while a native worker
  was still inside the dispatch path.** `synheart_core_clear_hsi_callback` only
  aborts the listener task without joining it, so releasing the JNA peer at
  clear time is a use-after-free. Retired callbacks are now retained until the
  handle is freed.

### Changed
- **BREAKING: module activation now follows the config.** Declaring
  `wearConfig`, `phoneConfig` or `behaviorConfig` activates that feature;
  omitting one leaves the module inert. `ActivationManager` previously turned
  wear, phone and behavior on unconditionally and ignored the config entirely, so
  a host could not run one collector without the others — and `deviceRole`,
  documented as controlling which modules are enabled, was read by nothing at
  all. This is the rule the sibling platform SDKs have always used.

  **A host that declares none of the three now collects nothing.** Add the module
  configs for the collectors you want. Activation is additionally intersected
  with `DeviceRole.supportedFeatures`, so a watch build cannot activate
  phone-context or behavior collection just because a config object was passed.
- **BREAKING: the SDK no longer ships a built-in API host.** `ApiEndpoints`
  resolves the platform origin from `ApiEndpoints.baseUrlOverride`, the
  `synheart.baseUrl` system property, or `SYNHEART_BASE_URL`, defaulting to
  empty — with none set, no origin is passed to the runtime and the runtime
  applies its own default. `CloudConfig.baseUrl`, `ConsentConfig.consentServiceUrl`
  and `LabIngestConfig.baseUrl` now default to `""` rather than
  `https://api.synheart.ai`. A host baked into the library becomes the
  destination for any build that forgot to name one, including forks and
  self-hosted deployments.
- **The runtime config handed to `synheart_core_new` is now built by
  `buildRuntimeConfigMap`** — a pure, unit-tested function shared by the facade
  and `SynheartInstance`. It adds the `org_id`, `client_id`, `data_dir`,
  `storage`, `ingest`, `device_auth`, `sync` and `privacy` keys the previous
  inline map omitted, and gates `ingest.*` on a non-empty org id and
  `device_auth.enabled` on a `DeviceAuthConfig` — enabling either without its
  prerequisite makes the runtime reject the whole config and return a null
  handle.

### Added
- **Watch sessions: `startWatchSession`, `stopWatchSession`, `getWatchStatus`,
  `watchSessionEvents`, `isWatchSessionActive`, `activeWatchSessionId`**, backed
  by a new `WatchSessionModule`. Runs a session on a paired Wear OS watch over
  the Wearable Data Layer, matching the shared facade.

  This needed `synheart-session` to publish the relay first: the implementation
  existed only inside the cross-platform session plugin's Android module, which
  declares no `maven-publish`, so it was compiled into a plugin AAR that nothing
  could depend on. See that repo's changelog.
- **Watch heart rate reaches the engine.** `WatchSessionModule` forwards the
  companion's samples into `pushWearHr`, so HSI has physiology on a phone that
  has no PPG of its own — without it every canonical axis stays at zero
  confidence however long the watch measures. `Synheart.watchHrSampleCount`
  reports how many arrived, separately from the session's event count: the two
  fail independently, since a companion can relay session events while its
  sensor reads nothing.
- **`Synheart.recordTouchEvent(MotionEvent)`** — the Android counterpart of the
  widget-tree gesture detector the sibling SDKs ship. Android has no equivalent
  hook, so a host forwards its `dispatchTouchEvent`
  and this derives tap and scroll events. Every host previously reimplemented
  the same bookkeeping, including the part that is easy to get wrong: recording
  per `ACTION_MOVE` floods the aggregator, since one drag dispatches dozens.
- **A real biosignal source on Android.** `SynheartWearSourceHandler` bridges
  `synheart-wear` (already a dependency) into `WearModule`, matching the wear
  source handler the sibling SDKs ship. Nothing in this SDK previously registered a
  wear source, so the only one that ever ran was the synthetic generator — and
  with that correctly disabled the wear module had no source at all, leaving
  biosignals reachable only if the host pushed them itself. Attached when the
  config declares `wearConfig`; Health Connect and BLE are enabled by default
  since neither needs vendor credentials.
- **`Synheart.requestWearPermissions()` / `wearPermissionStatus()` /
  `hasWearPermissions`.** Health Connect gates reads behind a runtime prompt, so
  a manifest declaration alone leaves the source polling an empty store forever —
  every sample arrives carrying nothing, which is indistinguishable from a
  paired-but-silent wearable. Keyed by permission name rather than
  `synheart-wear`'s `PermissionType`, which is not on a consumer's compile
  classpath.
- **`WearConfig`, `PhoneConfig` and `BehaviorConfig`**, matching
  the sibling platform SDKs. Declaring one activates that feature. The tuning
  fields (`sampleRateHz`, `motionSensitivity`, `enableGestureTracking`, …) are
  carried for parity and are not consumed by any collector in either SDK yet, so
  a config written against another platform SDK ports across unchanged.
- **`SynheartConfig.runtimeLogEnvFilter`** — a `tracing` filter for the native
  runtime's own logs, applied by `initialize()` before any native work. Without
  it the runtime logs nowhere, so the lines that explain a stalled integration —
  an unattestable device, a closed cloud gate, a failing ingest POST — do not
  exist, and the silence reads as "nothing happened" rather than "you never asked
  to be told".
- **`SynheartConfig.batchIngestOnStop`** — config-level default for the existing
  runtime property.
- **`WearSourceType.HEALTH_CONNECT`.**
- **`SynheartConfig.allowSyntheticBiosignals`** (default `false`) — opt-in for the
  synthetic wear generator. Development only: its samples enter the session engine
  and the runtime's SRM baselines exactly as real readings would, so it must never
  run against a real subject, and any UI showing the values should label them.
- **`HSIState.modalities` and `HSIState.tiers`**, derived from
  `meta.provenance.sources[*].signals` and `meta.synheart.tiers`. The five
  canonical axes are physiology-derived, so on hardware with no wearable they all
  sit at zero confidence while behavior and motion are in fact arriving — a
  consumer reading only the axes reasonably concludes the SDK is broken.
  `modalities` is what distinguishes "nothing was collected" from "signal
  arrived, just not physiological". Physiological tier reports the *worst*
  (highest) tier among contributing sources, since a fused window is only as
  trustworthy as its weakest input.
- **`HSIState.parseError` / `hasParseError`** — a failed parse yields all-null
  axes, previously indistinguishable from "the engine had no basis for any axis".
- **`HSIAxes.hasDigital`** — whether any interaction-derived axis resolved.
- **Full native ABI coverage.** `CoreRuntimeNative` now declares all 163
  `synheart_core_*` symbols the runtime exports (up from 82), each verified
  against the runtime's `extern "C"` signatures for arity, argument width and
  return type.
- **`SynheartInstance`** — a second, fully independent runtime handle with its
  own engine, storage and attested device identity, for running a research
  instance alongside the personal one.
- **Typed baseline snapshots** — `BaselineKind`, `BaselineEnvelope`,
  `HsiAxesBaseline`, `SessionSrmMetricsBaseline`, `LongitudinalWearBaseline`
  and the `Synheart.baselineSnapshots` facade, hydrated from local storage on
  init.
- **Cross-device sync** — `syncNow`, `checkSyncReadiness`, space create / join /
  recover / leave / delete, pairing, device listing and revocation, plus
  `SyncNativeError` / `SyncNativeException` so a failure envelope keeps its
  reason instead of collapsing to a bare null.
- **Realtime event stream** — `startEventStream` / `startVendorSync`,
  `rawRamenEvents` (with the ping-vs-stream `DeliveryHint`), `vendorEvents`,
  and `onDataDeletionUpdate`.
- **GDPR Article 17 surface** — `requestDataDeletion`, `dataDeletionStatus`,
  `listDataDeletions`, `deleteLocalData`, `deleteModuleData`, and the
  `DataDeletionRequest` / `DataDeletionEvent` models.
- **Scores** — `computeSleepScore`, `computeRecoveryScore`,
  `computeReadinessScore` (plus raw-JSON and traced variants),
  `attachSleepScore`, `attachRecoveryScoreToday`, and `wearableReference`.
- **Personalization** — `TaskType`, `FocusKind`, workout events,
  `personalizationContextJson`, and the SRM wearable-daily import path.
- **Cloud ingestion facade** — `Synheart.ingestion` (`SynheartIngestion`),
  `cloudSyncStatus`, HSI history (`listHsiHistory`, `fetchCloudHsiWindows`,
  `clearHsiHistory`), and last-upload bookkeeping.
- **Lab protocol surface** — start / open / close / finalize, metadata, and
  session re-enqueue.
- **Consent** — `ConsentForm`, `ConsentEffectiveState`, `ConsentTypeMeta`
  (`wireKey` / `runtimeKey` / `displayName`), `consentChanges`,
  `requestConsent`, `setConsentUIProvider`, and a `RESEARCH` consent type.
- **Collection control** — per-module `start*Collection` / `stop*Collection`,
  `wearSampleStream`, `behaviorEventStream`, behavior sessions with
  `BehaviorSessionResults`, and notification-listener helpers.
- **Runtime logging** — `initRuntimeLogging`, buffered mode with
  `drainRuntimeLogs`, and `runtimeDiagnostics()` annotated with the symbols the
  loaded library turned out not to export.
- **`SyniContextBuilder`** — projects live HSI plus session history into the
  Syni conditioning payload, skipping the heavy blocks for trivial messages.
- **`doc/INTEGRATION.md`** — the ordered walkthrough from an empty project to a
  device that uploads, adapted from the sibling SDKs to Gradle,
  `BuildConfig`, `jniLibs` and Play Integrity. Includes a symptom-keyed
  troubleshooting table and a pre-bug-report diagnostics checklist.
- **`example/README.md` and `example/SETUP.md`** — what the example
  demonstrates, and how to provision the native runtime and credentials.
- **`Synheart.isRuntimeAvailable`** and a stable `isAvailable` key in
  `runtimeDiagnostics()`. The runtime's own diagnostics shape is not guaranteed
  to carry one, and "did the native library load" is the first question to ask
  when no state arrives.
- **A version-sync guard** (`VersionSyncTest`) over `gradle.properties`,
  `SYNHEART_CORE_VERSION`, the README badge, and every README Maven coordinate.
  The README shipped `0.0.8` against a `0.1.0` build, so the documented
  dependency line was a version behind.
- **Example-app credentials are read from `example/env/synheart.credentials.json`**
  into `BuildConfig`, read at configure time. The key names match the credentials download from
  platform.synheart.ai so it can be dropped in whole. Populated files are
  gitignored; only the template is checked in. A missing file leaves every
  field empty and the SDK local-only, so a fresh clone still builds. Previously
  the example hardcoded `appId = "ai.synheart.example"` and set no `orgId` at
  all, so cloud ingest could never be exercised.
- **The example app packages the native runtime.** `:example` now points
  `jniLibs.srcDirs` at `example/synheart/vendor/runtime/android/jniLibs`
  (overridable via the `synheart.runtime.android.jniLibs` property), mirroring
  the sibling SDKs. AGP reads only `src/main/jniLibs` by default, so the
  vendored `libsynheart_core_runtime.so` was present on disk but absent from
  the APK — every FFI call would have degraded to "native library not loaded".
- **`.gitignore` now covers the vendored native binaries** (`*.so`, `*.dylib`,
  `native/`, `example/synheart/vendor/`), matching the sibling SDKs. The
  vendored tree is ~1.8 GB and was previously untracked but unignored, so a
  `git add .` would have tried to commit it.
- **The example app is now a real Gradle module** (`:example`) that CI
  compiles. It was previously two loose source files nothing referenced, and
  had drifted out of sync with the SDK — `CanonicalExample` read
  `HSIState.hsiVersion` and `.observedAtUtc`, neither of which has ever existed
  in any platform SDK. It is not published.
- **`SYNHEART_CORE_VERSION`**, `BoundedBuffer`, `HsiDeliveryDeduper`,
  `MotionStateSnapshot`, `WearModuleStatus`, `HsiAxes`, and `SyncResult` /
  `SyncStatus`.

### Known gaps
- **`minSdk 24` is not achievable by consumers.** `:synheart-core` declares
  `minSdk 24`, but it depends on `ai.synheart:syni:0.0.3`, whose manifest
  declares `minSdkVersion 26`. A library module never runs the full manifest
  merge, so this was invisible here; a consumer **app** at 24 fails with
  `uses-sdk:minSdkVersion 24 cannot be smaller than version 26 declared in
  library [ai.synheart:syni:0.0.3]`. The example app is pinned to 26 to build.
  Either raise the SDK's `minSdk` to 26, or make the Syni dependency optional
  so a host that does not use it can stay at 24.
- **Watch-initiated start does not reach the phone.** The phone drives the
  watch (`startWatchSession` / `stopWatchSession`) and receives its heart rate,
  but a session begun on the watch itself raises no phone-side event, so the
  two sides can disagree about whether a session is running.

### Distribution
- Maven Central: `ai.synheart:synheart-core:0.2.0`

## [0.1.0] - 2026-06-29

### Added
- **Cloud consent token binding** — `Synheart.ensureCloudConsentReady()`,
  `Synheart.subjectId`, and `consentTokenSubjectStale()`. Mints/refreshes a
  consent token scoped to the current subject (configure-cloud on init,
  mint-on-grant, init self-heal) so uploads are attributed to that subject.

### Removed
- **BREAKING:** deprecated `PhoneContextConsent.motion` / `.screenState` and
  `BehaviorConsent.enabled` aliases — use `deviceMotion` / `systemState` /
  the individual behavior channels.

### Distribution
- Maven Central: `ai.synheart:synheart-core:0.1.0`

## [0.0.8] - 2026-06-17

### Added
- **`HSIAxes.stress`** — typed accessor for the engine's multimodal stress
  reading (engine v0.10.0; HSI 1.3 `axes.affective[].stress`). Hosts get a named
  field instead of digging through `rawJson`. Resolves to `null` on the legacy
  1.2 path that never carried it. Parity with the Dart/Swift bindings.
- **`EdgeIngest`** — canonical phone-side consumer of the Synheart edge wire
  contract (watch → phone).
  Pure-JVM (no Android / Play Services dependency), unit-tests under plain JUnit.
  Parses `hr_sample` / `bio_sample` / `hsi_artifact` / session events and, for
  artifacts, dedupes by `artifact_id`, verifies `payload_hash_sha256` ==
  sha256(`payload_json`), validates the inner `hsi_version` against the supported
  set, and produces the `artifact_ack` body. Public surface:
  - Sealed `EdgeEvent` family (`HrEvent | BioEvent | ArtifactEvent |
    SessionEventWrap`) plus the typed payloads (`HrSample`, `BioSample`,
    `HsiArtifact`, `Accel`).
  - Reactive `events: SharedFlow<EdgeEvent>` hot stream, emitting in lock-step
    with the `Listener` callbacks (parity with the Swift `events` publisher and
    Dart `Stream<EdgeEvent>`).
  - `Listener` callbacks, including the Kotlin-only observability hooks
    `onUnsupportedHsiVersion(...)` / `onHashMismatch(...)` and the poison-pill /
    dead-letter hook `onPoisonPill(artifactId, expected, actual, attempts)`.
  - ACK helpers `drainPendingAcks()` / `buildAckBody(...)` / `drainAckBody()`.
  - Delivery hardening (the watch outbox is delete-on-ACK):
    - **Duplicate re-ack** — a duplicate `artifact_id` is not re-surfaced but is
      re-queued for ACK, so a lost ACK no longer makes the watch resend forever.
    - **Bounded dedupe set** — the seen-artifact set is a bounded LRU
      (`SEEN_LRU_CAPACITY`), keeping memory flat over a long-lived process.
    - **Poison-pill dead-letter** — an artifact that fails hash verification
      `POISON_PILL_THRESHOLD` (3) times for the same id is dead-lettered (reported
      via `onPoisonPill` and ack-to-discarded) so a deterministically-corrupt
      artifact stops blocking the outbox.
- **`EdgeIngestService`** — opt-in `WearableListenerService` adapter that decodes
  the Wear Data Layer `path`/`type` into `EdgeIngest` and sends the
  `artifact_ack` back via `MessageClient`. Not wired in by default; hosts opt in
  via manifest + `EdgeIngestService.bindings`.

### Changed
- The Wear Data Layer dependencies (`play-services-wearable`,
  `kotlinx-coroutines-play-services`) are now `compileOnly` instead of
  `implementation`, so consumers no longer inherit them transitively. The pure
  `EdgeIngest` core needs neither; hosts using the opt-in `EdgeIngestService`
  adapter must add `play-services-wearable` to their own build. No runtime
  behavior change.

## [0.0.7] - 2026-06-07

### Added
- `Synheart.requestStudyDataDeletion(dryRun)`: request erasure of the data the
  participant contributed to their study for this app — the deletion the consent
  copy promises alongside withdrawal. No identifiers are passed; the participant
  and app come from the device's signed credential. `dryRun` returns an inventory
  preview without deleting; a real request is accepted asynchronously and carries
  a `request_id`. Idempotent.

### Build
- Migrated the Dokka Gradle plugin from the deprecated **V1** to **V2**
  (`org.jetbrains.dokka` `2.0.0`, `pluginMode=V2EnabledWithHelpers`). Dokka V2's
  newer Kotlin analysis reads the binary `ai.synheart:syni:0.0.3` metadata that
  crashed AGP's `javaDocReleaseGeneration` under Dokka V1.
- Removed the empty-javadoc-jar workaround. The published `*-javadoc.jar` is now
  generated by Dokka (`dokkaGeneratePublicationJavadoc`, javadoc format) and
  ships real API documentation again.

## [0.0.6] - 2026-06-07

### Added
- Research-study enrolment API: `Synheart.enrolResearchStudy(accessCode, studyCode)`,
  `Synheart.validateResearchStudyCodes(accessCode, studyCode)`, and
  `Synheart.withdrawResearchStudy()`. Enrolment rides the device's signed cloud
  credential — no tokens are handled by the caller. Withdrawal is idempotent.

## [0.0.5] - 2026-05-25

### Added — cross-SDK API parity
- **`Synheart.recordMetrics(events: List<MetricEvent>)`** — batch wrapper over `recordMetric` for hosts that capture bursts of metrics.
- **`Synheart.setAmbientCapture(enabled: Boolean)` / `Synheart.getAmbientCapture()`** — surface for the runtime's ambient-capture mode (forwards every closed HSI window to the host's HSI callback regardless of session state). New JNA bindings to `synheart_core_set_ambient_capture` / `synheart_core_get_ambient_capture`, surfaced through `CoreRuntimeBridge`.

### Fixed
- `Baselines.isReady` (renamed from `isStable`) now also checks runtime READY status.
- `Synheart.dispose()` now clears the native HSI callback before nulling
  modules, eliminating a race where an in-flight callback could
  null-deref `sessionModule` / `consentModule` mid-teardown.
- `Synheart.initialize()` and `dispose()` are now serialized via a
  coroutine `Mutex`, preventing double-init and interleaved-teardown
  races when called from multiple threads.
- `ConsentTokenStorage` no longer crashes the host on devices with a
  broken Android Keystore (rooted, AOSP variants, Keystore lockout).
  Persistence is disabled with a logged warning; the host must re-grant
  consent each process start.
- Build now defaults `VERSION_NAME` to `0.0.5` when not passed via
  `-PVERSION_NAME`, matching `gradle.properties`.

### Docs
- `Synheart.recordMetric`, `listLocalSessions`, `hasConsent`,
  `grantConsent`, `revokeConsent` — expanded KDoc with accepted
  `consentType` values, throw conditions, and behavior notes.

## [0.0.4] - 2026-05-07

Initial open-source release of the Synheart Core SDK for Android.

The SDK is a thin FFI shell over the native runtime — storage,
crypto, sync, consent, the artifact pipeline, the cloud connector,
and SRM live in the runtime, and this package exposes them through
a Kotlin surface.

### Public surface
- `Synheart` facade with coroutine-friendly initialize / activate /
  deactivate lifecycle.
- `SynheartConfig` (single source of truth for app metadata, modules,
  cloud, consent, capabilities, device auth).
- `CoreRuntimeBridge` — JNA bridge to `libsynheart_core_runtime`,
  serialized via a single-thread dispatcher.
- New public APIs: `SynheartPriority` (multi-source priority
  resolution) and `SynheartResilience` (HRV-CV resilience). Both
  fall back to a pure-Kotlin in-memory path when the native library
  is not loaded.
- HSI state updates delivered via the runtime callback mechanism.
- Lab protocol API routed through `CoreRuntimeBridge`.

### Breaking
- `CloudConfig.tenantId` removed — dead field. The cloud resolves
  `(org_id, tenant_id, project_id)` from `app_id` server-side.
- `CloudConfig.hmacSecret` removed — dead field. Request signing is
  performed by the runtime's hardware-backed ECDSA key, not HMAC.
- `require(hmacSecret != null || authProvider != null)` precondition
  removed alongside `hmacSecret`. `authProvider` is now optional.
- `InvalidTenantError` removed — never raised on the SDK→ingest path.
- `Synheart.cancelAccountDeletion()` is now `suspend` and returns
  `DeletionRequestResult` instead of `Boolean`, mirroring
  `requestAccountDeletion()` and the Dart/Swift counterparts.

### Distribution
- Maven Central: `ai.synheart:synheart-core:0.0.4`

[0.5.0]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.5.0
[0.4.1]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.4.1
[0.4.0]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.4.0
[0.3.1]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.3.1
[0.3.0]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.3.0
[0.2.0]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.2.0
[0.1.0]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.1.0
[0.0.8]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.0.8
[0.0.7]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.0.7
[0.0.6]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.0.6
[0.0.5]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.0.5
[0.0.4]: https://github.com/synheart-ai/synheart-core-kotlin/releases/tag/v0.0.4
