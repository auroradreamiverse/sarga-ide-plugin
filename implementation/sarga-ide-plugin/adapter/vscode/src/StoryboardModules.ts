import { readdir, stat } from "node:fs/promises";
import { join } from "node:path";
import type { CancellationToken } from "vscode";

const ignoredFolders = new Set(["build", "node_modules", "src", "storyboards", "ide-fixtures"]);

/** Finds the catalogue owners for the selected project without opening their Presentation sessions. */
export async function storyboardModules(project: string, token: CancellationToken): Promise<readonly string[]> {
    const owners: string[] = [];
    async function visit(directory: string): Promise<void> {
        if (token.isCancellationRequested) return;
        const files = await readdir(directory, { withFileTypes: true });
        if (directory !== project && files.some(file => file.isFile() &&
            ["sarga.project.json", "settings.gradle.kts", "settings.gradle"].includes(file.name))) return;
        if (directory !== project && (await stat(join(directory, "src/main/storyboards/library.yaml")).catch(error => {
            if (error.code !== "ENOENT") throw error;
            return undefined;
        }))?.isFile()) owners.push(directory);
        for (const file of files) {
            if (file.isDirectory() && !file.name.startsWith(".") && !ignoredFolders.has(file.name)) {
                await visit(join(directory, file.name));
            }
        }
    }
    await visit(project);
    return owners.sort();
}
