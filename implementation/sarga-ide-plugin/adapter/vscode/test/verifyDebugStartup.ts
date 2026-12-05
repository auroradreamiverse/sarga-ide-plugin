import { strict as assert } from "node:assert";
import { spawn } from "node:child_process";
import { join } from "node:path";
import { Uri } from "vscode";
import { TargetRef } from "../src/SargaProtocol";

export async function verifyDebugStartup(extension: string, root: Uri): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "ring", root: root.toString(), revision: 1 },
        module: ":",
        target: "main",
        sdk: process.env.SARGA_SDK_EXECUTABLE ?? "sarga",
        graphFingerprint: "release-editor-fixture",
        dialect: "KOTLIN",
    };
    const java = process.platform === "win32" ? "java.exe" : "java";
    const command = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", java) : java;
    const adapter = spawn(command, [
        "-cp", join(extension, "servers", "debug-protocol", "lib", "*"),
        "aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain", "--target", JSON.stringify(target),
    ], { stdio: ["pipe", "pipe", "pipe"] });
    const request = JSON.stringify({
        seq: 1, type: "request", command: "initialize",
        arguments: { adapterID: "sarga", linesStartAt1: true, columnsStartAt1: true },
    });

    try {
        await new Promise<void>((complete, fail) => {
            let buffer = Buffer.alloc(0);
            let errors = "";
            const timeout = setTimeout(() => fail(new Error(`Packaged DAP initialize timed out: ${errors}`)), 15_000);
            adapter.on("error", failure => { clearTimeout(timeout); fail(failure); });
            adapter.stdin.on("error", failure => { clearTimeout(timeout); fail(failure); });
            adapter.on("exit", code => {
                clearTimeout(timeout);
                fail(new Error(`Packaged DAP exited before initialize (${code}): ${errors}`));
            });
            adapter.stderr.setEncoding("utf8").on("data", chunk => { errors += chunk; });
            adapter.stdout.on("data", (chunk: Buffer) => {
                buffer = Buffer.concat([buffer, chunk]);
                const header = buffer.indexOf("\r\n\r\n");
                if (header < 0) return;
                const size = Number(/Content-Length: (\d+)/i.exec(buffer.subarray(0, header).toString())?.[1]);
                if (!size || buffer.length < header + 4 + size) return;
                clearTimeout(timeout);
                try {
                    const reply = JSON.parse(buffer.subarray(header + 4, header + 4 + size).toString("utf8"));
                    assert.equal(reply.command, "initialize");
                    assert.equal(reply.request_seq, 1);
                    assert.equal(reply.success, true);
                    complete();
                } catch (failure) {
                    fail(failure);
                }
            });
            adapter.stdin.write(`Content-Length: ${Buffer.byteLength(request)}\r\n\r\n${request}`);
        });
    } finally {
        adapter.kill();
        adapter.stdin.destroy();
    }
}
