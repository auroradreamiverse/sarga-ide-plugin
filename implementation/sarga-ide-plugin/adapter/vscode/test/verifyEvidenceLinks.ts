import { strict as assert } from "node:assert";
import { join } from "node:path";
import * as vscode from "vscode";
import { serverCommand } from "../src/PackagedServers";
import { ReadOnlyViews, escapeHtml } from "../src/ReadOnlyViews";

export async function verifyEvidenceLinks(context: vscode.ExtensionContext, root: vscode.Uri): Promise<void> {
    const file = vscode.Uri.joinPath(root, "scene outputs", "Course.blend");
    const lines = [
        `Project output ${file.toString()}`,
        "External file authority file://other-machine/share/Course.blend",
        "Other scheme https://example.invalid/course-output",
    ];
    const views = new ReadOnlyViews();
    try {
        await views.open("Reviewed native output", lines.join("\n"));
        const document = vscode.window.activeTextEditor?.document;
        assert.ok(document && document.uri.scheme === "sarga-evidence");
        const links = await vscode.commands.executeCommand<vscode.DocumentLink[]>("vscode.executeLinkProvider", document.uri);
        const output = links.find(link => link.target?.toString() === file.toString());
        assert.ok(output, "The reviewed local output should be navigable.");
        assert.equal(document.getText(output.range), file.toString());
        assert.equal(escapeHtml(`<Unreal> & "Blender" 'Course'`), "&lt;Unreal&gt; &amp; &quot;Blender&quot; &#39;Course&#39;");

        const home = process.env.JAVA_HOME;
        try {
            delete process.env.JAVA_HOME;
            const launch = serverCommand(context, "language-server", [file.fsPath]);
            assert.equal(launch.command, process.platform === "win32" ? "java.exe" : "java");
            assert.deepEqual(launch.args, ["-cp", context.asAbsolutePath(join("servers", "language-server", "lib", "*")),
                "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain", file.fsPath]);
        } finally {
            if (home !== undefined) process.env.JAVA_HOME = home;
        }
    } finally {
        await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
        views.dispose();
    }
}
