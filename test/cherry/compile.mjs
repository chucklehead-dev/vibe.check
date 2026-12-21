// Compile the vibe.check namespaces cherry supports, and the core tests that
// cover them, with cherry. `cherry compile` without arguments would compile
// every file on cherry.edn's paths, including the namespaces cherry can't
// load yet:
//
// - vibe.check.clojure-test and vibe.check.conformance.suite: cherry loads a
//   namespace that defines macros into an interpreter that has no clojure.test.
// - test/vibe/check/clojure_test_test.cljc, which needs the first.
// - the runners for nbb and shadow-cljs.
import { spawnSync } from "node:child_process";
import { readdirSync, statSync } from "node:fs";
import { dirname, join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "../..");

const unsupported = new Set([
  "src/vibe/check/clojure_test.cljc",
  "src/vibe/check/conformance/suite.cljc",
  "test/vibe/check/clojure_test_test.cljc",
  "test/vibe/check/node_runner.cljs",
]);

function sources(dir) {
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) return sources(path);
    return /\.clj[cs]$/.test(name) ? [path] : [];
  });
}

const files = [...sources(join(root, "src")), ...sources(join(root, "test/vibe")), join(here, "runner.cljs")]
  .filter((path) => !unsupported.has(relative(root, path).replaceAll("\\", "/")));

const result = spawnSync("npx", ["cherry", "compile", ...files],
                         { cwd: here, stdio: "inherit", shell: process.platform === "win32" });
process.exit(result.status ?? 1);
