# Embedded Element Call

The Android asset task builds Element Call v0.30.2 at commit `5e2d40a049bddac1533fe11dfc927c3b1443e65c` with the adjacent source patch. The wrapper uses Git, Node.js 24 and pnpm with the upstream frozen lockfile. Gradle reuses the generated assets while its inputs are current.

For an offline Android build, prepare the assets once on the build host and pass their parent directory to Gradle.

```sh
node tools/element-call-viewport/build.mjs /path/to/widget-work /path/to/widget-assets
./gradlew :app:assembleGplayRelease -PelementCallViewportAssets=/path/to/widget-assets
```

Rebuild offline assets after a widget update. The recipe writes `.viewport-version` beside the `element-call` directory. Gradle rejects missing or outdated markers against the embedded version in the Android catalog. Retain the marker when copying the generated output. It is a version check, not an integrity signature.

The embedded build delegates Matrix encryption to the Android host. Keep the upstream `callIntent` option and use `applicationData` only for the optional avatar capability. The patch also pins compatible dependency fixes in the pnpm lockfile.

The embedded entry is `element-call/index.html`. The avatar channel activates for a verified assistant device, and measures its camera tile in grid and spotlight layouts. The Android assistant dot uses the native MatrixRTC renderer. Custom widget URLs retain their own implementation.

In the patched widget checkout, run the focused Vitest suites for MediaView, GridTile and SpotlightTile. The browser layout check runs with `node scripts/test-avatar-viewport.mjs`; `CHROME_BIN` may point to a compatible local Chromium executable.
