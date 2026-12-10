// What the Webtop runtime serves to the apps, read from the apps' sources.
//
// An app does not carry the Webtop's own code. Its build leaves every import
// of a module outside the app's folder (src/webtop/services/..., ui/...,
// lib/...) and of ichigo.js (SHARED_PACKAGES) out of
// app.js, under a name the import map of runtime/boot.js resolves at run time:
//
//   ../../services/webtop-service.js   ->  @webtop/runtime/services/webtop-service.js
//   @mintjamsinc/ichigojs              ->  @mintjamsinc/ichigojs
//
// The runtime target builds one entry for each such module and library, so
// this list and the apps' imports cannot drift apart: both come from here.
//
// The runtime serves the Webtop and ichigo.js only: the wt-* components are
// defined with the runtime's ichigo.js, so an app must use that one. Every
// other library (CodeMirror, Tiptap, ...) is the app's own, bundled into the
// app, and the runtime hands no object of such a library to an app nor takes
// one from it: an editor extension works only with the copy of the editor it
// was made with. Where the runtime uses one of these libraries itself
// (wt-inspector's CodeMirror), its copy stays inside the runtime.
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, posix, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const SRC = join(root, 'src', 'webtop');
const APPS = join(SRC, 'apps');

/** The import name of a runtime module, for its path under src/webtop without the extension. */
export const RUNTIME_PREFIX = '@webtop/runtime/';

/** Libraries the runtime shares with the apps (see above): ichigo.js only. */
export const SHARED_PACKAGES = /^@mintjamsinc\/ichigojs$/;

/** The file under runtime/ that serves a shared library: npm/<name with @ dropped and / as __>.js. */
export function packageFile(spec) {
	return `npm/${spec.replace(/^@/, '').replaceAll('/', '__')}`;
}

const IMPORT = /\b(?:import|export)\s+(?:type\s+)?(?:[\w*{}\s,$]+?\s+from\s+)?["']([^"']+)["']|\bimport\s*\(\s*["']([^"']+)["']\s*\)/g;

function listTs(dir) {
	const out = [];
	for (const name of readdirSync(dir)) {
		const path = join(dir, name);
		if (statSync(path).isDirectory()) out.push(...listTs(path));
		else if (name.endsWith('.ts') && !name.endsWith('.d.ts')) out.push(path);
	}
	return out;
}

/**
 * The module of src/webtop that a relative import from `importer` names, as
 * its path under src/webtop without the extension, when it lies outside the
 * apps; otherwise null.
 */
export function runtimeModuleOf(source, importer) {
	if (!source.startsWith('.') || !importer) return null;
	const file = resolve(dirname(importer), source).replace(/\.js$/, '.ts');
	const rel = relative(SRC, file);
	if (rel.startsWith('..') || rel.split(sep)[0] === 'apps') return null;
	if (!existsSync(file)) return null;
	return rel.split(sep).join(posix.sep).replace(/\.ts$/, '');
}

let scanned;

/** { modules: [...paths under src/webtop], packages: [...shared library specifiers] } the apps import. */
export function runtimeModules() {
	if (scanned) return scanned;
	const modules = new Set();
	const packages = new Set();
	for (const file of listTs(APPS)) {
		const text = readFileSync(file, 'utf8');
		for (const m of text.matchAll(IMPORT)) {
			const source = m[1] ?? m[2];
			if (SHARED_PACKAGES.test(source)) {
				packages.add(source);
				continue;
			}
			const mod = runtimeModuleOf(source, file);
			if (mod) modules.add(mod);
		}
	}
	scanned = { modules: [...modules].sort(), packages: [...packages].sort() };
	return scanned;
}
