import { strict as assert } from "node:assert";
import { lstat, mkdir, mkdtemp, readFile, realpath, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { test, type TestContext } from "node:test";
import type * as vscode from "vscode";
import { URI } from "vscode-uri";
import { digest, presentationId, readLocalJson } from "../src/PresentationBundle";
import { PresentationProvisioning } from "../src/PresentationProvisioning";
import { registerEditorHost } from "./local/registerEditorHost";

const openPgp = import("openpgp");
const signingPair = openPgp.then(({ generateKey }) => generateKey({
    type: "ecc", curve: "ed25519Legacy", userIDs: [{ name: "Presentation integration fixture" }],
}));
const host = "hosts/macos-arm64/application";

async function write(path: string, value: string | Buffer): Promise<void> {
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, value);
}

async function fixture(t: TestContext, version = "1.2.3", variant = "original", binarySignature = false) {
    const root = await mkdtemp(join(await realpath(tmpdir()), "presentation-provisioning-"));
    t.after(() => rm(root, { recursive: true, force: true }));
    const assets = join(root, "vsix", "presentation");
    const bundle = join(assets, "bundle");
    const store = join(root, "user", "Presentation");
    const workspace = join(root, "workspace");
    const workspaceLock = join(workspace, "gradle", "presentation.lock.json");
    const active = join(store, "active.json");
    await write(join(workspace, "src/main/storyboards/library.yaml"), "library: { id: observatory }\n");
    const { publicKey, privateKey } = await signingPair;
    const { createMessage, readKey, readPrivateKey, sign } = await openPgp;
    const publisherFingerprint = (await readKey({ armoredKey: publicKey })).getFingerprint().toUpperCase();
    const ffmpeg = "local codec fixture";
    const launcher = `${host}/bin/sarga-presentation`;
    const codecInventory = `${host}/libexec/media/presentation-media.json`;
    const payload = {
        [launcher]: "#!/bin/sh\nexit 0\n",
        [`${host}/libexec/media/ffmpeg`]: ffmpeg,
        [codecInventory]: JSON.stringify({ schemaVersion: 1, version: "fixture", host: "macos/aarch64",
            binary: "ffmpeg", sha256: digest(Buffer.from(ffmpeg)) }),
        ...Object.fromEntries(["core", "adapters", "contracts"].map(name => [
            `${host}/lib/sarga-presentation-${name}-${version}.jar`, `fixture ${name}\n`,
        ])),
        "maven/presentation/marker.pom": `<project><description>${variant}</description></project>\n`,
    };
    for (const [file, contents] of Object.entries(payload)) await write(join(bundle, file), contents);
    const manifest = Buffer.from(JSON.stringify({
        schemaVersion: 1, pluginId: presentationId, kind: "presentation-bundle", version,
        javaMajor: 21, publisherFingerprint, hosts: { "macos-arm64": { launcher, codecInventory } },
        files: Object.fromEntries(Object.entries(payload).map(([file, value]) => [
            file, { size: Buffer.byteLength(value), sha256: digest(Buffer.from(value)) },
        ])),
    }) + "\n");
    const options = { message: await createMessage({ binary: manifest }),
        signingKeys: await readPrivateKey({ armoredKey: privateKey }), detached: true };
    const signature = binarySignature
        ? Buffer.from(await sign({ ...options, format: "binary" }))
        : await sign({ ...options, format: "armored" });
    await write(join(bundle, "presentation-manifest.json"), manifest);
    await write(join(bundle, "presentation-manifest.sig"), signature);
    await write(join(bundle, "presentation-publisher.asc"), publicKey);
    await write(join(assets, "trust.json"), JSON.stringify({ publisherFingerprint, publisherKeySha256: digest(Buffer.from(publicKey)) }));
    const pin = { schemaVersion: 1, pluginId: presentationId, version, manifestSha256: digest(manifest) };
    return { assets, bundle, store, workspace, workspaceLock, active, pin, launcher,
        release: join(store, "releases", version, pin.manifestSha256),
        provision: new PresentationProvisioning(assets, store, true) };
}

