# Vision Events Toolset (Android App)

Offline-first Android wrapper around [`index.html`](./index.html) built with [Capacitor](https://capacitorjs.com/).

- **App Name:** Vision Events Toolset
- **Package ID:** `com.visioneventsglasgow.toolset`
- **Orientation:** Portrait, responsive mobile layout with Android safe-area & keyboard inset handling
- **Offline-First:** Bundles `index.html` directly inside the APK with zero external network dependencies

## Native Android Features

All HTML, CSS, JavaScript math, Epson/Panasonic lens tables, fixture weights, and Vision Events branding in `index.html` remain completely untouched. Native Android integration is handled inside `native/android/MainActivity.java`:

- **`window.print()` → Android `PrintManager` (Save as PDF):** Triggering the Rigging Load Report print dialog opens Android's native Print / Save as PDF UI (defaulting to A4 color) with the existing `@media print` stylesheet.
- **`.obj` & `.png` Exports → Android `Downloads` Folder:** Intercepts both `blob:` (3D `.obj` LED screen exports, even with synchronous `URL.revokeObjectURL`) and `data:` (high-resolution `.png` test pattern exports) and writes them cleanly to the public `Downloads` folder via `MediaStore.Downloads` on Android 10+ (zero runtime storage permissions required) with a legacy fallback on Android 7–9.
- **Hardware / Gesture Back Button:** Pressing Back while viewing the Rigging Load Report cleanly returns to the calculator instead of exiting the app.

## Automatic APK Builds (GitHub Actions)

Pushing to GitHub automatically runs `.github/workflows/build-apk.yml` and produces an installable `.apk` artifact under **Actions → Build Android APK → Artifacts → `Vision-Events-Toolset-APK`**.

### Optional Release Keystore Signing

Out of the box, the workflow builds a debug-signed APK (`Vision-Events-Toolset.apk`) that installs directly on Android devices. To sign release builds (`Vision-Events-Toolset-release.apk`) with your own persistent keystore, add these repository secrets in GitHub (**Settings → Secrets and variables → Actions**):

- `ANDROID_KEYSTORE_BASE64` — Base64-encoded `.jks` / `.keystore` file
- `ANDROID_KEYSTORE_PASSWORD` — Keystore password
- `ANDROID_KEY_ALIAS` — Key alias
- `ANDROID_KEY_PASSWORD` — Key password

## Building Locally (Optional)

Requires Node.js 20+, JDK 21, and Android SDK (API 35):

```bash
npm install
npm run android:setup
cd android
./gradlew assembleDebug
```

After editing `index.html`, re-sync into Android with:

```bash
npm run android:sync
```
