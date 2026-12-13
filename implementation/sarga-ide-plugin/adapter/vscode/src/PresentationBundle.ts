import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { open, realpath, readdir } from "node:fs/promises";
import { join } from "node:path";
import { isDeepStrictEqual } from "node:util";

export const presentationId = "aurora.dreamiverse.sarga.presentation";
export const presentationHost = "macos-arm64";
const manifestName = "presentation-manifest.json";
const signatureName = "presentation-manifest.sig";
const publisherName = "presentation-publisher.asc";
const controls = [manifestName, signatureName, publisherName] as const;
const hostPrefix = `hosts/${presentationHost}/`;
const versionPattern = /^[0-9][A-Za-z0-9.+-]{0,80}$/u;
const sha256Pattern = /^[0-9a-f]{64}$/u;
const fingerprintPattern = /^(?:[0-9A-F]{40}|[0-9A-F]{64})$/u;
const controlLimit = 8 * 1024 * 1024;
const payloadLimit = 512 * 1024 * 1024;

export interface PresentationPin {
    readonly schemaVersion: 1;
    readonly pluginId: typeof presentationId;
    readonly version: string;
    readonly manifestSha256: string;
}

export interface PresentationTrust {
    readonly publisherFingerprint: string;
    readonly publisherKeySha256: string;
}

interface FilePin {
    readonly sha256: string;
    readonly size: number;
}

export function digest(data: Uint8Array): string {
    return createHash("sha256").update(data).digest("hex");
}

function record(value: unknown): Record<string, unknown> {
    if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error("Expected a Presentation record.");
    return value as Record<string, unknown>;
}

export function readPin(value: unknown): PresentationPin {
    const { schemaVersion, pluginId, version, manifestSha256, ...other } = record(value);
    if (schemaVersion !== 1 || pluginId !== presentationId || typeof version !== "string" ||
        !versionPattern.test(version) || typeof manifestSha256 !== "string" || !sha256Pattern.test(manifestSha256) ||
        Object.keys(other).length) throw new Error("Invalid Presentation release pin.");
    return { schemaVersion, pluginId, version, manifestSha256 };
}

export function readTrust(value: unknown): PresentationTrust {
    const { publisherFingerprint, publisherKeySha256, ...other } = record(value);
    if (typeof publisherFingerprint !== "string" || !fingerprintPattern.test(publisherFingerprint) ||
        typeof publisherKeySha256 !== "string" || !sha256Pattern.test(publisherKeySha256) ||
        Object.keys(other).length) throw new Error("Invalid Presentation publisher trust record.");
    return { publisherFingerprint, publisherKeySha256 };
}

export async function readLocalFile(file: string, limit: number, expected?: FilePin): Promise<Buffer> {
    if (await realpath(file) !== file) throw new Error(`Presentation paths cannot follow links: ${file}`);
    const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
        const info = await handle.stat();
        if (!info.isFile() || info.size > limit || (expected && info.size !== expected.size)) {
            throw new Error(`Invalid Presentation file size or type: ${file}`);
        }
        const bytes = Buffer.alloc(info.size + 1);
        let length = 0;
        while (length < bytes.length) {
            const { bytesRead } = await handle.read(bytes, length, bytes.length - length, length);
            if (!bytesRead) break;
            length += bytesRead;
        }
        const data = bytes.subarray(0, length);
        if (length !== info.size || (expected && digest(data) !== expected.sha256)) {
            throw new Error(`Presentation file differs from its manifest: ${file}`);
        }
        return data;
    } finally {
        await handle.close();
    }
}

export async function readLocalJson(file: string, limit = controlLimit): Promise<unknown> {
    return JSON.parse((await readLocalFile(file, limit)).toString("utf8")) as unknown;
}

async function fileNames(root: string, directory = ""): Promise<string[]> {
    const names: string[] = [];
    for (const entry of await readdir(join(root, directory), { withFileTypes: true })) {
        const name = directory ? `${directory}/${entry.name}` : entry.name;
        if (entry.isDirectory()) names.push(...await fileNames(root, name));
        else if (entry.isFile()) names.push(name);
        else throw new Error(`Presentation contains a link or other unsupported file: ${name}`);
    }
    return names;
}