test("publishes the verified release once across concurrent opens and reuses the same files", async t => {
    const f = await fixture(t);
    const another = new PresentationProvisioning(f.assets, f.store, true);
    assert.deepEqual(await Promise.all([f.provision.ensure(f.workspace), another.ensure(f.workspace)]), [f.pin, f.pin]);
    assert.deepEqual(await readLocalJson(f.active), f.pin);
    const launcher = join(f.release, "application/bin/sarga-presentation");
    const original = await lstat(launcher);
    assert.ok(original.mode & 0o100);
    assert.deepEqual(await f.provision.ensure(f.workspace), f.pin);
    assert.equal((await lstat(launcher)).ino, original.ino);
    await writeFile(launcher, "#!/bin/sh\nexit 1\n");
    await assert.rejects(f.provision.ensure(f.workspace), /PRESENTATION_BUNDLE_INVALID:.*differs from its manifest/u);
});

test("accepts a binary detached signature while keeping its exact receipt and rejecting tampering", async t => {
    const f = await fixture(t, "1.2.3", "local binary signature", true);
    assert.deepEqual(await f.provision.ensure(f.workspace), f.pin);
    const signature = "presentation-manifest.sig";
    const original = await readFile(join(f.bundle, signature));
    const retained = join(f.release, signature);
    assert.deepEqual(await readFile(retained), original);
    assert.deepEqual(await f.provision.ensure(f.workspace), f.pin);
    original[original.length - 1] ^= 1;
    await writeFile(retained, original);
    await assert.rejects(f.provision.ensure(f.workspace), /PRESENTATION_BUNDLE_INVALID/u);
});

test("honors an exact lock without changing the user selection and identifies unavailable pins", async t => {
    const f = await fixture(t);
    const missing = { ...f.pin, manifestSha256: "1".repeat(64) };
    await write(f.workspaceLock, JSON.stringify(missing));
    await assert.rejects(f.provision.ensure(f.workspace), new RegExp(`PRESENTATION_PIN_NOT_INSTALLED:.*${missing.manifestSha256}`, "u"));
    await assert.rejects(lstat(f.store), { code: "ENOENT" });
    await write(f.workspaceLock, JSON.stringify(f.pin));
    assert.deepEqual(await f.provision.ensure(f.workspace), f.pin);
    await assert.rejects(lstat(f.active), { code: "ENOENT" });
    await rm(f.workspaceLock);
    assert.deepEqual(await f.provision.ensure(f.workspace), f.pin);
    const other = await fixture(t, "2.0.0");
    const installer = new PresentationProvisioning(other.assets, f.store, true);
    await write(f.workspaceLock, JSON.stringify(other.pin));
    assert.deepEqual(await installer.ensure(f.workspace), other.pin);
    assert.deepEqual(await f.provision.ensure(f.workspace), other.pin);
    assert.deepEqual(await readLocalJson(f.active), f.pin);
});

test("rejects altered, unsigned or symlinked payloads before selecting a release", async t => {
    const f = await fixture(t);
    for (const name of [f.launcher, "presentation-manifest.json", "presentation-manifest.sig", "presentation-publisher.asc"]) {
        const path = join(f.bundle, name);
        const original = await readFile(path);
        const altered = Buffer.from(original);
        altered[Math.floor(altered.length / 2)] ^= 1;
        await writeFile(path, altered);
        await assert.rejects(f.provision.ensure(f.workspace), /PRESENTATION_BUNDLE_INVALID/u);
        await assert.rejects(lstat(f.active), { code: "ENOENT" });
        await writeFile(path, original);
    }
    const path = join(f.bundle, f.launcher);
    const alternate = path + ".real";
    await writeFile(alternate, await readFile(path));
    await rm(path);
    await symlink(alternate, path);
    await assert.rejects(f.provision.ensure(f.workspace), /PRESENTATION_BUNDLE_INVALID/u);
    await assert.rejects(lstat(f.active), { code: "ENOENT" });
});

