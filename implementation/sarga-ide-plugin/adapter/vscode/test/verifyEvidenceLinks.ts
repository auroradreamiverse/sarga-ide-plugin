import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { ReadOnlyViews, escapeHtml } from "../src/ReadOnlyViews";

export async function verifyEvidenceLinks(root: vscode.Uri): Promise<void> {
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
    } finally {
        await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
        views.dispose();
    }
}
