import { createHash } from "node:crypto";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";

const [catalogueRoot, destination] = process.argv.slice(2);
if (!catalogueRoot || !destination) {
    throw new Error("Provide the validated catalogue directory and grammar output directory.");
}

const manifest = JSON.parse(await readFile(join(catalogueRoot, "catalogue-manifest.json"), "utf8"));
if (manifest.schemaVersion !== 2) throw new Error("Unsupported Sarga catalogue bundle.");

const grammars = new Map();
for (const dialect of ["kotlin", "java"]) {
    const file = `catalogue-${dialect}.json`;
    const entry = manifest.dialects?.[dialect];
    if (entry?.file !== file) throw new Error(`The manifest does not declare ${file}.`);
    const bytes = await readFile(join(catalogueRoot, file));
    if (createHash("sha256").update(bytes).digest("hex") !== entry.sha256) {
        throw new Error(`Catalogue digest mismatch for ${dialect}.`);
    }
    const catalogue = JSON.parse(bytes.toString("utf8"));
    const grammar = catalogue.highlighting?.grammar;
    if (catalogue.schemaVersion !== manifest.schemaVersion || catalogue.dialect !== dialect ||
        grammar?.scopeName !== `source.sarga.${dialect}` || !Array.isArray(grammar.patterns)) {
        throw new Error(`Invalid generated grammar for ${dialect}.`);
    }
    grammars.set(dialect, grammar);
}

await mkdir(destination, { recursive: true });
for (const [dialect, grammar] of grammars) {
    await writeFile(join(destination, `sarga-${dialect}.tmLanguage.json`), JSON.stringify(grammar, null, 2) + "\n");
}
