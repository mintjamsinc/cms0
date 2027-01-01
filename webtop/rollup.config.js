// rollup.config.js
import resolve from '@rollup/plugin-node-resolve';
import commonjs from '@rollup/plugin-commonjs';
import typescript from 'rollup-plugin-typescript2';
import terser from '@rollup/plugin-terser';
import copy from 'rollup-plugin-copy';
import { rmSync } from 'node:fs';
import { transformSync } from 'esbuild';
import { RUNTIME_PREFIX, SHARED_PACKAGES, packageFile, runtimeModuleOf, runtimeModules } from './scripts/runtime-modules.mjs';

// Build mode is selected via the BUILD env var.
//   BUILD=development (default) -> unminified output, inline sourcemaps
//   BUILD=production            -> minified JS + minified CSS, external sourcemaps
// Unrecognized values fall back to development with a warning so a typo
// never silently ships a development bundle as production.
const rawMode = process.env.BUILD;
if (rawMode && rawMode !== 'development' && rawMode !== 'production') {
  console.warn(`[rollup] Unknown BUILD=${rawMode}; falling back to "development".`);
}
const isProduction = rawMode === 'production';

// Filter targets via TARGETS env var (comma-separated).
// e.g.  TARGETS=webtop,content-browser npx rollup -c
// When unset, all targets are built.
const targetFilter = process.env.TARGETS
  ? new Set(process.env.TARGETS.split(',').map(s => s.trim()))
  : null;

function include(name) {
  return !targetFilter || targetFilter.has(name);
}

// Minify CSS via esbuild. Used by production builds to overwrite the
// unminified CSS that the asset copy plugin places in dist/.
function minifyCss(contents) {
  return transformSync(contents.toString(), { loader: 'css', minify: true }).code;
}

// Cache-busting version stamps. Filenames stay constant so rebuilds never
// leave orphan files behind; a URL carries "?v=<stamp>" instead, and the
// server lets a browser keep a file fetched with one for good.
//
// There are two kinds of stamp, and a file carries only its own kind:
//
//   - The Webtop's (BUILD_VERSION): the shell, runtime/, ui/, components/,
//     vendor/ and assets/. One value per build, substituted here into copied
//     HTML (the copy plugin's transform hook), CSS and emitted JS chunks
//     (renderChunk below). scripts/build.mjs passes the same value to every
//     target of one build; a bare `rollup -c` makes its own.
//   - An app's: everything under apps/<folder>/. The app targets (app: true
//     in makeConfig) leave the __BUILD_VERSION__ token as it is, and
//     scripts/build.mjs replaces it afterwards with a value made from the
//     folder's contents (scripts/stamp-apps.mjs), so an app whose files did
//     not change is built to the same bytes. A bare `rollup -c` leaves the
//     token in place.
//
// An app reaches a Webtop file with the Webtop's stamp through the runtime
// (BUILD_VERSION of utils/build-version.js, resolved when the app runs), and
// its own files with the literal token.
const BUILD_VERSION = process.env.BUILD_VERSION || Date.now().toString(36);
if (!process.env.BUILD_VERSION) console.log(`[rollup] BUILD_VERSION=${BUILD_VERSION}`);

// Replace __BUILD_VERSION__ tokens in copied text assets (HTML).
function stampVersion(contents) {
  return contents.toString().replaceAll('__BUILD_VERSION__', BUILD_VERSION);
}

// Rollup plugin: replace __BUILD_VERSION__ in emitted JS chunks. Runs in
// renderChunk so it executes after terser; terser preserves string
// literals so substituting here keeps the minified output valid.
function versionStampPlugin() {
  return {
    name: 'build-version-stamp',
    renderChunk(code) {
      if (!code.includes('__BUILD_VERSION__')) return null;
      return { code: code.replaceAll('__BUILD_VERSION__', BUILD_VERSION), map: null };
    },
  };
}

// Shared TypeScript plugin options. The plugin only transpiles: type
// checking is done once for the whole of src/ by scripts/build.mjs (tsc
// --noEmit) rather than once per target, which is what made a full build
// slow and, with a program per target held in one process, run out of heap.
// A bare `rollup -c` therefore does not report type errors; run
// `npm run typecheck` or the build script.
function tsPlugin() {
  return typescript({
    tsconfig: './tsconfig.json',
    useTsconfigDeclarationDir: false,
    clean: true,
    check: false,
  });
}

