import { join } from "node:path";
import { existsSync } from "node:fs";
import * as vscode from "vscode";

const mainClasses = {
    "language-server": "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain",
    "debug-protocol": "aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain",
} as const;

export type ServerName = keyof typeof mainClasses;

export function serverCommand(context: vscode.ExtensionContext, server: ServerName, parameters: readonly string[] = []) {
    const preferred = vscode.workspace.getConfiguration("sarga").get<string>("javaHome")?.trim();
    const java = process.platform === "win32" ? "java.exe" : "java";
    const runtime = context.asAbsolutePath("presentation-java");
    const javaHome = preferred || (existsSync(join(runtime, "bin", java)) ? runtime : process.env.JAVA_HOME);
    const command = javaHome ? join(javaHome, "bin", java) : java;
    const libraries = context.asAbsolutePath(join("servers", server, "lib", "*"));
    // Arguments are passed directly so workspace paths and target JSON never go through a shell.
    return { command, args: ["-cp", libraries, mainClasses[server], ...parameters] };
}
