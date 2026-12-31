# Brown Dust 2 L2D Viewer — Android shell

This module wraps the existing Vue/Vite viewer in an Android `WebView`. The Spine/Live2D rendering engine and the existing responsive viewer remain in the web layer; Android supplies file picking, Android Downloads integration for exported blobs, system back handling, and immersive viewer mode.

## Asset policy: source only

The repository's `public_final/` tree contains the large animation/model package. It is deliberately **not checked out, copied into the APK, or downloaded by the Android build**. GitHub Actions uses sparse checkout for only `android/`, `components/`, `src/`, `.github/`, and root source/config files. Model files are requested lazily from the pinned upstream `public_final/` URL when the user opens an item.

The APK therefore needs an internet connection to load the catalogue's animation assets. This keeps the app and CI checkout much smaller, but it is not an offline asset bundle.

## Build locally

From the repository root, with Node.js 20+ and JDK 17 / Android SDK installed:

```sh
npm install
VITE_BASE_PATH=./ \
VITE_ASSET_BASE_URL=https://raw.githubusercontent.com/mirasaveher/BrownDust2-L2D-Viewer/88e617473f41d9134fbb449f6ae538d6d297038e/public_final/ \
npm run build

mkdir -p android/app/src/main/assets/www
cp -R dist/. android/app/src/main/assets/www/
cd android
gradle --no-daemon :app:assembleDebug
```

The debug APK is created at:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

The pinned asset URL is intentional: it makes source builds reproducible against the repository revision used when this Android port was prepared. Update the SHA in the build workflow when deliberately moving to a newer upstream asset revision.

## GitHub Actions

Push the patch to a branch named `android-app`. That push automatically starts the **Android APK** workflow, which publishes `app-debug.apk` as a GitHub Actions artifact. Further relevant source changes pushed to `android-app` trigger new builds.

## Android behaviour

- Android system Back navigates the viewer's web history before exiting the activity.
- Import uses the Android document picker; multiple Spine files can be selected together.
- Blob exports (PNG/GIF/WebM/ZIP) stream in chunks into Android's Downloads collection on Android 10+, avoiding a large base64 allocation in JavaScript.
- The mobile viewer's fullscreen state hides system bars and restores them when exiting.
- External HTTP(S) links open outside the app; the local WebView page remains the only page with the Android JavaScript bridge.

This is a source starter, not a signed release. Release signing keys are intentionally not included.
