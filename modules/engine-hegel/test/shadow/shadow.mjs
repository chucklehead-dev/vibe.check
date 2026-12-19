// Run shadow-cljs with jolt-hegel's source from the checkout JOLT_HEGEL
// names, or from one beside this repository, as the nbb suite does.
// shadow-cljs.edn reads the two paths from JOLT_HEGEL_SRC and
// JOLT_HEGEL_RESOURCES. npm's pretest step has already checked the
// checkout's commit.
import { spawnSync } from "node:child_process";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const checkout = resolve(here, process.env.JOLT_HEGEL || "../../../../../jolt-hegel");

const result = spawnSync("npx", ["shadow-cljs", ...process.argv.slice(2)], {
  cwd: here,
  env: {
    ...process.env,
    JOLT_HEGEL_SRC: resolve(checkout, "src"),
    JOLT_HEGEL_RESOURCES: resolve(checkout, "resources"),
  },
  stdio: "inherit",
  shell: process.platform === "win32",
});
process.exit(result.status ?? 1);