test("does not install for unsupported hosts or when a local workspace has no storyboard source", async t => {
    const f = await fixture(t);
    const unsupported = new PresentationProvisioning(f.assets, f.store, false);
    assert.equal(await unsupported.ensure(f.workspace), undefined);
    await rm(join(f.workspace, "src"), { recursive: true });
    assert.equal(await f.provision.ensure(f.workspace), undefined);
    await assert.rejects(lstat(f.store), { code: "ENOENT" });
});

test("refuses a second digest for the same retained version and rejects a modified install receipt", async t => {
    const f = await fixture(t);
    await f.provision.ensure(f.workspace);
    const receipt = join(f.release, "presentation-install.json");
    const original = await readFile(receipt, "utf8");
    await writeFile(receipt, "{}\n");
    await assert.rejects(f.provision.ensure(f.workspace), /retained Presentation receipt/u);
    await writeFile(receipt, original);

    const other = await fixture(t, f.pin.version, "replacement");
    assert.notEqual(f.pin.manifestSha256, other.pin.manifestSha256);
    await write(f.workspaceLock, JSON.stringify(other.pin));
    const installer = new PresentationProvisioning(other.assets, f.store, true);
    await assert.rejects(installer.ensure(f.workspace), /already has a different manifest/u);
    assert.deepEqual(await readLocalJson(f.active), f.pin);
});

test("rejects malformed, broken-link and non-canonical selection before reading a release", async t => {
    const f = await fixture(t);
    await write(f.workspaceLock, "not json");
    await assert.rejects(f.provision.ensure(f.workspace), /PRESENTATION_BUNDLE_INVALID/u);
    await rm(f.workspaceLock);
    await symlink(join(f.store, "absent"), f.workspaceLock);
    await assert.rejects(f.provision.ensure(f.workspace), /Invalid Presentation record/u);
    await rm(f.workspaceLock);
    const relative = new PresentationProvisioning(f.assets, "relative-store", true);
    await assert.rejects(relative.ensure(f.workspace), /store must be absolute/u);
    await writeFile(join(f.assets, "trust.json"), "{}");
    await assert.rejects(f.provision.ensure(f.workspace), /publisher trust record/u);
    await assert.rejects(lstat(f.active), { code: "ENOENT" });
});

test("provisions from a relocated editor installation and rejects untrusted or nonlocal workspace routes", async t => {
    if (process.platform !== "darwin" || process.arch !== "arm64") {
        t.skip("The native activation route is available on macOS ARM64.");
        return;
    }
    const f = await fixture(t);
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { VsCodePresentationActivation } =
        require("../src/VsCodePresentationActivation") as typeof import("../src/VsCodePresentationActivation");
    const previous = process.env.SARGA_PRESENTATION_HOME;
    process.env.SARGA_PRESENTATION_HOME = f.store;
    const root = URI.file(f.workspace);
    editor.resetEditor(root);
    t.after(() => {
        if (previous === undefined) delete process.env.SARGA_PRESENTATION_HOME;
        else process.env.SARGA_PRESENTATION_HOME = previous;
        editor.resetEditor(root);
    });
    const relocated = join(dirname(dirname(f.assets)), "relocated-extensions");
    await symlink(dirname(f.assets), relocated);
    const activation = new VsCodePresentationActivation({
        asAbsolutePath: () => join(relocated, basename(f.assets)),
    } as unknown as vscode.ExtensionContext);
    editor.workspace.isTrusted = false;
    await activation.ensure("https://example.invalid/storyboards");
    await assert.rejects(activation.ensure(root.toString()), /Trust this workspace/u);
    await assert.rejects(lstat(f.active), { code: "ENOENT" });
    editor.workspace.isTrusted = true;
    let bindings: vscode.Disposable[] = [];
    try {
        await new Promise<void>((resolve, reject) => {
            bindings = activation.bind(async uri => {
                assert.equal(uri.fsPath, root.fsPath);
                await activation.ensure(uri.toString());
                assert.deepEqual(await readLocalJson(f.active), f.pin);
                resolve();
            }, reject);
        });
    } finally {
        for (const binding of bindings) binding.dispose();
    }
});
