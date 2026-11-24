# Meta glasses camera in the SIGHT app

**Status, 2026-11-24:** implemented in the phone app and verified **only with Meta's official Mock Device Kit on Android emulators**. No physical Ray-Ban Meta glasses and no physical phone have been used. Nothing in this document means "works on glasses" until the hardware checklist below has been completed and recorded.

SIGHT can now use the camera on Ray-Ban Meta glasses as an optional camera source. When the glasses are connected and delivering frames, their images feed the same MediaPipe detector, OCR reader and `SightEngine` as the phone camera. If anything goes wrong, SIGHT says why and switches back to the phone camera. Road alerts stay off, and SIGHT still does not decide whether a crossing or path is safe.

## Integration decisions

| Question | Decision | Tradeoff |
|---|---|---|
| Kotlin | Upgraded the whole build from 2.1.20 to **2.2.21**, the version the isolated adapter already used for DAT 1.0.1's Kotlin metadata. `kotlinOptions` was replaced with `compilerOptions`. | Six new compiler warnings (nullability and deprecation); no behaviour changes. All existing tests pass. |
| Minimum Android version | The app keeps **minSdk 26**. Glasses support is **gated at runtime to API 31+** (`GlassesSupport`, explicit `SDK_INT >= 31` checks). The manifest uses `tools:overrideLibrary` for `org.sight.meta` and the DAT AARs. DAT's exported registration service is disabled below API 31 through `@bool/glasses_supported`. | Raising minSdk to 31 would be simpler and would remove the override, but it would drop every Android 8–11 phone, including the API 30 configuration the project already tests. With the runtime gate, Android 8–11 users keep the full phone app, and lint's `NewApi` check enforces the gate (0 errors). The cost is that the override disables the compile-time minSdk guard for those libraries, so new glasses code must stay behind `SDK_INT >= 31`. |
| Dependencies | `:meta` (`integrations/meta/adapter`) is included in the main build with its own build directory (`build/meta-adapter`). The app adds `mwdat-core` and `mwdat-camera` 1.0.1. Coroutines resolve to 1.11.0. | The isolated build in `integrations/meta` still works independently. The debug APK grew from 236.3 MB to 264.6 MB because of DAT's native libraries. |
| Mock Device Kit | `mwdat-mockdevice` is an **`androidTestImplementation`** dependency only. `releaseRuntimeClasspath` contains `mwdat-core` and `mwdat-camera` but not `mwdat-mockdevice`. The `simulated` flag can only be set by debug instrumentation (`BuildConfig.DEBUG && GlassesSupport.simulatedForTest`). | Simulated glasses can never be a runtime fallback. |
| Meta credentials | Gradle properties `sightMetaApplicationId`, `sightMetaClientToken`, `sightMetaCallbackScheme` and `sightMetaCallbackHost`, or the `SIGHT_META_*` environment variables. They default to the documented Developer Mode `"0"` placeholders and `sightglasses://meta-callback`. | Real values go in `~/.gradle/gradle.properties`, `-P` flags or CI secrets, never in git. |

### What the SDK binaries showed

The official GitHub guides returned HTTP 503 on 2026-11-24, so these points come from the pinned, checksum-verified DAT 1.0.1 AARs:

- `DatConfiguration` reads `com.meta.wearable.mwdat.APPLICATION_ID` and `com.meta.wearable.mwdat.CLIENT_TOKEN` from the manifest. If either is missing or unreadable, it uses `"0"`.
- `Wearables.startRegistration(activity)` hands off to the Meta AI app (`com.facebook.stella`).
- The Meta AI app returns registration through DAT's exported `ACDCRegistrationService`. A flow that Meta AI starts arrives as an Activity intent with `com.meta.wearable.dat.extra.MWA_INITIATED_DAT_*` extras, which `Wearables.handleIntent` consumes.
- The callback URI intent filter is SIGHT's own deep link for that case. Register the same URI in Wearables Developer Center, and check it against Meta's current registration guide.

## How it works

```
Phone camera (CameraX) ──┐
                         ├─► same MediaPipe detector + OCR ─► SightController ─► SightEngine ─► speech
Glasses (DAT 1.0.1) ─────┘        (one source at a time; CameraSourcePolicy chooses)
```

- `CameraSourcePolicy` is plain Kotlin with 16 JVM tests. It picks phone or glasses and produces a spoken message for every change.
- `GlassesCameraSource` wraps `MetaDatCameraAdapter`. Each I420 packet is converted with `FramePixels.i420`, passed through the shared detector, and admitted to the controller with `Evidence` source `meta-dat-glasses/N` (or `meta-dat-mock/N` under test). The time basis is `RECEIPT`, because the glasses clock is not synchronized with the phone's.
- When SIGHT switches source, it increments `cameraGeneration` and resets the engine's input, so tracks and answers from the old camera cannot carry over to the new one.
- **Physical geometry is provisional.** The non-simulated calibration is `rotation 0, not mirrored`, labelled `provisional-unvalidated-…`. It can be changed with `-PsightMetaGlassesRotation=0|90|180|270` and `-PsightMetaGlassesMirrored=true|false` after the chart test. Until then SIGHT says: "Left and right for the glasses view are not yet calibrated."