// Build a single rollup config for one target. Dev vs Prod is decided by
// `isProduction`; the rest of the shape (inputs, outputs, asset copies, CSS
// minify targets) is supplied by the caller. Returns null when the target is
// filtered out via TARGETS so the result can be dropped with .filter(Boolean).
function makeConfig({
  name,
  input,
  outputFile,
  outputExtra = {},
  copyTargets = [],
  cssMinifyTargets = [],
  firstPlugins = [],
  onwarn,
  app = false,
}) {
  if (!include(name)) return null;

  const plugins = [
    ...firstPlugins,
    resolve({ moduleDirectories: ['node_modules'] }),
    commonjs(),
    tsPlugin(),
  ];

  if (isProduction) {
    plugins.push(terser());
  }

  // Must run after terser so the literal __BUILD_VERSION__ in the
  // emitted bundle is replaced with the build version stamp. An app's
  // token is left for scripts/build.mjs.
  if (!app) plugins.push(versionStampPlugin());

  // Asset copy always runs so a production-only build is self-contained
  // (previously production relied on the development build having copied
  // static assets first).
  if (copyTargets.length) {
    plugins.push(copy({ targets: copyTargets, hook: 'writeBundle' }));
  }

  // Re-emit CSS with __BUILD_VERSION__ stamped into @import URLs (and
  // minified in production). This ALWAYS runs — not just in production —
  // because the plain assets-directory copy above writes CSS verbatim and
  // never substitutes the version token, so CSS @import cache-busting would
  // otherwise be broken in development and the literal "__BUILD_VERSION__"
  // would ship unsubstituted. An app's CSS is only minified: its token is
  // left for scripts/build.mjs.
  //   dev  -> stamp only
  //   prod -> stamp, then minify
  // Stamp before minify so the minifier only sees a resolved query string.
  // Must run on closeBundle (not writeBundle): rollup executes writeBundle
  // hooks in parallel, so a recursive asset directory copy can otherwise
  // finish after — and silently clobber — this output. closeBundle is
  // guaranteed to run after all writeBundle hooks complete.
  if (cssMinifyTargets.length) {
    const stamp = app ? (contents) => contents.toString() : stampVersion;
    const stampCss = isProduction
      ? (contents) => minifyCss(stamp(contents))
      : stamp;
    plugins.push(copy({
      targets: cssMinifyTargets.map(t => ({ ...t, transform: stampCss })),
      hook: 'closeBundle',
    }));
  }

  return {
    input,
    output: {
      file: outputFile,
      format: 'esm',
      sourcemap: isProduction ? true : 'inline',
      ...(isProduction ? { sourcemapExcludeSources: false } : {}),
      ...outputExtra,
    },
    plugins,
    ...(onwarn ? { onwarn } : {}),
  };
}

// ---- the runtime -------------------------------------------------------------
//
// An app does not carry the Webtop's code: what it imports from outside its
// own folder, and ichigo.js, are left out of app.js and loaded at run time
// from runtime/, which the Webtop serves (scripts/runtime-modules.mjs says
// what, and why no other library). Every other library is bundled into the
// app. So a change of the Webtop leaves an app's files as they were.
//
// runtime/boot.js, which every app page loads first, writes the import map
// that resolves those names to the files of runtime/, with the Webtop's
// build stamp, so the Webtop's files are cached for good and fetched anew
// after each Webtop build. The runtime's files import one another with the
// same stamp, so a module has one URL and one instance in a window.

// Rollup plugin for an app's page modules (not its Web Workers, which have no
// import map): leaves the runtime's modules and ichigo.js out.
function runtimeExternalsPlugin() {
  const { packages } = runtimeModules();
  return {
    name: 'runtime-externals',
    resolveId(source, importer) {
      if (SHARED_PACKAGES.test(source)) {
        if (!packages.includes(source)) {
          this.error(`${source} is a library the runtime shares, but no app imports it, so the runtime does not serve it` +
            (importer ? ` (imported by ${importer})` : '') + '. Import it in an app, or see scripts/runtime-modules.mjs.');
        }
        return { id: source, external: true };
      }
      const mod = runtimeModuleOf(source, importer);
      return mod ? { id: RUNTIME_PREFIX + mod + '.js', external: true } : null;
    },
  };
}

