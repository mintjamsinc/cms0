#!/usr/bin/env node
// Builds the bundled packages: one package ZIP per app listed in
// packages/bundled.json, from the app's folder under packages/ (the manifest,
// the server side, the provisioning) and the app as the Webtop build left it
// (webtop/dist/webtop/apps/<app>/). See documents/packages.md,
// "Bundled packages".
//
// Usage:
//   node scripts/build-bundled-packages.mjs [options] [folder ...]
//
//   -w, --webtop-dist DIR  the built Webtop (default: webtop/dist/webtop); it
//                          must be a production build (npm run build:prod)
//   -o, --out DIR          where the ZIPs are written (default: build/packages)
//   --release              record the contents of each version built here as
//                          released, in packages/released.json
//   folder ...             the packages to build, by their folder under
//                          packages/; every package when none is given
//
// An entry of bundled.json with "catalog": false is a package the image
// installs and no catalog offers (an app of the platform itself). It is built
// and checked like the others; the output marks it "bundled only", and the
// list of ZIPs for the catalog printed at the end leaves it out.
//
// The build stops when a package
//   - has no id, version or requires.platform in its manifest, or one of them
//     is malformed;
//   - is for the system workspace only (requires.workspace: system) but its
//     entry in bundled.json does not say "workspaces": "system";
//   - has the version of a released package but other contents (raise the
//     version), or a version older than one already released.
// "Contents" are the files of the ZIP, byte for byte. The Webtop build stamps
// an app's files with a value made from the app's own contents
// (webtop/scripts/stamp-apps.mjs), not with the stamp of the Webtop's files,
// so a rebuild of unchanged sources has the same contents, and so does a
// build after a change of the Webtop alone.
//
// Each package gets a LICENSE.md made here: the package's own license (MIT,
// the repository's LICENSE), then every third-party package bundled into its
// apps and every file shipped beside them, with the full license texts
// (webtop/scripts/third-party-licenses.mjs reads them from the build's source
// maps and webtop/node_modules).
//
// The ZIP itself is deterministic: entries in path order, no folder entries,
// one fixed timestamp.
//
// Beside the ZIPs the build writes PACKAGES, the list the image carries with
// them: one line per package of packages/bundled.json, in its order,
//   <id> <version> <sha256 of the ZIP> <workspaces>
// where workspaces is the entry's "workspaces" (default "all": every
// workspace) or the name of the one workspace the package goes into. It is
// written only when every package has its ZIP in the output folder.
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { basename, dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { deflateRawSync } from 'node:zlib';
import { packageLicense } from '../webtop/scripts/third-party-licenses.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const packagesDir = join(root, 'packages');
const releasedPath = join(packagesDir, 'released.json');
// The stamp token as the Webtop's rollup config leaves it in an app's files.
const UNSTAMPED = Buffer.from('__BUILD_VERSION__', 'latin1');

// ---- arguments ----

let webtopDist = join(root, 'webtop', 'dist', 'webtop');
let outDir = join(root, 'build', 'packages');
let release = false;
const selected = [];
const args = process.argv.slice(2);
for (let i = 0; i < args.length; i++) {
	const a = args[i];
	if (a === '-w' || a === '--webtop-dist') webtopDist = resolve(args[++i] ?? fail('--webtop-dist needs a folder'));
	else if (a === '-o' || a === '--out') outDir = resolve(args[++i] ?? fail('--out needs a folder'));
	else if (a === '--release') release = true;
	else if (a === '-h' || a === '--help') { usage(); process.exit(0); }
	else if (a.startsWith('-')) fail(`Unknown option: ${a}`);
	else selected.push(a);
}

const index = JSON.parse(readFileSync(join(packagesDir, 'bundled.json'), 'utf8'));
const known = index.packages.map(p => p.folder);
const unknown = selected.filter(f => !known.includes(f));
if (unknown.length) fail(`Unknown package folder(s): ${unknown.join(', ')}\nKnown: ${known.join(', ')}`);
const targets = index.packages.filter(p => !selected.length || selected.includes(p.folder));

if (!existsSync(join(webtopDist, 'webtop.js'))) {
	fail(`No built Webtop at ${webtopDist}. Build it first (cd webtop && npm run build:prod).`);
}

const released = JSON.parse(readFileSync(releasedPath, 'utf8'));

// ---- build ----

// Runs at the end of the module, once the classes and tables below exist.
function main() {
	mkdirSync(outDir, { recursive: true });
	const problems = [];
	const built = [];
	for (const pkg of targets) {
		try {
			built.push(buildPackage(pkg));
		} catch (ex) {
			if (!(ex instanceof PackageProblem)) throw ex;
			problems.push(`${pkg.folder}: ${ex.message}`);
		}
	}

	for (const b of built) {
		const size = (b.size / 1024 / 1024).toFixed(1);
		const license = (b.licenseSize / 1024).toFixed(0);
		const where = b.catalog ? '' : ', bundled only';
		console.log(`OK: ${relative(root, b.archive)}  ${b.files} files, ${size} MiB, LICENSE.md ${license} KiB, ${b.status}${where}, contents ${b.digest.slice(0, 12)}`);
	}
	if (problems.length) {
		console.error(`\nERROR: ${problems.length} package(s) not built:`);
		for (const p of problems) console.error(`  ${p}`);
		process.exit(1);
	}
	const forCatalog = built.filter(b => b.catalog).map(b => basename(b.archive));
	console.log(`\nFor the catalog (${forCatalog.length}): ${forCatalog.join(' ') || 'none'}`);

	if (release) {
		let added = 0;
		for (const b of built) {
			const versions = released[b.id] ??= {};
			if (!versions[b.version]) {
				versions[b.version] = b.digest;
				added++;
			}
		}
		writeFileSync(releasedPath, stableJson(released));
		console.log(`\nReleased: ${added} new version(s) recorded in ${relative(root, releasedPath)}`);
	}

	writePackagesList();
}

// Writes PACKAGES from the ZIPs in the output folder, one per package of
// bundled.json; leaves it out (and removes an old one) when a ZIP is missing.
function writePackagesList() {
	const listPath = join(outDir, 'PACKAGES');
	const lines = [];
	const missing = [];
	for (const pkg of index.packages) {
		const manifest = readManifest(readText(join(packagesDir, pkg.folder, 'package.yml')));
		const archive = join(outDir, `${manifest.id}-${manifest.version}.zip`);
		if (!existsSync(archive)) {
			missing.push(`${manifest.id}-${manifest.version}.zip`);
			continue;
		}
		const sha256 = createHash('sha256').update(readFileSync(archive)).digest('hex');
		const workspaces = pkg.workspaces ?? 'all';
		if (!/^[A-Za-z0-9_.-]+$/.test(workspaces)) fail(`packages/bundled.json: "${workspaces}" is not a workspace name (${pkg.folder})`);
		lines.push(`${manifest.id} ${manifest.version} ${sha256} ${workspaces}`);
	}
	if (missing.length) {
		if (existsSync(listPath)) rmSync(listPath);
		console.log(`\nPACKAGES not written; missing in ${relative(root, outDir)}: ${missing.join(', ')}`);
		return;
	}
	writeFileSync(listPath, lines.join('\n') + '\n');
	console.log(`\nWrote ${relative(root, listPath)} (${lines.length} packages)`);
}

// ---- one package ----

function buildPackage(pkg) {
	const folder = join(packagesDir, pkg.folder);
	const manifestText = readText(join(folder, 'package.yml'));
	const manifest = readManifest(manifestText);

	if (!manifest.id) throw new PackageProblem('package.yml has no id');
	if (!/^[a-z0-9]+([.-][a-z0-9]+)*$/.test(manifest.id) || manifest.id.length > 128) {
		throw new PackageProblem(`id "${manifest.id}" is not a package id`);
	}
	if (!manifest.version) throw new PackageProblem('package.yml has no version');
	const version = Semver.tryParse(manifest.version);
	if (!version) throw new PackageProblem(`version "${manifest.version}" is not a semantic version`);
	if (!manifest.platform) {
		throw new PackageProblem('package.yml has no requires.platform: a bundled app depends on the Webtop it was built against, so the manifest names the platform it needs');
	}
	if (!Semver.isValidConstraint(manifest.platform)) {
		throw new PackageProblem(`requires.platform "${manifest.platform}" is not a version constraint`);
	}
	if (pkg.catalog !== undefined && typeof pkg.catalog !== 'boolean') {
		throw new PackageProblem(`"catalog" in packages/bundled.json is true or false, not ${JSON.stringify(pkg.catalog)}`);
	}
	if (manifest.workspace && manifest.workspace !== 'system') {
		throw new PackageProblem(`requires.workspace "${manifest.workspace}" is not "system", the only value there is`);
	}
	if (manifest.workspace === 'system' && pkg.workspaces !== 'system') {
		throw new PackageProblem('package.yml says requires.workspace: system, so its entry in packages/bundled.json must say "workspaces": "system" (every other workspace refuses the package)');
	}

	// The entries of the ZIP, by entry name: a file to read, or the bytes.
	const entries = new Map();
	const add = (name, source) => {
		if (entries.has(name)) throw new PackageProblem(`${name} is placed twice`);
		entries.set(name, source);
	};

	add('package.yml', join(folder, 'package.yml'));
	if (existsSync(join(folder, 'LICENSE.md'))) {
		throw new PackageProblem(`packages/${pkg.folder}/LICENSE.md is made by the build; remove it`);
	}
	for (const file of listFiles(join(folder, 'deploy'))) {
		add(`deploy/${toEntry(relative(join(folder, 'deploy'), file))}`, file);
	}
	for (const file of listFiles(join(folder, 'provisioning'), false)) {
		if (/\.ya?ml$/.test(file)) add(`provisioning/${toEntry(relative(join(folder, 'provisioning'), file))}`, file);
	}
	for (const file of listFiles(join(folder, 'images'))) {
		add(`images/${toEntry(relative(join(folder, 'images'), file))}`, file);
	}

	for (const app of pkg.webtopApps) {
		const appDir = join(webtopDist, 'apps', app);
		if (!existsSync(join(appDir, 'app.yml'))) throw new PackageProblem(`the Webtop build has no app ${app} (${relative(root, appDir)})`);
		const appJs = join(appDir, 'app.js');
		if (existsSync(appJs) && readFileSync(appJs, 'latin1').includes('sourceMappingURL=data:')) {
			throw new PackageProblem(`${app} is a development build; build the Webtop with npm run build:prod`);
		}
		for (const file of listFiles(appDir)) {
			// rollup on its own leaves the stamp token for webtop/scripts/build.mjs.
			if (readFileSync(file).includes(UNSTAMPED)) {
				throw new PackageProblem(`${relative(root, file)} carries no build stamp; build the Webtop with npm run build:prod`);
			}
			add(`deploy/usr/share/webtop/apps/${app}/${toEntry(relative(appDir, file))}`, file);
		}
	}

	// The icon the manifest names, from the first app, unless the package
	// brings its own.
	if (!entries.has('images/icon.svg')) {
		const icon = join(webtopDist, 'apps', pkg.webtopApps[0], 'assets', 'icons', 'icon.svg');
		if (existsSync(icon)) add('images/icon.svg', icon);
	}

	// The license text.
	let license;
	try {
		license = packageLicense({
			title: manifest.title || manifest.id,
			id: manifest.id,
			apps: pkg.webtopApps,
			distDir: webtopDist,
			entryOf: path => `deploy/usr/share/webtop/${path}`,
		});
	} catch (ex) {
		throw new PackageProblem(`LICENSE.md: ${ex.message}`);
	}
	const licenseBytes = Buffer.from(license, 'utf8');
	if (licenseBytes.length > 1024 * 1024) {
		throw new PackageProblem(`LICENSE.md is ${licenseBytes.length} bytes, more than the 1 MiB a package may carry`);
	}
	add('LICENSE.md', licenseBytes);

	const names = [...entries.keys()].sort();
	const contents = names.map(name => {
		const source = entries.get(name);
		return { name, data: Buffer.isBuffer(source) ? source : readFileSync(source) };
	});

	// The digest the version check compares: every entry, as it is.
	const lines = contents.map(({ name, data }) => `${sha256(data)}  ${name}\n`);
	const digest = sha256(Buffer.from(lines.join(''), 'utf8'));

	// The version check.
	const versions = released[manifest.id] ?? {};
	let status;
	if (versions[manifest.version]) {
		if (versions[manifest.version] !== digest) {
			throw new PackageProblem(`${manifest.id} ${manifest.version} was released with other contents; raise the version in packages/${pkg.folder}/package.yml`);
		}
		status = `${manifest.version}, as released`;
	} else {
		const newer = Object.keys(versions).filter(v => Semver.tryParse(v) && Semver.parse(v).compareTo(version) > 0);
		if (newer.length) {
			throw new PackageProblem(`${manifest.id} ${manifest.version} is older than the released ${newer.sort().join(', ')}`);
		}
		status = `${manifest.version}, not released yet`;
	}

	// The ZIP.
	for (const old of readdirSync(outDir)) {
		if (old.startsWith(`${manifest.id}-`) && old.endsWith('.zip') && Semver.tryParse(old.slice(manifest.id.length + 1, -4))) {
			rmSync(join(outDir, old));
		}
	}
	const archive = join(outDir, `${manifest.id}-${manifest.version}.zip`);
	const zip = writeZip(contents);
	writeFileSync(archive, zip);

	return { id: manifest.id, version: manifest.version, digest, archive, files: contents.length, size: zip.length, licenseSize: licenseBytes.length, status, catalog: pkg.catalog !== false };
}

// ---- manifest ----

// Reads the values the build needs from package.yml: the top-level id,
// version and title, and requires.platform and requires.workspace. The
// installer reads the whole manifest; this only has to find these, in the
// layout the package.yml files here use (top-level keys, "platform" and
// "workspace" indented under "requires").
function readManifest(text) {
	const result = { id: null, version: null, title: null, platform: null, workspace: null };
	let inRequires = false;
	for (const line of text.split(/\r?\n/)) {
		if (/^\s*(#.*)?$/.test(line)) continue;
		const top = /^([A-Za-z][\w-]*):\s*(.*)$/.exec(line);
		if (top) {
			inRequires = top[1] === 'requires';
			if (top[1] === 'id') result.id = scalar(top[2]);
			if (top[1] === 'version') result.version = scalar(top[2]);
			if (top[1] === 'title') result.title = scalar(top[2]);
			continue;
		}
		const nested = /^\s+([A-Za-z][\w-]*):\s*(.*)$/.exec(line);
		if (inRequires && nested && nested[1] === 'platform') result.platform = scalar(nested[2]);
		if (inRequires && nested && nested[1] === 'workspace') result.workspace = scalar(nested[2]);
	}
	return result;
}

function scalar(value) {
	let v = value.replace(/\s+#.*$/, '').trim();
	if ((v.startsWith('"') && v.endsWith('"')) || (v.startsWith("'") && v.endsWith("'"))) v = v.slice(1, -1);
	return v || null;
}

// ---- semantic versions (the rules of the installer's Semver) ----

class Semver {
	constructor(numbers, pre) {
		this.numbers = numbers;
		this.pre = pre;
	}

	static parse(text) {
		let s = String(text).trim();
		if (/^[vV]/.test(s)) s = s.slice(1);
		const plus = s.indexOf('+');
		if (plus >= 0) s = s.slice(0, plus);
		let pre = [];
		const dash = s.indexOf('-');
		if (dash >= 0) {
			const p = s.slice(dash + 1);
			s = s.slice(0, dash);
			if (!p) throw new Error(`Invalid version: ${text}`);
			pre = p.split('.');
			if (pre.some(id => !/^[A-Za-z0-9-]+$/.test(id))) throw new Error(`Invalid version: ${text}`);
		}
		const parts = s.split('.');
		if (!s || parts.length > 3 || parts.some(p => !/^\d{1,9}$/.test(p))) throw new Error(`Invalid version: ${text}`);
		const numbers = [0, 0, 0];
		parts.forEach((p, i) => { numbers[i] = Number(p); });
		return new Semver(numbers, pre);
	}

	static tryParse(text) {
		try { return Semver.parse(text); } catch { return null; }
	}

	compareTo(other) {
		for (let i = 0; i < 3; i++) {
			if (this.numbers[i] !== other.numbers[i]) return this.numbers[i] < other.numbers[i] ? -1 : 1;
		}
		if (!this.pre.length || !other.pre.length) return Math.sign(other.pre.length - this.pre.length);
		for (let i = 0; i < Math.min(this.pre.length, other.pre.length); i++) {
			const a = this.pre[i], b = other.pre[i];
			const na = /^\d+$/.test(a), nb = /^\d+$/.test(b);
			let c;
			if (na && nb) c = Math.sign(Number(a) - Number(b));
			else if (na) c = -1;
			else if (nb) c = 1;
			else c = a < b ? -1 : a > b ? 1 : 0;
			if (c) return c;
		}
		return Math.sign(this.pre.length - other.pre.length);
	}

	static isValidConstraint(constraint) {
		const s = String(constraint).trim();
		if (!s || s === '*') return true;
		return s.split(/[\s,]+/).filter(Boolean).every(token => {
			const op = ['>=', '<=', '==', '!=', '>', '<', '='].find(o => token.startsWith(o)) ?? '';
			return Semver.tryParse(token.slice(op.length)) !== null;
		});
	}
}

// ---- files ----

function listFiles(dir, recursive = true) {
	if (!existsSync(dir)) return [];
	const out = [];
	for (const name of readdirSync(dir).sort()) {
		if (name.startsWith('.')) continue;
		const path = join(dir, name);
		if (statSync(path).isDirectory()) {
			if (recursive) out.push(...listFiles(path));
		} else {
			out.push(path);
		}
	}
	return out;
}

function toEntry(path) {
	return path.split(sep).join('/');
}

function readText(path) {
	if (!existsSync(path)) throw new PackageProblem(`no ${relative(root, path)}`);
	return readFileSync(path, 'utf8');
}

function sha256(data) {
	return createHash('sha256').update(data).digest('hex');
}

function stableJson(value) {
	const sort = v => (v && typeof v === 'object' && !Array.isArray(v))
		? Object.fromEntries(Object.keys(v).sort().map(k => [k, sort(v[k])]))
		: v;
	return JSON.stringify(sort(value), null, '\t') + '\n';
}

// ---- ZIP ----

// A plain ZIP (no ZIP64: a package is far below 4 GiB and 65,535 entries):
// UTF-8 names, DOS time 1980-01-01 00:00 on every entry, deflated unless
// deflating does not make the entry smaller.
function writeZip(contents) {
	const DOS_TIME = 0;
	const DOS_DATE = (0 << 9) | (1 << 5) | 1;
	const UTF8 = 0x0800;
	const locals = [];
	const centrals = [];
	let offset = 0;
	for (const { name, data } of contents) {
		const nameBytes = Buffer.from(name, 'utf8');
		const crc = crc32(data);
		const deflated = deflateRawSync(data, { level: 9 });
		const stored = deflated.length >= data.length;
		const body = stored ? data : deflated;
		const method = stored ? 0 : 8;

		const local = Buffer.alloc(30);
		local.writeUInt32LE(0x04034b50, 0);
		local.writeUInt16LE(20, 4);
		local.writeUInt16LE(UTF8, 6);
		local.writeUInt16LE(method, 8);
		local.writeUInt16LE(DOS_TIME, 10);
		local.writeUInt16LE(DOS_DATE, 12);
		local.writeUInt32LE(crc, 14);
		local.writeUInt32LE(body.length, 18);
		local.writeUInt32LE(data.length, 22);
		local.writeUInt16LE(nameBytes.length, 26);
		local.writeUInt16LE(0, 28);
		locals.push(local, nameBytes, body);

		const central = Buffer.alloc(46);
		central.writeUInt32LE(0x02014b50, 0);
		central.writeUInt16LE(20, 4);
		central.writeUInt16LE(20, 6);
		central.writeUInt16LE(UTF8, 8);
		central.writeUInt16LE(method, 10);
		central.writeUInt16LE(DOS_TIME, 12);
		central.writeUInt16LE(DOS_DATE, 14);
		central.writeUInt32LE(crc, 16);
		central.writeUInt32LE(body.length, 20);
		central.writeUInt32LE(data.length, 24);
		central.writeUInt16LE(nameBytes.length, 28);
		central.writeUInt32LE(offset, 42);
		centrals.push(central, nameBytes);

		offset += local.length + nameBytes.length + body.length;
	}
	const centralSize = centrals.reduce((n, b) => n + b.length, 0);
	const end = Buffer.alloc(22);
	end.writeUInt32LE(0x06054b50, 0);
	end.writeUInt16LE(contents.length, 8);
	end.writeUInt16LE(contents.length, 10);
	end.writeUInt32LE(centralSize, 12);
	end.writeUInt32LE(offset, 16);
	return Buffer.concat([...locals, ...centrals, end]);
}

const CRC_TABLE = (() => {
	const t = new Uint32Array(256);
	for (let n = 0; n < 256; n++) {
		let c = n;
		for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
		t[n] = c >>> 0;
	}
	return t;
})();

function crc32(data) {
	let c = 0xffffffff;
	for (let i = 0; i < data.length; i++) c = CRC_TABLE[(c ^ data[i]) & 0xff] ^ (c >>> 8);
	return (c ^ 0xffffffff) >>> 0;
}

// ---- errors ----

class PackageProblem extends Error {}

function usage() {
	console.log(`Usage: node scripts/build-bundled-packages.mjs [options] [folder ...]
  -w, --webtop-dist DIR  The built Webtop, a production build (default: webtop/dist/webtop).
  -o, --out DIR          Where to write the ZIPs (default: build/packages).
  --release              Record the versions built as released, in packages/released.json.
  -h, --help             Show this help.

Builds the packages listed in packages/bundled.json (all, or the folders named).`);
}

function fail(message) {
	console.error(`ERROR: ${message}`);
	process.exit(1);
}

main();
