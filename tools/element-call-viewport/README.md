# Embedded Element Call

The Android asset task builds Element Call v0.28.2 at commit `b4dd44bd78c1296fb8c28519bfc41cb488d636fd` with the adjacent source patch. The wrapper uses Git, Node.js 24 and pnpm with the upstream frozen lockfile. Gradle reuses the generated assets while its inputs are current.

For an offline Android build, prepare the assets once on the build host and pass their parent directory to Gradle.

```sh
node tools/element-call-viewport/build.mjs /path/to/widget-work /path/to/widget-assets
./gradlew :app:assembleGplayRelease -PelementCallViewportAssets=/path/to/widget-assets
```

The embedded entry is `element-call/index.html`. The avatar channel activates for a verified assistant device, and measures its camera tile in grid and spotlight layouts. The Android assistant dot uses the native MatrixRTC renderer. Custom widget URLs retain their own implementation.

In the patched widget checkout, run the focused Vitest suites for MediaView, GridTile and SpotlightTile. The browser layout check runs with `node scripts/test-avatar-viewport.mjs`; `CHROME_BIN` may point to a compatible local Chromium executable.
