import { homedir } from "node:os";
import { dirname, isAbsolute, join, normalize } from "node:path";
import { link, lstat, mkdir, mkdtemp, readdir, realpath, rename, rm, writeFile } from "node:fs/promises";
import { readLocalJson, readPin, readTrust, VerifiedPresentationBundle } from "./PresentationBundle";
import type { PresentationPin, PresentationTrust } from "./PresentationBundle";

const receiptName = "presentation-install.json";

function isMissing(error: unknown): boolean {
    return (error as NodeJS.ErrnoException)?.code === "ENOENT";
}

async function optionalRecord(path: string): Promise<unknown> {
    try {
        if (!(await lstat(path)).isFile()) throw new Error(`Invalid Presentation record: ${path}`);
    } catch (error) {
        if (isMissing(error)) return undefined;
        throw error;
    }
    return readLocalJson(path, 16_384);
}

export async function hasPresentationStoryboards(workspace: string): Promise<boolean> {
    const root = join(workspace, "src", "main", "storyboards");
    try {
        return (await lstat(root)).isDirectory() && await realpath(root) === root;
    } catch (error) {
        if (isMissing(error)) return false;
        throw error;
    }
}

function missing(pin: PresentationPin): Error {
    return new Error(`PRESENTATION_PIN_NOT_INSTALLED: Presentation ${pin.version} (${pin.manifestSha256}) is not installed.`);
}

/** Publishes immutable releases in the same store as the standalone installer. */
export class PresentationProvisioning {
    constructor(
        private readonly extensionAssets: string,
        private readonly store = process.env.SARGA_PRESENTATION_HOME?.trim() ||
            join(homedir(), "Library", "Application Support", "Sarga", "Presentation"),
        private readonly supported = process.platform === "darwin" && process.arch === "arm64",
    ) {}

    async ensure(workspace: string): Promise<PresentationPin | undefined> {
        if (!this.supported || !await hasPresentationStoryboards(workspace)) return undefined;
        try {
            const trustData = await optionalRecord(join(this.extensionAssets, "trust.json"));
            if (trustData === undefined) return undefined;
            return await this.select(workspace, readTrust(trustData));
        } catch (error) {
            if (error instanceof Error && error.message.startsWith("PRESENTATION_PIN_NOT_INSTALLED:")) throw error;
            throw new Error(`PRESENTATION_BUNDLE_INVALID: ${error instanceof Error ? error.message : String(error)}`, { cause: error });
        }
    }

    private async select(workspace: string, trust: PresentationTrust): Promise<PresentationPin> {
        if (!isAbsolute(this.store) || normalize(this.store) !== this.store) {
            throw new Error("The Presentation store must be absolute and canonical.");
        }
        const lock = await optionalRecord(join(workspace, "gradle", "presentation.lock.json"));
        if (lock !== undefined) {
            const pin = readPin(lock);
            if (await this.reuse(pin, trust)) return pin;
            const bundled = await VerifiedPresentationBundle.open(join(this.extensionAssets, "bundle"), trust);
            if (pin.version !== bundled.pin.version || pin.manifestSha256 !== bundled.pin.manifestSha256) throw missing(pin);
            await this.install(bundled);
            return pin;
        }
        const activeFile = join(this.store, "active.json");
        const active = await optionalRecord(activeFile);
        if (active !== undefined) return this.requireInstalled(readPin(active), trust);
        const bundled = await VerifiedPresentationBundle.open(join(this.extensionAssets, "bundle"), trust);
        if (!await this.reuse(bundled.pin, trust)) await this.install(bundled);
        const staging = await mkdtemp(join(this.store, ".active-"));
        try {
            const candidate = join(staging, "active.json");
            await writeFile(candidate, JSON.stringify(bundled.pin) + "\n", { flag: "wx", mode: 0o600 });
            try {
                await link(candidate, activeFile);
                return bundled.pin;
            } catch (error) {
                if ((error as NodeJS.ErrnoException).code !== "EEXIST") throw error;
                return this.requireInstalled(readPin(await optionalRecord(activeFile)), trust);
            }
        } finally {
            await rm(staging, { recursive: true, force: true });
        }
    }

    private async requireInstalled(pin: PresentationPin, trust: PresentationTrust): Promise<PresentationPin> {
        if (!await this.reuse(pin, trust)) throw missing(pin);
        return pin;
    }

    private async reuse(pin: PresentationPin, trust: PresentationTrust): Promise<boolean> {
        const release = this.release(pin);
        try {
            await lstat(release);
        } catch (error) {
            if (isMissing(error)) return false;
            throw error;
        }
        const installed = await VerifiedPresentationBundle.open(release, trust, pin);
        await installed.verifyFiles();
        return true;
    }

    private release(pin: PresentationPin): string {
        return join(this.store, "releases", pin.version, pin.manifestSha256);
    }

    private async install(bundle: VerifiedPresentationBundle): Promise<void> {
        const releases = join(this.store, "releases");
        await mkdir(releases, { recursive: true, mode: 0o700 });
        if (await realpath(releases) !== releases) throw new Error("Presentation store cannot follow links.");
        const version = dirname(this.release(bundle.pin));
        const staging = await mkdtemp(join(releases, ".presentation-"));
        try {
            const versionStage = join(staging, bundle.pin.version);
            const releaseStage = join(versionStage, bundle.pin.manifestSha256);
            await bundle.copyFiles(async (name, bytes, executable) => {
                const file = join(releaseStage, name);
                await mkdir(dirname(file), { recursive: true });
                await writeFile(file, bytes, { flag: "wx", mode: executable ? 0o755 : 0o644 });
            }, true);
            await writeFile(join(releaseStage, receiptName), JSON.stringify(bundle.receipt()) + "\n", { flag: "wx" });
            try {
                await rename(versionStage, version);
            } catch (error) {
                if (!["EEXIST", "ENOTEMPTY"].includes((error as NodeJS.ErrnoException).code ?? "")) throw error;
                if (await realpath(version) !== version || (await readdir(version)).join() !== bundle.pin.manifestSha256 ||
                    !await this.reuse(bundle.pin, bundle.trust)) {
                    throw new Error(`Presentation version ${bundle.pin.version} already has a different manifest.`);
                }
            }
        } finally {
            await rm(staging, { recursive: true, force: true });
        }
    }
}
