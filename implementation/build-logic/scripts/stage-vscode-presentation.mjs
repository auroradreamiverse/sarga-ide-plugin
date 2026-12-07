import { execFileSync } from "node:child_process";
import { mkdir, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { dirname, join, relative, resolve, sep } from "node:path";
import { pathToFileURL } from "node:url";

const [modulePath, inputPath, keyPath, fingerprint, javaPath, outputPath] = process.argv.slice(2);
const { digest, readLocalFile, readTrust, VerifiedPresentationBundle } = await import(pathToFileURL(modulePath));
const input = await realpath(inputPath);
const output = resolve(outputPath);
const relation = relative(input, output);
if (!relation || (relation !== ".." && !relation.startsWith(".." + sep))) {
    throw new Error("The VSIX Presentation staging directory must be outside the source bundle.");
}
const key = await readLocalFile(await realpath(keyPath), 1024 * 1024);
const trust = readTrust({ publisherFingerprint: fingerprint, publisherKeySha256: digest(key) });
const bundle = await VerifiedPresentationBundle.open(input, trust);
const javaRelease = await readFile(join(javaPath, "release"), "utf8");
const major = Number(/^JAVA_VERSION="(\d+)/mu.exec(javaRelease)?.[1]);
const java = join(javaPath, "bin", "java");
const javaHeader = await readFile(java);
if (!Number.isInteger(major) || major < Math.max(21, bundle.javaMajor) ||
    javaHeader.length < 8 || javaHeader.readUInt32LE(0) !== 0xfeedfacf || javaHeader.readUInt32LE(4) !== 0x0100000c) {
    throw new Error("Supply a compatible macOS ARM64 Java runtime for the Presentation VSIX.");
}
const javaModules = new Set(execFileSync(java, ["--list-modules"], { encoding: "utf8" })
    .trim().split("\n").map(line => line.split("@")[0]));
const requiredModules = ["java.desktop", "java.logging", "java.net.http", "java.management",
    "jdk.crypto.ec", "jdk.httpserver", "jdk.net", "jdk.unsupported", "jdk.zipfs"];
if (requiredModules.some(name => !javaModules.has(name))) {
    throw new Error("The Presentation Java runtime is missing required modules: " +
        requiredModules.filter(name => !javaModules.has(name)).join(", "));
}
await rm(output, { recursive: true, force: true });
await mkdir(output, { recursive: true });
await bundle.copyFiles(async (name, data, executable) => {
    const destination = join(output, "bundle", name);
    await mkdir(dirname(destination), { recursive: true });
    await writeFile(destination, data, { flag: "wx", mode: executable ? 0o755 : 0o644 });
}, false);
await writeFile(join(output, "trust.json"), JSON.stringify(trust) + "\n", { flag: "wx" });
