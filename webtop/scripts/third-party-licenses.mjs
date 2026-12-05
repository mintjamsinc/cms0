#!/usr/bin/env node
// The third-party software in the built Webtop, read from what a production
// build contains rather than from package.json: the source maps of the built
// bundles (dist/webtop/**/*.js.map) name every node_modules package whose
// code went into a bundle, and each package's own folder gives its version,
// license and license text.
//
// Two uses:
//
//   node scripts/third-party-licenses.mjs
//       (in webtop/, after npm run build:prod) writes THIRD_PARTY_LICENSES.md,
//       the list for the whole Webtop.
//
//   import { packageLicense } from './third-party-licenses.mjs'
//       the LICENSE.md of a bundled package: its own license, then every
//       third-party package bundled into its apps and every file shipped
//       beside them, each with its full license text
//       (scripts/build-bundled-packages.mjs at the repository root).
import { existsSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { basename, dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const webtopRoot = resolve(here, '..');
const repoRoot = resolve(webtopRoot, '..');

// Files an app ships beside its scripts that come from a package: the folder
// under the app and the packages its files come from (the first one owns the
// license file copied into the folder). Every license file found in the
// folder goes into the app's LICENSE.md.
const SHIPPED_BESIDE_APPS = [
	{ app: 'pdf-viewer', folder: 'vendor/pdfjs', packages: ['pdfjs-dist'] },
	{
		app: 'sheet', folder: 'vendor/univer',
		packages: ['@univerjs/preset-sheets-core', '@univerjs/preset-sheets-sort', '@univerjs/preset-sheets-filter', '@univerjs/preset-sheets-find-replace'],
	},
];

// The license texts used when a package ships none: the standard text of
// its license, with the copyright its package.json names.
const LICENSE_TEMPLATES = { 'MIT': 'MIT.txt', 'ISC': 'ISC.txt', 'Apache-2.0': 'Apache-2.0.txt' };

// ---- reading the build ----

/** Every *.js.map under dir. */
function sourceMaps(dir) {
	const out = [];
	if (!existsSync(dir)) return out;
	for (const name of readdirSync(dir).sort()) {
		const path = join(dir, name);
		if (statSync(path).isDirectory()) out.push(...sourceMaps(path));
		else if (name.endsWith('.js.map')) out.push(path);
	}
	return out;
}

/**
 * The node_modules packages in the bundles under `dirs` (folders or files of
 * distDir), by package folder: { dir, name, bundles } where bundles are the
 * built scripts, relative to distDir, that contain code of the package.
 */
export function bundledPackages(distDir, dirs = ['.']) {
	const found = new Map();
	for (const d of dirs) {
		for (const map of sourceMaps(join(distDir, d))) {
			let json;
			try { json = JSON.parse(readFileSync(map, 'utf8')); } catch { continue; }
			const bundle = toSlash(relative(distDir, map)).replace(/\.map$/, '');
			for (const source of json.sources || []) {
				const abs = toSlash(resolve(dirname(map), json.sourceRoot || '', source));
				const i = abs.lastIndexOf('/node_modules/');
				if (i < 0) continue;
				const parts = abs.slice(i + '/node_modules/'.length).split('/');
				const name = parts[0].startsWith('@') ? `${parts[0]}/${parts[1]}` : parts[0];
				const dir = `${abs.slice(0, i)}/node_modules/${name}`;
				if (!found.has(dir)) found.set(dir, { dir, name, bundles: new Set() });
				found.get(dir).bundles.add(bundle);
			}
		}
	}
	return [...found.values()].map(p => ({ ...p, ...describe(p.dir, p.name), bundles: [...p.bundles].sort() }));
}

/** Version, license, license files, copyright and source of a package folder. */
function describe(dir, name) {
	let pj = {};
	try { pj = JSON.parse(readFileSync(join(dir, 'package.json'), 'utf8')); } catch { /* reported as '?' */ }
	const license = typeof pj.license === 'string' ? pj.license
		: (pj.license && pj.license.type) || (pj.licenses && pj.licenses.map(l => l.type).join(', ')) || '?';
	const files = existsSync(dir) ? readdirSync(dir).filter(f => /^(licen[cs]e|copying)/i.test(f)).sort() : [];
	const notices = existsSync(dir) ? readdirSync(dir).filter(f => /^notice/i.test(f)).sort() : [];
	return {
		version: pj.version || '?',
		license,
		licenseFiles: files.map(f => join(dir, f)),
		noticeFiles: notices.map(f => join(dir, f)),
		author: personName(pj.author),
		headerCopyright: entryHeaderCopyright(dir, pj),
		source: sourceUrl(pj, name),
	};
}

/**
 * The copyright lines in the comment that opens the package's entry file,
 * for a package whose license text and package.json name no one.
 */
function entryHeaderCopyright(dir, pj) {
	const entry = [pj.module, pj.main, 'index.js'].find(f => typeof f === 'string' && existsSync(join(dir, f)) && statSync(join(dir, f)).isFile());
	if (!entry) return [];
	const head = readFileSync(join(dir, entry), 'utf8').slice(0, 4096);
	const comment = /^\s*\/\*([\s\S]*?)\*\//.exec(head);
	if (!comment) return [];
	return copyrightLines(comment[1].split('\n').map(l => l.replace(/^\s*\*\s?/, '')).join('\n'));
}

function personName(person) {
	if (!person) return null;
	const text = typeof person === 'string' ? person : person.name;
	if (!text) return null;
	return text.replace(/<[^>]*>/g, '').replace(/\([^)]*\)/g, '').replace(/\s+/g, ' ').trim() || null;
}

function sourceUrl(pj, name) {
	let repo = pj.repository;
	let directory = null;
	if (repo && typeof repo === 'object') {
		directory = repo.directory || null;
		repo = repo.url;
	}
	let url = null;
	if (typeof repo === 'string' && repo) {
		url = repo.trim()
			.replace(/^git\+/, '')
			.replace(/^git:\/\//, 'https://')
			.replace(/^ssh:\/\/git@/, 'https://')
			.replace(/^git@([^:]+):/, 'https://$1/')
			.replace(/^github:/, 'https://github.com/')
			.replace(/^gitlab:/, 'https://gitlab.com/')
			.replace(/^bitbucket:/, 'https://bitbucket.org/')
			.replace(/\.git$/, '');
		if (/^[\w.-]+\/[\w.-]+$/.test(url)) url = `https://github.com/${url}`;
		if (directory && /^https:\/\/github\.com\//.test(url)) url = `${url}/tree/HEAD/${directory}`;
	}
	return url || pj.homepage || `https://www.npmjs.com/package/${name}`;
}

/** The copyright lines of a license text. */
function copyrightLines(text) {
	const lines = [];
	for (const raw of text.split('\n')) {
		const line = raw.trim();
		if (!/^(copyright\b|\(c\)|©)/i.test(line)) continue;
		if (/\[yyyy\]|\{yyyy\}|<year>|\[name of copyright owner\]/i.test(line)) continue;
		// Words of the license itself that happen to start a line.
		if (/^copyright\s+(holders?|and|license|notice|owners?|statement|law|or)\b/i.test(line)) continue;
		if (/^\(c\)\s+(you|the|any|if|a|an)\b/i.test(line)) continue;
		if (!lines.includes(line)) lines.push(line);
		if (lines.length === 10) break;
	}
	return lines;
}

function readLicenseText(path) {
	return readFileSync(path, 'utf8').replace(/\r\n?/g, '\n').replace(/^\s*\n/, '').replace(/\s+$/, '');
}

function toSlash(path) {
	return path.split(sep).join('/');
}

function fenced(text) {
	const longest = Math.max(2, ...[...text.matchAll(/`+/g)].map(m => m[0].length));
	const fence = '`'.repeat(longest + 1);
	return `${fence}text\n${text}\n${fence}`;
}

// ---- LICENSE.md of a bundled package ----

/**
 * The LICENSE.md of a bundled package.
 *
 *   title      the package's title (the manifest's)
 *   id         the package id
 *   apps       the Webtop apps it carries (folders under distDir/apps)
 *   distDir    the built Webtop
 *   entryOf    maps a path relative to distDir to the ZIP entry it becomes
 *
 * Throws when a bundled package has no license text and none can be made
 * from its license (an unknown license without a file).
 */
export function packageLicense({ title, id, apps, distDir, entryOf }) {
	const own = readLicenseText(join(repoRoot, 'LICENSE'));
	const ownCopyright = copyrightLines(own);
	const packages = bundledPackages(distDir, apps.map(a => `apps/${a}`));

	// Files shipped beside the apps, attached to the package they come from.
	const shipped = new Map();
	for (const s of SHIPPED_BESIDE_APPS.filter(s => apps.includes(s.app))) {
		const folder = join(distDir, 'apps', s.app, s.folder);
		if (!existsSync(folder)) continue;
		const dir = join(webtopRoot, 'node_modules', s.packages[0]);
		let owner = packages.find(p => p.name === s.packages[0]);
		if (!owner) {
			owner = { dir, name: s.packages[0], bundles: [], ...describe(dir, s.packages[0]) };
			packages.push(owner);
		}
		const licenseFiles = listFiles(folder).filter(f => /^(licen[cs]e|copying|notice)/i.test(basename(f)));
		shipped.set(owner, { folder: `${entryOf(toSlash(relative(distDir, folder)))}/`, from: s.packages, licenseFiles });
	}
	packages.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : a.version < b.version ? -1 : 1));

	const counts = {};
	for (const p of packages) counts[p.license] = (counts[p.license] || 0) + 1;

	const out = [];
	out.push(`# License: ${title}

This file states the terms under which the package \`${id}\` is
distributed: first the license of the package itself, then those of the
third-party software it includes.

## ${title}

${ownCopyright.join('\n')}

${title} is part of MintJams CMS. Its code, including the parts of the
Webtop built into it (its components, services and libraries), is licensed
under the MIT License.

${fenced(own)}

## Third-party software
`);
	if (!packages.length) {
		out.push('\nThe package includes no third-party software.\n');
		return out.join('');
	}
	out.push(`
The app's scripts are built with the npm packages below; the code of each
went into the scripts named under it, unmodified.${shipped.size ? ` Files the package ships
beside the scripts are named under the package they come from.` : ''}

${packages.length} ${packages.length === 1 ? 'package' : 'packages'}: ${Object.keys(counts).sort((a, b) => counts[b] - counts[a] || (a < b ? -1 : 1)).map(k => `${k} ${counts[k]}`).join(', ')}.
`);
	for (const p of packages) {
		const s = shipped.get(p);
		const included = [...p.bundles.map(b => `\`${entryOf(b)}\``)];
		if (s) included.push(`\`${s.folder}\` (files of ${s.from.map(n => `\`${n}\``).join(', ')})`);

		let text;
		let note = '';
		if (p.licenseFiles.length) {
			text = p.licenseFiles.map(readLicenseText).join('\n\n');
		} else if (LICENSE_TEMPLATES[p.license]) {
			const copyright = p.author ? p.author : `the authors of ${p.name}`;
			text = readLicenseText(join(here, 'license-texts', LICENSE_TEMPLATES[p.license])).replace('{copyright}', copyright);
			note = `The package ships no license file; the text below is the standard ${p.license} text with the copyright its \`package.json\` names.`;
		} else {
			throw new Error(`${p.name}@${p.version} has no license file and its license (${p.license}) has no standard text here`);
		}
		const copyright = copyrightLines(text);
		if (!copyright.length && p.author) copyright.push(`Copyright (c) ${p.author}`);
		if (!copyright.length) copyright.push(...p.headerCopyright);

		out.push(`\n### ${p.name}\n\n`);
		out.push(`- Version: ${p.version}\n`);
		out.push(`- Included in: ${included.join(', ')}\n`);
		if (copyright.length === 1) out.push(`- ${copyright[0]}\n`);
		else if (copyright.length) out.push(`- Copyright notices:\n${copyright.map(c => `  - ${c}\n`).join('')}`);
		else out.push('- Copyright: as stated in the source files of the package\n');
		out.push(`- License: ${p.license}\n`);
		out.push(`- Source: ${p.source}\n`);
		if (note) out.push(`\n${note}\n`);
		out.push(`\n${fenced(text)}\n`);
		for (const notice of p.noticeFiles) {
			out.push(`\n${basename(notice)}:\n\n${fenced(readLicenseText(notice))}\n`);
		}
		if (s) {
			const own = s.licenseFiles.filter(f => !p.licenseFiles.length || readLicenseText(f) !== readLicenseText(p.licenseFiles[0]));
			for (const f of own) {
				out.push(`\n#### \`${entryOf(toSlash(relative(distDir, f)))}\`\n\nShipped with the files above, under its own terms:\n\n${fenced(readLicenseText(f))}\n`);
			}
		}
	}
	return out.join('');
}

function listFiles(dir) {
	const out = [];
	for (const name of readdirSync(dir).sort()) {
		const path = join(dir, name);
		if (statSync(path).isDirectory()) out.push(...listFiles(path));
		else out.push(path);
	}
	return out;
}

// ---- THIRD_PARTY_LICENSES.md of the Webtop ----

/** The name "Used by" gives a bundle: shell, an app's folder, or a ui/ editor. */
function bundleUser(bundle) {
	if (bundle === 'webtop.js') return 'shell';
	if (bundle.startsWith('apps/')) return bundle.split('/')[1];
	return bundle.split('/').pop().replace(/\.esm\.js$/, '').replace(/\.js$/, '');
}

export function webtopThirdPartyDoc(distDir) {
	// One row per package name; the version is the one at the top of
	// node_modules when there is one there.
	const byName = new Map();
	for (const p of bundledPackages(distDir)) {
		const row = byName.get(p.name);
		const topLevel = toSlash(p.dir) === toSlash(join(webtopRoot, 'node_modules', p.name));
		if (!row) byName.set(p.name, { ...p, bundles: new Set(p.bundles) });
		else {
			p.bundles.forEach(b => row.bundles.add(b));
			if (topLevel) Object.assign(row, { version: p.version, license: p.license });
		}
	}
	const rows = [...byName.values()].sort((a, b) => (a.name < b.name ? -1 : 1));
	const unknown = rows.filter(r => r.license === '?' || r.version === '?');
	if (unknown.length) throw new Error(`no version or license for ${unknown.map(r => r.name).join(', ')}`);
	const counts = {};
	for (const r of rows) counts[r.license] = (counts[r.license] || 0) + 1;

	const out = [];
	out.push(`# Third Party Licenses (Webtop)

This document records license information for third-party software
redistributed inside the Webtop front end (\`webtop/\`): the libraries
bundled into the shell and the applications, and the fonts, icons and
runtime files shipped beside them. Server bundles are recorded in
\`bundles/THIRD_PARTY_LICENSES.md\` and the container image in
\`docker/THIRD_PARTY_LICENSES.md\`.

The Webtop's own code is under the MIT License (\`LICENSE\` at the
repository root). The third-party software listed here stays under its
own license; none of it is modified.

Full license texts are available from the upstream projects (each npm
package carries its own). Where a library ships as files next to an
application, its license text is copied beside it; those are listed
first. Each bundled package (\`packages/\` at the repository root) carries
the full texts for its own apps in its \`LICENSE.md\`.

---

## Shipped as files

| Software | License | Where it ships | License text |
|---|---|---|---|
| [Bootstrap Icons](https://icons.getbootstrap.com/) | MIT | \`vendor/bootstrap-icons/\` | \`vendor/bootstrap-icons/LICENSE\` |
| [Inter](https://rsms.me/inter/) | SIL Open Font License 1.1 | \`vendor/inter/\` | \`vendor/inter/LICENSE.txt\` |
| [Noto Sans JP](https://fonts.google.com/noto/specimen/Noto+Sans+JP) (Fontsource) | SIL Open Font License 1.1 | \`vendor/noto-sans-jp/\` | \`vendor/noto-sans-jp/LICENSE\` |
| [M PLUS Rounded 1c](https://fonts.google.com/specimen/M+PLUS+Rounded+1c) (Fontsource) | SIL Open Font License 1.1 | \`vendor/m-plus-rounded-1c/\` | \`vendor/m-plus-rounded-1c/LICENSE\` |
| [PDF.js](https://mozilla.github.io/pdf.js/) worker, CMaps, standard fonts, ICC profiles, image decoders, viewer styles | Apache-2.0 | \`apps/pdf-viewer/vendor/pdfjs/\` | \`apps/pdf-viewer/vendor/pdfjs/LICENSE\` |
| [Univer](https://github.com/dream-num/univer) stylesheet | Apache-2.0 | \`apps/sheet/vendor/univer/\` | \`apps/sheet/vendor/univer/LICENSE\` |

The fonts and data files that PDF.js loads at run time (\`cmaps/\`,
\`standard_fonts/\`, \`iccs/\`, \`wasm/\`) carry their own license files in
those folders, as PDF.js distributes them.

## Bundled into JavaScript

The packages below are compiled into the JavaScript files of the Webtop.
"Used by" names the bundles that contain the package: \`shell\` is
\`webtop.js\`, an application is named by its folder under \`apps/\`, and
\`wt-ui\`, \`wt-markdown\` and \`wt-memo\` are the embeddable editors under
\`ui/\`.

`);
	out.push(`${rows.length} packages: ${Object.keys(counts).sort((a, b) => counts[b] - counts[a] || (a < b ? -1 : 1)).map(k => `${k} ${counts[k]}`).join(', ')}.\n\n`);
	out.push(`The Sheet application is the only bundle that contains Univer and what it
brings with it (React, RxJS, the Radix UI components and the other
packages whose "Used by" is \`sheet\` alone). Only Univer's open-source
packages (\`@univerjs/*\` under Apache-2.0) are used; its commercially
licensed packages are not dependencies of the Webtop.

| Package | Version | License | Used by |
|---|---|---|---|
`);
	for (const r of rows) {
		const users = [];
		for (const b of [...r.bundles].sort()) {
			const u = bundleUser(b);
			if (!users.includes(u)) users.push(u);
		}
		out.push(`| \`${r.name}\` | ${r.version} | ${r.license} | ${users.join(', ')} |\n`);
	}
	out.push(`
## Keeping this list

The list is what a production build contains, not what \`package.json\`
declares: it is read from the source maps of the built bundles
(\`dist/webtop/**/*.js.map\`), which name every \`node_modules\` package
whose code went into a bundle, and from each package's \`package.json\`
for the version and the license. Make it again when a dependency is
added, removed or upgraded: after a full production build, run
\`npm run licenses\` (\`scripts/third-party-licenses.mjs\`).
`);
	return out.join('');
}

// ---- command line ----

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
	const distDir = join(webtopRoot, 'dist', 'webtop');
	if (!existsSync(join(distDir, 'webtop.js'))) {
		console.error('ERROR: no built Webtop in dist/webtop. Build it first (npm run build:prod).');
		process.exit(1);
	}
	const doc = webtopThirdPartyDoc(distDir);
	writeFileSync(join(webtopRoot, 'THIRD_PARTY_LICENSES.md'), doc);
	console.log(`OK: THIRD_PARTY_LICENSES.md (${doc.match(/^\d+ packages: .*$/m)[0]})`);
}
