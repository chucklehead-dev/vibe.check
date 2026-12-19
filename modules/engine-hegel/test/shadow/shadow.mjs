// Run shadow-cljs with jolt-hegel's source on its source paths: from the
// checkout JOLT_HEGEL names, or from one beside this repository, as the nbb
// suite does. npm's pretest step has already checked the checkout's commit.
import { spawnSync } from "node:child_process";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const checkout = resolve(here, process.env.JOLT_HEGEL || "../../../../../jolt-hegel")
  .replaceAll("\\", "/");

// shadow-cljs reads SHADOW_CLJS as configuration merged over shadow-cljs.edn,
// appending these paths to the ones listed there.
const config = `{:source-paths [${JSON.stringify(`${checkout}/src`)} ${JSON.stringify(`${checkout}/resources`)}]}`;

const result = spawnSync("npx", ["shadow-cljs", ...process.argv.slice(2)], {
  cwd: here,
  env: { ...process.env, SHADOW_CLJS: config },
  stdio: "inherit",
  shell: process.platform === "win32",
});
process.exit(result.status ?? 1);
