# Embedded Element Call

The Android asset task builds Element Call v0.30.2 at commit `5e2d40a049bddac1533fe11dfc927c3b1443e65c` with the adjacent source patch. The wrapper uses Git, Node.js 24 and pnpm with the upstream frozen lockfile. Gradle reuses the generated assets while its inputs are current.

For an offline Android build, prepare the assets once on the build host and pass their parent directory to Gradle.

```sh
node tools/element-call-viewport/build.mjs /path/to/widget-work /path/to/widget-assets
./gradlew :app:assembleGplayRelease -PelementCallViewportAssets=/path/to/widget-assets
```

Rebuild offline assets after a widget update. Retain both `.viewport-version` and `.viewport-patch-sha256` beside the `element-call` directory. Gradle checks the catalog version and source patch hash to reject stale copies even within the same upstream release. These markers identify the recipe. They do not authenticate the output.

The embedded build delegates Matrix encryption to the Android host. Keep the upstream `callIntent` option and use `applicationData` only for the optional avatar capability. The Android patch omits Codecov bundle uploads and uses built-in Rolldown injection for browser globals plus an events alias. It does not install a Node crypto polyfill. Test the glob and css-what overrides with the frozen lockfile, HTML entry build and browser tests when updating.

The embedded entry is `element-call/index.html`. The avatar channel activates for a verified assistant device, and measures its camera tile in grid and spotlight layouts. The Android assistant dot uses the native MatrixRTC renderer. Custom widget URLs retain their own implementation.

In the patched widget checkout, run the focused Vitest suites for MediaView, GridTile and SpotlightTile. The browser layout check runs with `node scripts/test-avatar-viewport.mjs`; `CHROME_BIN` may point to a compatible local Chromium executable.