// Rollup plugin for the runtime: every relative import between its files gets
// the build stamp, the same URL the import map gives the entries.
function runtimeImportStampPlugin() {
  const RELATIVE = /(\bfrom\s*|\bimport\s*\(\s*|\bimport\s*)(["'])(\.\.?\/[^"'?]+?\.js)\2/g;
  return {
    name: 'runtime-import-stamp',
    renderChunk(code) {
      const stamped = code.replace(RELATIVE, (all, lead, q, spec) => `${lead}${q}${spec}?v=__BUILD_VERSION__${q}`);
      return stamped === code ? null : { code: stamped, map: null };
    },
  };
}

// Rollup plugin for the runtime: writes boot.js, the import map of every entry.
function runtimeBootPlugin(entries) {
  return {
    name: 'runtime-boot',
    generateBundle() {
      const imports = Object.fromEntries(entries.map(([name, file]) => [name, `${file}.js`]));
      const source = `// The Webtop runtime: written by the build (rollup.config.js). An app page
// loads this first, as a classic script, before its own module script.
(function () {
	var script = document.currentScript;
	var version = ${JSON.stringify(BUILD_VERSION)};
	var files = ${JSON.stringify(imports, null, '\t').replaceAll('\n', '\n\t')};
	var imports = {};
	for (var name in files) imports[name] = new URL(files[name] + '?v=' + version, script.src).href;
	var map = document.createElement('script');
	map.type = 'importmap';
	map.textContent = JSON.stringify({ imports: imports });
	script.after(map);
})();
`;
      this.emitFile({ type: 'asset', fileName: 'boot.js', source });
    },
  };
}

const runtimeConfig = (() => {
  if (!include('webtop')) return null;
  const { modules, packages } = runtimeModules();
  const input = {};
  const entries = [];
  for (const mod of modules) {
    input[mod] = `src/webtop/${mod}.ts`;
    entries.push([RUNTIME_PREFIX + mod + '.js', mod]);
  }
  for (const spec of packages) {
    input[packageFile(spec)] = spec;
    entries.push([spec, packageFile(spec)]);
  }
  const plugins = [
    // The chunks' names carry a hash: a build starts from an empty folder so
    // that no chunk of an earlier build is left to be deployed.
    { name: 'runtime-clean', buildStart() { rmSync('dist/webtop/runtime', { recursive: true, force: true }); } },
    resolve({ moduleDirectories: ['node_modules'] }),
    commonjs(),
    tsPlugin(),
  ];
  if (isProduction) plugins.push(terser());
  plugins.push(runtimeImportStampPlugin(), versionStampPlugin(), runtimeBootPlugin(entries));
  return {
    input,
    preserveEntrySignatures: 'strict',
    output: {
      dir: 'dist/webtop/runtime',
      format: 'esm',
      entryFileNames: '[name].js',
      chunkFileNames: 'chunks/[name]-[hash].js',
      sourcemap: isProduction ? true : 'inline',
    },
    plugins,
  };
})();

// An app's new-file.ts: what a new file of its types holds (`extensions.new-file`
// in app.yml, lib/new-file-types.ts). A second bundle next to app.js. The shell
// loads it too, which has no import map, so it carries everything it uses and
// the build fails if it takes something from the Webtop.
function makeNewFileConfig(name) {
  return makeConfig({
    name,
    app: true,
    input: `src/webtop/apps/${name}/new-file.ts`,
    outputFile: `dist/webtop/apps/${name}/new-file.js`,
    firstPlugins: [{
      name: 'self-contained',
      resolveId(source, importer) {
        if (SHARED_PACKAGES.test(source) || runtimeModuleOf(source, importer)) {
          this.error(`apps/${name}/new-file.ts must not import ${source}: the shell, which has no import map, loads this bundle.`);
        }
        return null;
      },
    }],
  });
}

// Standard webtop app config: src/webtop/apps/<name>/app.ts ->
// dist/webtop/apps/<name>/app.js, with index.html/assets/app.yml and the
// app-scoped i18n bundles copied, and any CSS under assets/css/ minified in
// production builds. Its stamp is left to scripts/build.mjs (see above).
// `extraCopyTargets` adds app-specific runtime files
// (e.g. a library's worker and data files) that cannot be bundled.
// `firstPlugins` run before module resolution (see nodeEnvPlugin).
function makeAppConfig(name, { extraCopyTargets = [], firstPlugins = [], outputExtra = {}, onwarn } = {}) {
  return makeConfig({
    name,
    app: true,
    firstPlugins: [...firstPlugins, runtimeExternalsPlugin()],
    outputExtra,
    onwarn,
    input: `src/webtop/apps/${name}/app.ts`,
    outputFile: `dist/webtop/apps/${name}/app.js`,
    copyTargets: [
      { src: `src/webtop/apps/${name}/index.html`, dest: `dist/webtop/apps/${name}` },
      { src: `src/webtop/apps/${name}/assets`, dest: `dist/webtop/apps/${name}` },
      { src: `src/webtop/apps/${name}/app.yml`, dest: `dist/webtop/apps/${name}` },
      // App-scoped message bundles (<app>/i18n/<locale>.json) deploy with the
      // app itself; the shell's I18nService discovers them per app folder.
      { src: `src/webtop/apps/${name}/i18n`, dest: `dist/webtop/apps/${name}` },
      ...extraCopyTargets,
    ],
    cssMinifyTargets: [
      {
        src: `src/webtop/apps/${name}/assets/css/*.css`,
        dest: `dist/webtop/apps/${name}/assets/css`,
      },
    ],
  });
}

const webtopCoreConfig = makeConfig({
  name: 'webtop',
  input: 'src/webtop/index.ts',
  outputFile: 'dist/webtop/webtop.js',
  outputExtra: { inlineDynamicImports: true },
  copyTargets: [
    { src: 'src/webtop/index.gsp', dest: 'dist/webtop', transform: stampVersion },
    // Service worker. Must sit at the webtop root so its registration scope
    // covers every app iframe (including the text-editor preview frame).
    { src: 'src/webtop/sw.js', dest: 'dist/webtop' },
    // Where the sign-in popup ends when the user signs in again (index.ts, signInAgain).
    { src: 'src/webtop/signed-in.html', dest: 'dist/webtop' },
    { src: 'src/webtop/assets', dest: 'dist/webtop' },
    { src: 'src/webtop/components/*.html', dest: 'dist/webtop/components' },
    { src: 'src/webtop/components/*.css', dest: 'dist/webtop/components' },
    // wt-* UI framework component templates (loaded at runtime by initUi()).
    { src: 'src/webtop/ui/wt-*.html', dest: 'dist/webtop/ui' },
    // The read-only <eip-canvas> reuses the modeler's node icon sprite. It has a
    // single source (the modeler) and is copied to components/ so any app that
    // mounts the shared canvas can resolve it at ../../components/.
    { src: 'src/webtop/apps/eip-modeler/assets/icons/icons.svg', dest: 'dist/webtop/components', rename: 'eip-canvas-icons.svg' },
    // Bundle Bootstrap Icons (CSS + fonts) so apps can load it locally
    // instead of relying on a CDN. The CSS references fonts via the
    // relative path "fonts/bootstrap-icons.{woff,woff2}", so the resolved
    // layout under dist/webtop/vendor/bootstrap-icons/ mirrors the
    // upstream package directly.
    { src: 'node_modules/bootstrap-icons/font/bootstrap-icons.css', dest: 'dist/webtop/vendor/bootstrap-icons' },
    { src: 'node_modules/bootstrap-icons/font/bootstrap-icons.min.css', dest: 'dist/webtop/vendor/bootstrap-icons' },
    { src: 'node_modules/bootstrap-icons/font/fonts', dest: 'dist/webtop/vendor/bootstrap-icons' },
    { src: 'node_modules/bootstrap-icons/LICENSE', dest: 'dist/webtop/vendor/bootstrap-icons' },
    // Bundle Inter (variable woff2) so deployments no longer need to
    // manually drop fonts under assets/fonts/. style.css and webtop-app.css
    // reference these via ../../vendor/inter/.
    { src: 'node_modules/inter-ui/variable/InterVariable.woff2', dest: 'dist/webtop/vendor/inter' },
    { src: 'node_modules/inter-ui/variable/InterVariable-Italic.woff2', dest: 'dist/webtop/vendor/inter' },
    { src: 'node_modules/inter-ui/LICENSE.txt', dest: 'dist/webtop/vendor/inter' },
    // Bundle Noto Sans JP (variable woff2) for Japanese coverage. Unlike
    // Inter, the upstream package ships ~120 unicode-range subsets, so the
    // @font-face blocks are not inlined into our stylesheets: index.css is
    // copied verbatim and @import-ed by style.css and webtop-app.css. Its
    // font URLs are relative ("./files/..."), so the resolved layout under
    // dist/webtop/vendor/noto-sans-jp/ mirrors the upstream package
    // directly. Browsers download only the subsets a page actually needs.
    { src: 'node_modules/@fontsource-variable/noto-sans-jp/index.css', dest: 'dist/webtop/vendor/noto-sans-jp' },
    { src: 'node_modules/@fontsource-variable/noto-sans-jp/files', dest: 'dist/webtop/vendor/noto-sans-jp' },
    { src: 'node_modules/@fontsource-variable/noto-sans-jp/LICENSE', dest: 'dist/webtop/vendor/noto-sans-jp' },
    // Bundle M PLUS Rounded 1c (static weights) for the Reversi, Number
    // Place and Minesweeper apps, whose windows and invitation cards are
    // drawn in the rounded, picture-book tone of ichigo.js. Packaged like Noto Sans JP: the upstream per-weight
    // stylesheets are copied verbatim and @import-ed by the app's style.css
    // and card.html, and only the weights the app uses (400, 500, 700, 800)
    // and only their woff2 subsets are copied; every browser the Webtop
    // supports takes the woff2 source, so the woff fallbacks the
    // stylesheets also name are never requested.
    { src: 'node_modules/@fontsource/m-plus-rounded-1c/{400,500,700,800}.css', dest: 'dist/webtop/vendor/m-plus-rounded-1c' },
    { src: 'node_modules/@fontsource/m-plus-rounded-1c/files/*-{400,500,700,800}-normal.woff2', dest: 'dist/webtop/vendor/m-plus-rounded-1c/files' },
    { src: 'node_modules/@fontsource/m-plus-rounded-1c/LICENSE', dest: 'dist/webtop/vendor/m-plus-rounded-1c' },
    // Bundle the default wallpaper from third_party_assets/ so the webtop
    // runtime can resolve /assets/wallpapers/wallpaper-default.jpg without
    // an additional manual upload at deploy time.
    { src: '../third_party_assets/wallpapers/wallpaper-default.jpg', dest: 'dist/webtop/assets/wallpapers' },
  ],
  cssMinifyTargets: [
    { src: 'src/webtop/assets/css/*.css', dest: 'dist/webtop/assets/css' },
    { src: 'src/webtop/components/*.css', dest: 'dist/webtop/components' },
  ],
});

// BPMN-form distribution bundle: ichigo.js + every wt-* component in one
// self-contained ESM. Ships with its
// stylesheet and the component templates so a target that builds only this
// bundle is complete on its own (the webtop core target copies the same
// templates — the duplicate copy is harmless).
const uiStandaloneConfig = makeConfig({
  name: 'webtop-ui-standalone',
  input: 'src/webtop/ui/standalone.ts',
  outputFile: 'dist/webtop/ui/wt-ui.esm.js',
  outputExtra: { inlineDynamicImports: true },
  copyTargets: [
    { src: 'src/webtop/ui/wt-*.html', dest: 'dist/webtop/ui' },
  ],
  cssMinifyTargets: [
    { src: 'src/webtop/ui/wt-ui.css', dest: 'dist/webtop/ui' },
  ],
});

// Markdown editor bundle: Tiptap with the Markdown extension in one ESM, for
// apps that edit a Markdown file as rich text (the Site app's page editor).
// Separate from wt-ui.esm.js, which every app loads, so that only the apps
// that edit carry the editor. Ships with its stylesheet.
const markdownEditorConfig = makeConfig({
  name: 'webtop-markdown',
  input: 'src/webtop/ui/markdown-editor.ts',
  outputFile: 'dist/webtop/ui/wt-markdown.esm.js',
  outputExtra: { inlineDynamicImports: true },
  cssMinifyTargets: [
    { src: 'src/webtop/ui/wt-markdown.css', dest: 'dist/webtop/ui' },
  ],
});

// Memo editor bundle: the memo document (lib/memo-document.ts) with its
// formatting toolbar in one ESM, for a page that edits a memo file outside
// the Memo app (a task form editing a ledger row's memo). Ships with
// wt-memo.css, which the Memo app links as well, so both draw the document
// with the same rules.
const memoEditorConfig = makeConfig({
  name: 'webtop-memo',
  input: 'src/webtop/ui/memo-editor.ts',
  outputFile: 'dist/webtop/ui/wt-memo.esm.js',
  outputExtra: { inlineDynamicImports: true },
  cssMinifyTargets: [
    { src: 'src/webtop/ui/wt-memo.css', dest: 'dist/webtop/ui' },
  ],
});

// PDF Viewer: pdf.js runs its parser in a Web Worker and loads CMaps (CJK
// text), standard fonts, ICC profiles and wasm image decoders at runtime, so
// these ship next to the app instead of inside app.js. The worker is renamed
// from .mjs to .js because it is started as a module worker, which requires a
// JavaScript MIME type, and the server maps .js but not .mjs. It must come
// from the same pdfjs-dist version as the bundled library (pdf.js checks).
const PDFJS_DIST = 'node_modules/pdfjs-dist';
const PDFJS_VENDOR = 'dist/webtop/apps/pdf-viewer/vendor/pdfjs';
const pdfViewerConfig = makeAppConfig('pdf-viewer', {
  extraCopyTargets: [
    { src: `${PDFJS_DIST}/build/pdf.worker.min.mjs`, dest: PDFJS_VENDOR, rename: 'pdf.worker.min.js' },
    { src: `${PDFJS_DIST}/cmaps`, dest: PDFJS_VENDOR },
    { src: `${PDFJS_DIST}/standard_fonts`, dest: PDFJS_VENDOR },
    { src: `${PDFJS_DIST}/iccs`, dest: PDFJS_VENDOR },
    { src: `${PDFJS_DIST}/wasm`, dest: PDFJS_VENDOR },
    // Text layer / annotation layer styles; its url(images/...) references
    // resolve against the copied images/ folder beside it.
    { src: `${PDFJS_DIST}/web/pdf_viewer.css`, dest: PDFJS_VENDOR },
    { src: `${PDFJS_DIST}/web/images`, dest: PDFJS_VENDOR },
    { src: `${PDFJS_DIST}/LICENSE`, dest: PDFJS_VENDOR },
  ],
});

// Rollup plugin: resolve process.env.NODE_ENV at build time. React picks its
// development or production build by testing it in its entry points, and a
// browser has no `process`. Runs before the CommonJS plugin, so only the
// build that is picked ends up in the bundle.
function nodeEnvPlugin() {
  const value = JSON.stringify(isProduction ? 'production' : 'development');
  return {
    name: 'node-env',
    transform(code, id) {
      if (!id.includes('node_modules') || !code.includes('process.env.NODE_ENV')) return null;
      return { code: code.replaceAll('process.env.NODE_ENV', value), map: null };
    },
  };
}

// Sheet: the spreadsheet library (Univer) draws its interface with React, and
// its stylesheet and licence ship next to the app. The library imports parts
// of itself on demand; they are inlined so the app stays the one app.js.
const UNIVER_PRESET = 'node_modules/@univerjs/preset-sheets-core';
const UNIVER_VENDOR = 'dist/webtop/apps/sheet/vendor/univer';
const sheetConfig = makeAppConfig('sheet', {
  firstPlugins: [nodeEnvPlugin()],
  outputExtra: { inlineDynamicImports: true },
  // The interface libraries under it mark their modules "use client" for
  // React server rendering. Rollup drops the directive, which is right for a
  // browser bundle, and says so once per module; only that is kept quiet.
  onwarn(warning, warn) {
    if (warning.code === 'MODULE_LEVEL_DIRECTIVE' && /use client/.test(warning.message)) return;
    warn(warning);
  },
  extraCopyTargets: [
    { src: `${UNIVER_PRESET}/lib/index.css`, dest: UNIVER_VENDOR },
    // The styles of the presets added to the core one (sorting, filtering,
    // find & replace), each under its own name.
    ...['sort', 'filter', 'find-replace'].map((preset) => (
      { src: `${UNIVER_PRESET.replace(/core$/, preset)}/lib/index.css`, dest: UNIVER_VENDOR, rename: `${preset}.css` }
    )),
    { src: `${UNIVER_PRESET}/LICENSE`, dest: UNIVER_VENDOR },
  ],
});

// Sheet's block of the Memo app (apps/sheet/memo/table.ts): a second bundle
// next to app.js, which the Memo loads into its own frame. It reads a sheet
// file and builds a table from it, and must not pull in the spreadsheet
// library: the build fails if it does.
const sheetMemoConfig = makeConfig({
  name: 'sheet',
  app: true,
  input: 'src/webtop/apps/sheet/memo/table.ts',
  outputFile: 'dist/webtop/apps/sheet/memo/table.js',
  firstPlugins: [runtimeExternalsPlugin(), {
    name: 'no-spreadsheet-library',
    resolveId(source) {
      if (/^@univerjs\//.test(source) || /^react(-dom)?(\/|$)/.test(source) || /^rxjs(\/|$)/.test(source)) {
        this.error(`apps/sheet/memo/table.ts must not import ${source}: the Memo loads this bundle.`);
      }
      return null;
    },
  }],
});

const mailConfig = makeAppConfig('mail', {
  extraCopyTargets: [
    { src: 'src/webtop/apps/mail/attachment.groovy', dest: 'dist/webtop/apps/mail' },
  ],
});

// Chat: attachment.groovy runs on the server next to the app and serves the
// attachments of conversations the caller cannot fetch from the repository.
const chatConfig = makeAppConfig('chat', {
  extraCopyTargets: [
    { src: 'src/webtop/apps/chat/attachment.groovy', dest: 'dist/webtop/apps/chat' },
  ],
});

// Radio: two scripts run on the server next to the app and are copied with
// the static files. icy.groovy reads the ICY metadata a browser cannot see;
// stream.groovy relays a plain-http station to an https desktop.
// The mini player (a widget: mini.html + mini.js) and the background page that
// plays (background.html + background.js) are pages of their own; all belong
// to the one "radio" target.
const radioConfigs = [
  makeAppConfig('radio', {
    extraCopyTargets: [
      { src: 'src/webtop/apps/radio/mini.html', dest: 'dist/webtop/apps/radio' },
      { src: 'src/webtop/apps/radio/background.html', dest: 'dist/webtop/apps/radio' },
      { src: 'src/webtop/apps/radio/icy.groovy', dest: 'dist/webtop/apps/radio' },
      { src: 'src/webtop/apps/radio/stream.groovy', dest: 'dist/webtop/apps/radio' },
    ],
  }),
  ...['mini', 'background'].map(page => makeConfig({
    name: 'radio',
    app: true,
    input: `src/webtop/apps/radio/${page}.ts`,
    firstPlugins: [runtimeExternalsPlugin()],
    outputFile: `dist/webtop/apps/radio/${page}.js`,
  })),
];

// Reversi: the computer player searches in a Web Worker so a long think does
// not freeze the window. The worker is a second bundle next to app.js
// (started as a module worker); both belong to the one "reversi" target.
const reversiConfigs = [
  makeAppConfig('reversi'),
  makeConfig({
    name: 'reversi',
    app: true,
    input: 'src/webtop/apps/reversi/ai-worker.ts',
    outputFile: 'dist/webtop/apps/reversi/ai-worker.js',
  }),
];

// Number Place: puzzles are made in a Web Worker so a hard one does not
// freeze the window. The worker is a second bundle next to app.js (started
// as a module worker); both belong to the one "numberplace" target.
const numberplaceConfigs = [
  makeAppConfig('numberplace'),
  makeConfig({
    name: 'numberplace',
    app: true,
    input: 'src/webtop/apps/numberplace/gen-worker.ts',
    outputFile: 'dist/webtop/apps/numberplace/gen-worker.js',
  }),
];

// Sticky Notes: the note widget is a second page next to the list window
// (widget.html + widget.js), placed on the desktop by the shell; both belong
// to the one "sticky-notes" target.
const stickyNotesConfigs = [
  makeAppConfig('sticky-notes', {
    extraCopyTargets: [
      { src: 'src/webtop/apps/sticky-notes/widget.html', dest: 'dist/webtop/apps/sticky-notes' },
    ],
  }),
  makeConfig({
    name: 'sticky-notes',
    app: true,
    input: 'src/webtop/apps/sticky-notes/widget.ts',
    firstPlugins: [runtimeExternalsPlugin()],
    outputFile: 'dist/webtop/apps/sticky-notes/widget.js',
  }),
];

// Dashboard: the "My day" widget is a second page next to the window
// (widget.html + widget.js); both belong to the one "dashboard" target.
const dashboardConfigs = [
  makeAppConfig('dashboard', {
    extraCopyTargets: [
      { src: 'src/webtop/apps/dashboard/widget.html', dest: 'dist/webtop/apps/dashboard' },
    ],
  }),
  makeConfig({
    name: 'dashboard',
    app: true,
    input: 'src/webtop/apps/dashboard/widget.ts',
    firstPlugins: [runtimeExternalsPlugin()],
    outputFile: 'dist/webtop/apps/dashboard/widget.js',
  }),
];

// Content Browser: the "Recent Items" widget is a second page next to the
// window (widget.html + widget.js).
const contentBrowserConfigs = [
  makeAppConfig('content-browser', {
    extraCopyTargets: [
      { src: 'src/webtop/apps/content-browser/widget.html', dest: 'dist/webtop/apps/content-browser' },
    ],
  }),
  makeConfig({
    name: 'content-browser',
    app: true,
    input: 'src/webtop/apps/content-browser/widget.ts',
    firstPlugins: [runtimeExternalsPlugin()],
    outputFile: 'dist/webtop/apps/content-browser/widget.js',
  }),
];

// Every target by name, in build order. scripts/build.mjs reads this list to
// run one rollup process per target, so a target added here is picked up by
// `npm run build` without a second list to keep in sync. Targets with extra
// copy steps are built above, as one config or a list of configs (reversi,
// numberplace);
// the rest are plain makeAppConfig targets.
const specialConfigs = {
  ...Object.fromEntries(['text-editor', 'bpmn-modeler', 'eip-modeler'].map(name => [name, [makeAppConfig(name), makeNewFileConfig(name)]])),
  'webtop': [webtopCoreConfig, runtimeConfig],
  'webtop-ui-standalone': uiStandaloneConfig,
  'webtop-markdown': markdownEditorConfig,
  'webtop-memo': memoEditorConfig,
  // The Memo app links ../../ui/wt-memo.css; copied with it too, so a build
  // of the memo target alone is complete (the same file webtop-memo minifies).
  'memo': [
    makeAppConfig('memo', { extraCopyTargets: [{ src: 'src/webtop/ui/wt-memo.css', dest: 'dist/webtop/ui' }] }),
    makeNewFileConfig('memo'),
  ],
  'pdf-viewer': pdfViewerConfig,
  'sheet': [sheetConfig, sheetMemoConfig, makeNewFileConfig('sheet')],
  'radio': radioConfigs,
  'mail': mailConfig,
  'chat': chatConfig,
  'reversi': reversiConfigs,
  'numberplace': numberplaceConfigs,
  'sticky-notes': stickyNotesConfigs,
  'dashboard': dashboardConfigs,
  'content-browser': contentBrowserConfigs,
};
export const TARGET_NAMES = [
  'webtop',
  'webtop-ui-standalone',
  'webtop-markdown',
  'webtop-memo',
  'content-browser',
  'memo',
  'text-editor',
  'text-editor-preview',
  'pdf-viewer',
  'sheet',
  'bpmn-modeler',
  'eip-modeler',
  'schema-manager',
  'identity-manager',
  'preferences',
  'bpm-console',
  'eip-console',
  'tasks',
  'osgi-console',
  'dashboard',
  'workspace-manager',
  'radio',
  'mail',
  'chat',
  'reversi',
  'numberplace',
  'minesweeper',
  'sticky-notes',
];

// The targets that build an app, each into dist/webtop/apps/<target>/: every
// target but the Webtop's own. scripts/build.mjs stamps their folders.
export const APP_TARGETS = TARGET_NAMES.filter(name => name !== 'webtop' && !name.startsWith('webtop-'));

if (targetFilter) {
  for (const name of targetFilter) {
    if (!TARGET_NAMES.includes(name)) console.warn(`[rollup] Unknown target in TARGETS: ${name}`);
  }
}

export default TARGET_NAMES
  .flatMap(name => (name in specialConfigs ? specialConfigs[name] : makeAppConfig(name)))
  .filter(Boolean);