### Spoken status (the person may not be able to see the screen)

| Situation | What SIGHT says, then does |
|---|---|
| Camera starts with glasses preferred | "Connecting to glasses camera." |
| First glasses frame | "Glasses camera connected. Descriptions now use the glasses view." plus the calibration warning |
| Glasses power off or leave range (`SESSION_ENDED_BY_DEVICE`, `DEVICE_DISCONNECTED`, link lost) | "Glasses disconnected. Switched to phone camera. Say use glasses to try again." |
| No frame for 4 s while waiting (source) | "Glasses camera stopped sending images. …" |
| No packet for 20 s (watchdog backstop) | "Glasses camera stopped responding. …" |
| No first frame within 15 s | "Glasses camera did not start. …" |
| Glasses taken off or folded (session paused) | "Glasses camera paused, for example because the glasses were taken off or folded. …" |
| Not registered, or no glasses camera permission | Says the reason and "Open Settings, then Connect glasses." |
| Registration or permission revoked while streaming | "SIGHT is no longer registered with Meta AI." / "Glasses camera permission was turned off." |
| Thermal, battery or firmware errors | "The glasses are too hot…", "The glasses battery is too low…", "The glasses software needs an update in the Meta AI app." |
| Android 11 or older, or nearby-devices permission missing | Reason, then "Using phone camera." |

There is no hidden retry loop: after a fallback, the person says "use glasses" or turns the Settings switch back on. Voice commands: **"use glasses"**, **"use phone camera"**, **"which camera"**.

### Controls (Settings → Meta glasses)

- **Use glasses camera when connected:** saved preference.
- **Connect glasses:** asks for the Android `BLUETOOTH_CONNECT` (nearby devices) permission, then calls `Wearables.startRegistration` if SIGHT isn't registered yet, then requests the glasses camera permission through `Wearables.RequestPermissionContract()`. A denial is spoken and never treated as success.
- **Check glasses status:** speaks the registration state, how many glasses are seen, and the camera permission.
- **Remove glasses registration:** calls `Wearables.startUnregistration`.

## Verification evidence: simulated only

All of this ran on Android **emulators** with the official **Mock Device Kit 1.0.1**. None of it is physical-glasses or physical-phone evidence.

| Check | Result |
|---|---|
| JVM tests (core 67, perception 12, app 75 including 16 policy tests, Meta adapter 8) | **162/162 passed** |
| Lint | 0 errors, 20 warnings |
| App instrumentation, API 35 AOSP ATD x86_64 (17 existing + 6 glasses app-path) | **OK (23 tests)**, 437.8 s. [Raw](../evaluation/results/meta-glasses-app/api35-instrumentation-suite.txt), [device](../evaluation/results/meta-glasses-app/api35-device.json) |
| App instrumentation, API 30 AOSP ATD x86 | **OK (23 tests)**, 45.2 s. The 6 glasses tests are skipped by their API 31 assumption. [Raw](../evaluation/results/meta-glasses-app/api30-instrumentation-suite.txt) |
| DAT registration service on API 30 | Disabled (`query-services` returns none) |
| Isolated `integrations/meta` build | Unit tests and APKs still build |

`MetaGlassesAppPathTest` drives `MainActivity` → `SightController` → `GlassesCameraSource` → shared detector → `SightEngine`, using the official MDK `mock-coco-person-hevc.mp4` file feed. In the recorded run, the app path detected a **person at 0.816** from source `meta-dat-mock/1`. It used `efficientdet_lite0_int8` on 480×640 frames, with 721 ms detection and 93 ms conversion on the emulator. After `powerOff()` it said "Glasses disconnected. Switched to phone camera. Say use glasses to try again." and phone frames resumed from `phone-camera/4`. [Proof JSON](../evaluation/results/meta-glasses-app/api35-meta-app-path-proof.json). The other tests cover:
- missing registration;
- denied glasses camera permission;
- no paired glasses;
- missing nearby-devices permission;
- the "use phone camera" voice command.

Each one checks the spoken reason and that phone frames resume.

Problems found and fixed along the way:
- **The first app-path run reported a false stall** while the detailed model loaded. Stall detection now counts only time spent waiting for frames.
- **Two existing camera tests had failed in this workspace.** One cause was an emulator left at font scale 2.0, which squeezed the preview surface to nothing. The other was `CameraFlowTest` waiting for Compose to go idle during live recomposition. Both are fixed in the test harness.

Emulator timings are integration timings, not phone or glasses performance.

## Real hardware: step by step

This is the remaining acceptance work from [the readiness record](meta-readiness.md), applied to the app. Do the phone checks first.

### Part A: the phone app on a real phone (not yet done)

