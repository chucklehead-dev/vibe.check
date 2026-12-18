// nbb has no Maven resolver, so the tests load Malli from its source. This
// fetches Malli 0.20.4, the version deps.edn pins, and borkdude/dynaload
// 0.3.5, the one Malli dependency malli.core loads, into .malli/ beside this
// script. Git checks each commit, so a moved tag fails.
import { execFileSync } from "node:child_process";
import { existsSync, rmSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const sources = [
  { name: "malli", url: "https://github.com/metosin/malli.git",
    commit: "b1332cafd2f09380fbb7dc586746143613f3d6f7" }, // tag 0.20.4
  { name: "dynaload", url: "https://github.com/borkdude/dynaload.git",
    commit: "ad11c760fc5b9c7d8d7817f1433eecf09115b2d0" }, // tag v0.3.5
];

const root = join(dirname(fileURLToPath(import.meta.url)), ".malli");

for (const { name, url, commit } of sources) {
  const dir = join(root, name);
  const head = () => {
    try {
      return execFileSync("git", ["-C", dir, "rev-parse", "HEAD"]).toString().trim();
    } catch {
      return null;
    }
  };
  if (!existsSync(dir) || head() !== commit) {
    rmSync(dir, { recursive: true, force: true });
    execFileSync("git", ["init", "-q", dir], { stdio: "inherit" });
    execFileSync("git", ["-C", dir, "fetch", "-q", "--depth", "1", url, commit], { stdio: "inherit" });
    execFileSync("git", ["-C", dir, "checkout", "-q", "FETCH_HEAD"], { stdio: "inherit" });
  }
  if (head() !== commit) {
    console.error(`${name} checkout is not at ${commit}`);
    process.exit(1);
  }
}
