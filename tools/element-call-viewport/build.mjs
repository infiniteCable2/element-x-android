// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { resolve, join } from "node:path";
import { fileURLToPath } from "node:url";

const version = "0.30.2";
const revision = "5e2d40a049bddac1533fe11dfc927c3b1443e65c";
const patch = fileURLToPath(new URL(`./element-call-v${version}.patch`, import.meta.url));
const root = resolve(process.argv[2]);
const assets = resolve(process.argv[3]);
const hash = createHash("sha256").update(readFileSync(patch)).digest("hex");
const cwd = join(root, revision + "-" + hash.slice(0, 16));
mkdirSync(root, { recursive: true });
const opts = { cwd, stdio: "inherit", env: { ...process.env, GIT_LFS_SKIP_SMUDGE: "1" } };
if (!existsSync(join(cwd, ".git"))) {
  execFileSync("git", ["clone", "--config", "core.autocrlf=false", "--depth", "1", "--branch", `v${version}`,
    "https://github.com/element-hq/element-call.git", cwd], { ...opts, cwd: root });
}
const head = execFileSync("git", ["rev-parse", "HEAD"], { cwd, encoding: "utf8" }).trim();
if (head !== revision) throw new Error("Unexpected embedded Element Call revision");
try {
  execFileSync("git", ["apply", "--reverse", "--check", patch], { cwd, stdio: "ignore" });
} catch {
  execFileSync("git", ["apply", "--whitespace=nowarn", patch], opts);
}
if (process.platform === "win32") {
  execFileSync(process.env.ComSpec, ["/d", "/c", "pnpm install --frozen-lockfile"], opts);
} else {
  execFileSync("pnpm", ["install", "--frozen-lockfile"], opts);
}
const out = join(assets, "element-call");
mkdirSync(out, { recursive: true });
const owner = join(assets, ".viewport-build-owner");
if (readdirSync(out).length && (!existsSync(owner) || readFileSync(owner, "utf8") !== root)) {
  throw new Error("Existing widget output is owned by a different recipe");
}
writeFileSync(owner, root);
const marker = join(assets, ".viewport-version");
rmSync(marker, { force: true });
// Vite may replace only this task's own widget output.
execFileSync(process.execPath, ["--max-old-space-size=4096", "node_modules/vite/bin/vite.js",
  "build", "--config", "vite-embedded.config.ts", "--outDir", out, "--emptyOutDir"], opts);
const html = readFileSync(join(out, "index.html"), "utf8");
if (readdirSync(join(out, "assets")).some(name => name.startsWith("matrix_sdk_crypto_wasm_bg-")))
  throw new Error("The embedded widget must delegate Matrix crypto to the host");
const entry = /<script[^>]+type="module"[^>]+src="\.\/(assets\/[^"]+\.js)"/.exec(html)?.[1];
if (!entry || !readFileSync(join(out, entry), "utf8").includes("io.openclaw.avatar.viewport.v1"))
  throw new Error("The generated entry does not contain avatar negotiation");
writeFileSync(join(assets, ".viewport-patch-sha256"), hash + "\n");
writeFileSync(marker, version + "\n");
