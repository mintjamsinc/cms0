#!/usr/bin/env node
// Checks that the two copies of the memo document make the same document.
//
// The memo document (what a memo can hold and how it is stored) is defined
// twice: in src/webtop/lib/memo-document.ts, which the embeddable editor
// wt-memo.esm.js is built from, and in src/webtop/apps/memo/memo-document.ts,
// the Memo app's copy (the app carries its own Tiptap, and Tiptap extensions
// work only with the Tiptap they were made with). A memo written by one must
// read the same in the other, so this script builds the schema of each copy
// and fails when they differ: a node or mark added, removed or renamed, an
// attribute or its default changed, a content rule changed, an extension's
// options changed (heading levels, say, which the schema does not show), or
// the file format (MIME type, format version) changed in one copy only.
//
// The comparison is of what the document is, not of the source text: the two
// files may differ in comments and in code that does not change the schema.
//
// Usage: node scripts/check-memo-document.mjs   (exit 1 when they differ)
import { build } from 'esbuild';
import { mkdirSync, rmSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const COPIES = {
	webtop: 'src/webtop/lib/memo-document.ts',
	memo: 'src/webtop/apps/memo/memo-document.ts',
};
// Inside node_modules, so that the bundles' imports of @tiptap/* resolve to
// the project's packages, the same for both copies.
const OUT = join(root, 'node_modules', '.cache', 'check-memo-document');

export async function checkMemoDocument() {
	rmSync(OUT, { recursive: true, force: true });
	mkdirSync(OUT, { recursive: true });
	try {
		const { getSchema } = await import(pathToFileURL(join(root, 'node_modules', '@tiptap', 'core', 'dist', 'index.js')).href);
		const described = {};
		for (const [name, source] of Object.entries(COPIES)) {
			const outfile = join(OUT, `${name}.mjs`);
			await build({
				entryPoints: [join(root, source)],
				outfile,
				bundle: true,
				format: 'esm',
				platform: 'neutral',
				packages: 'external',
				logLevel: 'silent',
			});
			const mod = await import(pathToFileURL(outfile).href);
			described[name] = describe(mod, getSchema);
		}
		return differences(described.webtop, described.memo, '');
	} finally {
		rmSync(OUT, { recursive: true, force: true });
	}
}

/** What a copy makes: the file format, its extensions' options and every node and mark of the schema, as plain data. */
function describe(mod, getSchema) {
	const extensions = mod.memoDocumentExtensions();
	const schema = getSchema(extensions);
	const attrs = (spec) => Object.fromEntries(Object.entries(spec.attrs || {})
		.map(([k, v]) => [k, 'default' in v ? { default: v.default } : { required: true }]));
	const nodes = {};
	schema.spec.nodes.forEach((name, spec) => {
		nodes[name] = {
			content: spec.content ?? null, group: spec.group ?? null, inline: !!spec.inline,
			atom: !!spec.atom, marks: spec.marks ?? null, defining: !!spec.defining,
			isolating: !!spec.isolating, code: !!spec.code, attrs: attrs(spec),
		};
	});
	const marks = {};
	schema.spec.marks.forEach((name, spec) => {
		marks[name] = {
			inclusive: spec.inclusive ?? null, excludes: spec.excludes ?? null,
			group: spec.group ?? null, spanning: spec.spanning ?? null, attrs: attrs(spec),
		};
	});
	return {
		format: { mime: mod.MEMO_MIME, extension: mod.MEMO_EXTENSION, version: mod.MEMO_FORMAT_VERSION },
		// Options as JSON: functions (labels, renderers) are left out.
		extensions: Object.fromEntries(extensions.map((e) => [e.name, JSON.parse(JSON.stringify(e.options ?? {}))])),
		topNode: schema.spec.topNode ?? 'doc',
		nodes,
		marks,
	};
}

/** The paths at which a and b differ, as "path: webtop … / memo …" lines. */
function differences(a, b, path) {
	if (a !== null && b !== null && typeof a === 'object' && typeof b === 'object') {
		const keys = [...new Set([...Object.keys(a), ...Object.keys(b)])];
		return keys.flatMap((k) => differences(a[k], b[k], path ? `${path}.${k}` : k));
	}
	return JSON.stringify(a) === JSON.stringify(b) ? []
		: [`${path}: ${COPIES.webtop} has ${JSON.stringify(a)}, ${COPIES.memo} has ${JSON.stringify(b)}`];
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
	const diffs = await checkMemoDocument();
	if (diffs.length) {
		console.error(`The two memo documents differ:\n  ${diffs.join('\n  ')}`);
		process.exit(1);
	}
	console.log('The two memo documents are the same.');
}