1. Turn on Developer options and USB debugging on the phone and connect it. `adb devices -l` must list it.
2. Run `./scripts/build.ps1`, then `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
3. With TalkBack on, check each of these and record pass or fail plus notes:
   - **Read text:** Assist → Start camera → Read text, pointed at a printed page. SIGHT should speak the words.
   - **Find an object:** type `chair` or `bottle` in Find an object, then Find. Listen for the verified-find announcement and its left, center or right.
   - **Walking route:** say or type "enable route services", then "take me to <a nearby place>". Choose a numbered result and grant location. Listen for route progress. (Directions only; this is not crossing-safety guidance.)
   - **Voice command:** press Volume Up, say "what is ahead", and listen for an answer. Then press Volume Down, and assistance should stop.
4. Export diagnostics (Developer → Export diagnostic JSON) and save it under `evaluation/results/physical-phone/`.

### Part B: register SIGHT with Meta (Wearables Developer Center)

1. Sign in to the Meta Wearables Developer Center ([toolkit overview](https://developers.meta.com/wearables/device-access-toolkit/)) and create an app for SIGHT.
2. Add the Android package `org.sight.app` and the callback URI. The default is `sightglasses://meta-callback`; to change it, pass `-PsightMetaCallbackScheme` and `-PsightMetaCallbackHost` at build time.
3. Request **camera** access only. Microphone, speech and display aren't used.
4. Put the issued application ID and client token **outside git**, for example in `%USERPROFILE%\.gradle\gradle.properties`:
   ```properties
   sightMetaApplicationId=<your id>
   sightMetaClientToken=<your token>
   ```
   Then rebuild. Settings stops showing the "Developer Mode build" note once both values are something other than `0`.
5. For a quick first test, skip steps 1–4 and use **Developer Mode**: the build already uses the `0` placeholders.

### Part C: glasses Developer Mode and pairing

1. Install the **Meta AI** app on the phone, sign in, and pair the Ray-Ban Meta glasses through it. Update the glasses firmware if Meta AI asks.
2. In Meta AI, open the glasses' settings and turn on **Developer Mode** for the Wearables Device Access Toolkit. The exact menu path is in the Developer Center guide, which was not reachable from this workspace.
3. Keep Meta AI installed and signed in; SIGHT registers through it.

### Part D: connect SIGHT

1. Open SIGHT → Settings → Meta glasses → **Connect glasses**.
2. Allow **Nearby devices**. Meta AI opens; approve SIGHT. Return to SIGHT, which should say "SIGHT is registered with Meta AI."
3. Allow the **glasses camera** permission. SIGHT should say "Glasses camera permission granted."
4. Turn on **Use glasses camera when connected**, go to Assist, and press **Start camera**. Expect "Connecting to glasses camera.", then "Glasses camera connected…".
5. If something fails, run `adb logcat -s SightGlasses DAT:*` and keep the log. Every source state is logged with its DAT error code.

### Part E: hardware test checklist (record every result)

Record each result with date, phone model and Android version, glasses model and firmware, and a SIGHT commit, in `evaluation/results/physical-glasses/`. Keep these results separate from the simulated evidence above.

| # | Test | Pass when |
|---|---|---|
| 1 | Registration and permission | All spoken messages in Part D are heard. Denying either permission is spoken, and the phone camera is used. |
| 2 | First frame | "Glasses camera connected" within 15 s. Developer shows `Camera source: glasses` and frame numbers increasing. |
| 3 | **Colour and orientation chart** | Point the glasses at a printed chart with coloured quadrants and LEFT/RIGHT/TOP labels. An object on the wearer's left must be reported "left". If not, rebuild with the right `sightMetaGlassesRotation`/`sightMetaGlassesMirrored`, record the calibration, and only then remove the uncalibrated warning in code. |
| 4 | Detection | "What is ahead" and "find a chair" give the same kind of answers as the phone camera for the same scene. |
| 5 | Read text | Read text works on a printed page seen through the glasses. Note the distance and lighting. |
| 6 | Power off | Turning the glasses off is followed by "Glasses disconnected. Switched to phone camera." within a few seconds, and phone descriptions continue. |
| 7 | Take off / fold | Taking the glasses off or folding them gives the paused message and a phone fallback. |
| 8 | Out of range | Walk the phone away from the glasses. You hear a disconnect or stall message, never silence. |
| 9 | Revoke permission | Turning off SIGHT's glasses camera permission in Meta AI is spoken as "Glasses camera permission was turned off." |
| 10 | Voice switching | "Use phone camera", "use glasses" and "which camera" all work while the camera runs. |
| 11 | Background | Sending SIGHT to the background stops the glasses session (the camera indicator on the glasses turns off). |
| 12 | Endurance | 20 minutes of continuous use. Note glasses temperature and battery, phone battery, and any stall or thermal messages. |
| 13 | Latency | From the Developer panel, record conversion and detection times. The capture-to-receipt delay is unknown until clock alignment has been measured. |

Only after these pass on real hardware should any document say SIGHT works with the glasses, and then only for the model, firmware and phone tested. Glasses microphone, speaker routing, speech and display remain out of scope.