function filePins(value: unknown, installed: boolean): Map<string, FilePin> {
    const pins = new Map<string, FilePin>();
    let bytes = 0;
    for (const [name, valuePin] of Object.entries(record(value))) {
        const { sha256, size, ...other } = record(valuePin);
        if ((!name.startsWith("maven/") && !/^hosts\/(?:macos-arm64|linux-x64|windows-x64)\/application\//u.test(name)) ||
            name.split("/").some(part => !/^[A-Za-z0-9_.+@-]+$/u.test(part) || part === "." || part === "..") ||
            typeof size !== "number" || !Number.isSafeInteger(size) || size < 0 ||
            typeof sha256 !== "string" || !sha256Pattern.test(sha256) || Object.keys(other).length) {
            throw new Error(`Invalid Presentation file pin: ${name}`);
        }
        if (!name.startsWith("maven/") && !name.startsWith(hostPrefix)) {
            if (!installed) throw new Error("The VSIX must contain only the macOS ARM64 runtime.");
            continue;
        }
        bytes += size;
        if (bytes > payloadLimit) throw new Error("The Presentation runtime exceeds its maximum size.");
        pins.set(name, { sha256, size });
    }
    if (new Set([...pins.keys()].map(name => name.toLowerCase())).size !== pins.size) {
        throw new Error("Presentation file paths collide on a case-insensitive filesystem.");
    }
    return pins;
}

function installedName(name: string): string {
    return name.startsWith(hostPrefix) ? name.slice(hostPrefix.length) : name;
}

export class VerifiedPresentationBundle {
    private constructor(
        readonly pin: PresentationPin,
        readonly trust: PresentationTrust,
        readonly javaMajor: number,
        private readonly root: string,
        private readonly installed: boolean,
        private readonly pins: ReadonlyMap<string, FilePin>,
        private readonly controlPins: ReadonlyMap<string, FilePin>,
    ) {}

    static async open(root: string, trust: PresentationTrust, installedPin?: PresentationPin): Promise<VerifiedPresentationBundle> {
        if (await realpath(root) !== root) throw new Error("Presentation root must be canonical.");
        const [manifest, signature, key] = await Promise.all(controls.map(name => readLocalFile(join(root, name), controlLimit)));
        if (digest(key) !== trust.publisherKeySha256) throw new Error("Presentation publisher key differs from the packaged trust pin.");
        const { createMessage, readKey, readSignature, verify } = await import("openpgp");
        const verificationKeys = await readKey({ armoredKey: key.toString("utf8") });
        if (verificationKeys.isPrivate() || verificationKeys.getFingerprint().toUpperCase() !== trust.publisherFingerprint) {
            throw new Error("Presentation publisher fingerprint does not match.");
        }
        const detached = signature[0] & 0x80
            ? await readSignature({ binarySignature: signature })
            : await readSignature({ armoredSignature: signature.toString("utf8") });

        const { signatures } = await verify({
            message: await createMessage({ binary: manifest }),
            signature: detached,
            verificationKeys,
        });
        if (signatures.length !== 1) throw new Error("Expected one Presentation manifest signature.");
        await signatures[0].verified;

        const data = record(JSON.parse(manifest.toString("utf8")) as unknown);
        const pin = readPin({ schemaVersion: data.schemaVersion, pluginId: data.pluginId,
            version: data.version, manifestSha256: digest(manifest) });
        if (data.kind !== "presentation-bundle" || data.publisherFingerprint !== trust.publisherFingerprint ||
            typeof data.javaMajor !== "number" || !Number.isInteger(data.javaMajor) || data.javaMajor < 21 ||
            (installedPin && !isDeepStrictEqual(pin, installedPin))) {
            throw new Error("The signed Presentation release identity does not match.");
        }
        const app = hostPrefix + "application/";
        const launcher = app + "bin/sarga-presentation";
        const codecInventory = app + "libexec/media/presentation-media.json";
        const hosts = record(data.hosts);
        if (!isDeepStrictEqual(hosts[presentationHost], { launcher, codecInventory }) ||
            (!installedPin && Object.keys(hosts).length !== 1)) {
            throw new Error("The Presentation bundle must target macOS ARM64.");
        }
        const pins = filePins(data.files, !!installedPin);
        const ffmpeg = app + "libexec/media/ffmpeg";
        if (![launcher, codecInventory, ffmpeg, ...["core", "adapters", "contracts"].map(
            name => app + `lib/sarga-presentation-${name}-${pin.version}.jar`,
        )].every(name => (pins.get(name)?.size ?? 0) > 0)) {
            throw new Error("The Presentation launcher, JAR or codec inventory is incomplete.");
        }
        const controlPins = new Map(controls.map((name, i) => {
            const value = [manifest, signature, key][i];
            return [name, { size: value.length, sha256: digest(value) }];
        }));
        const bundle = new this(pin, trust, data.javaMajor, root, !!installedPin, pins, controlPins);
        const files = [...pins.keys()].map(name => installedPin ? installedName(name) : name).concat(controls);
        if (installedPin) files.push("presentation-install.json");
        if (!isDeepStrictEqual((await fileNames(root)).sort(), files.sort())) {
            throw new Error("Presentation files differ from the signed inventory.");
        }
        if (installedPin && !isDeepStrictEqual(await readLocalJson(join(root, "presentation-install.json")), bundle.receipt())) {
            throw new Error("The retained Presentation receipt differs from the signed inventory.");
        }
        const codec = record(JSON.parse((await bundle.read(codecInventory)).toString("utf8")) as unknown);
        if (codec.schemaVersion !== 1 || codec.host !== "macos/aarch64" || codec.binary !== "ffmpeg" ||
            codec.sha256 !== pins.get(ffmpeg)?.sha256) throw new Error("The Presentation codec inventory does not match.");
        return bundle;
    }

    receipt() {
        return {
            schemaVersion: this.pin.schemaVersion,
            version: this.pin.version,
            manifestSha256: this.pin.manifestSha256,
            publisherFingerprint: this.trust.publisherFingerprint,
            host: presentationHost,
            files: Object.fromEntries([...this.pins].map(([name, pin]) => [installedName(name), pin]).concat([...this.controlPins])),
        };
    }

    async verifyFiles(): Promise<void> {
        for (const name of this.pins.keys()) await this.read(name);
    }

    async copyFiles(write: (name: string, bytes: Buffer, executable: boolean) => Promise<void>, flatten: boolean): Promise<void> {
        for (const name of [...this.pins.keys(), ...controls]) {
            await write(flatten ? installedName(name) : name, await this.read(name),
                name === hostPrefix + "application/bin/sarga-presentation" || name.endsWith("/libexec/media/ffmpeg"));
        }
    }

    private read(name: string): Promise<Buffer> {
        const pin = this.pins.get(name) ?? this.controlPins.get(name);
        if (!pin) throw new Error(`Unlisted Presentation file: ${name}`);
        return readLocalFile(join(this.root, this.installed ? installedName(name) : name), payloadLimit, pin);
    }
}
