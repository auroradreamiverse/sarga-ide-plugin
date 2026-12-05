import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";

const [destination, version] = process.argv.slice(2);
if (!destination || !/^(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}$/.test(version)) {
    throw new Error("Provide a destination and stable MAJOR.MINOR.PATCH extension version.");
}

const manifest = JSON.parse(await readFile("package.json", "utf8"));
const lock = JSON.parse(await readFile("package-lock.json", "utf8"));
const root = lock.packages?.[""];
if (lock.name !== manifest.name || root?.name !== manifest.name ||
    lock.version !== manifest.version || root.version !== manifest.version) {
    throw new Error("The locked package identity differs from the extension manifest.");
}

manifest.version = version;
lock.version = version;
root.version = version;

await mkdir(destination, { recursive: true });
await writeFile(join(destination, "package.json"), JSON.stringify(manifest, null, 2) + "\n");
await writeFile(join(destination, "package-lock.json"), JSON.stringify(lock, null, 2) + "\n");
