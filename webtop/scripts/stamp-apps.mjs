// An app's cache-busting stamp, made from the app's own files.
//
// The app targets of rollup.config.js leave the __BUILD_VERSION__ token in
// the files they write to dist/webtop/apps/<folder>/. stampApp() then takes
// the sha256 of the folder as built (every file's path and bytes, the token
// still in them) and replaces the token in every file with its first 12 hex
// digits. So the value changes exactly when the app's files do, and an app
// whose sources did not change is built to the same bytes as before: a build
// of the Webtop alone leaves every app, and every app package, as it was.
import { createHash } from 'node:crypto';
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, relative, sep } from 'node:path';

const TOKEN = Buffer.from('__BUILD_VERSION__', 'latin1');

// Stamp one app folder; returns the value, or null when no file carries the
// token (nothing to replace, and the folder is left untouched).
export function stampApp(folder) {
	const files = listFiles(folder).map((path) => ({
		name: relative(folder, path).split(sep).join('/'),
		path,
		bytes: readFileSync(path),
	}));
	files.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));

	const hash = createHash('sha256');
	for (const f of files) {
		hash.update(`${f.name}\0${f.bytes.length}\0`);
		hash.update(f.bytes);
	}
	const value = hash.digest('hex').slice(0, 12);

	let stamped = 0;
	for (const f of files) {
		if (f.bytes.indexOf(TOKEN) < 0) continue;
		writeFileSync(f.path, replaceAll(f.bytes, TOKEN, Buffer.from(value, 'latin1')));
		stamped++;
	}
	return stamped ? value : null;
}

function listFiles(dir) {
	const out = [];
	for (const entry of readdirSync(dir, { withFileTypes: true })) {
		const path = join(dir, entry.name);
		if (entry.isDirectory()) out.push(...listFiles(path));
		else if (entry.isFile()) out.push(path);
	}
	return out;
}

// The token is ASCII, so replacing it byte for byte is safe in UTF-8 text.
function replaceAll(bytes, token, value) {
	const parts = [];
	let from = 0;
	for (let at = bytes.indexOf(token, from); at >= 0; at = bytes.indexOf(token, from)) {
		parts.push(bytes.subarray(from, at), value);
		from = at + token.length;
	}
	parts.push(bytes.subarray(from));
	return Buffer.concat(parts);
}
