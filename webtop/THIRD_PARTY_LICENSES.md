# Third Party Licenses (Webtop)

This document records license information for third-party software
redistributed inside the Webtop front end (`webtop/`): the libraries
bundled into the shell and the applications, and the fonts, icons and
runtime files shipped beside them. Server bundles are recorded in
`bundles/THIRD_PARTY_LICENSES.md` and the container image in
`docker/THIRD_PARTY_LICENSES.md`.

The Webtop's own code is under the MIT License (`LICENSE` at the
repository root). The third-party software listed here stays under its
own license; none of it is modified.

Full license texts are available from the upstream projects (each npm
package carries its own). Where a library ships as files next to an
application, its license text is copied beside it; those are listed
first. Each bundled package (`packages/` at the repository root) carries
the full texts for its own apps in its `LICENSE.md`.

---

## Shipped as files

| Software | License | Where it ships | License text |
|---|---|---|---|
| [Bootstrap Icons](https://icons.getbootstrap.com/) | MIT | `vendor/bootstrap-icons/` | `vendor/bootstrap-icons/LICENSE` |
| [Inter](https://rsms.me/inter/) | SIL Open Font License 1.1 | `vendor/inter/` | `vendor/inter/LICENSE.txt` |
| [Noto Sans JP](https://fonts.google.com/noto/specimen/Noto+Sans+JP) (Fontsource) | SIL Open Font License 1.1 | `vendor/noto-sans-jp/` | `vendor/noto-sans-jp/LICENSE` |
| [M PLUS Rounded 1c](https://fonts.google.com/specimen/M+PLUS+Rounded+1c) (Fontsource) | SIL Open Font License 1.1 | `vendor/m-plus-rounded-1c/` | `vendor/m-plus-rounded-1c/LICENSE` |
| [PDF.js](https://mozilla.github.io/pdf.js/) worker, CMaps, standard fonts, ICC profiles, image decoders, viewer styles | Apache-2.0 | `apps/pdf-viewer/vendor/pdfjs/` | `apps/pdf-viewer/vendor/pdfjs/LICENSE` |
| [Univer](https://github.com/dream-num/univer) stylesheet | Apache-2.0 | `apps/sheet/vendor/univer/` | `apps/sheet/vendor/univer/LICENSE` |

The fonts and data files that PDF.js loads at run time (`cmaps/`,
`standard_fonts/`, `iccs/`, `wasm/`) carry their own license files in
those folders, as PDF.js distributes them.

## Bundled into JavaScript

The packages below are compiled into the JavaScript files of the Webtop.
"Used by" names the bundles that contain the package: `shell` is
`webtop.js`, an application is named by its folder under `apps/`, and
`wt-ui`, `wt-markdown` and `wt-memo` are the embeddable editors under
`ui/`.

175 packages: MIT 136, Apache-2.0 34, ISC 4, BSD-3-Clause 1.

The Sheet application is the only bundle that contains Univer and what it
brings with it (React, RxJS, the Radix UI components and the other
packages whose "Used by" is `sheet` alone). Only Univer's open-source
packages (`@univerjs/*` under Apache-2.0) are used; its commercially
licensed packages are not dependencies of the Webtop.

| Package | Version | License | Used by |
|---|---|---|---|
| `@codemirror/autocomplete` | 6.20.3 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/commands` | 6.10.4 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-css` | 6.3.1 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-html` | 6.4.12 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-java` | 6.0.2 | MIT | text-editor |
| `@codemirror/lang-javascript` | 6.2.5 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-json` | 6.0.2 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-markdown` | 6.5.2 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-php` | 6.0.2 | MIT | text-editor |
| `@codemirror/lang-python` | 6.2.1 | MIT | text-editor |
| `@codemirror/lang-sql` | 6.10.0 | MIT | text-editor |
| `@codemirror/lang-xml` | 6.1.0 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lang-yaml` | 6.1.3 | MIT | text-editor |
| `@codemirror/language` | 6.12.4 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/lint` | 6.9.7 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/search` | 6.7.1 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/state` | 6.7.1 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@codemirror/view` | 6.43.8 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@flatten-js/interval-tree` | 1.1.3 | MIT | sheet |
| `@floating-ui/core` | 1.8.0 | MIT | memo, sheet |
| `@floating-ui/dom` | 1.8.0 | MIT | memo, sheet |
| `@floating-ui/react-dom` | 2.1.9 | MIT | sheet |
| `@floating-ui/utils` | 0.2.12 | MIT | memo, sheet |
| `@formatjs/fast-memoize` | 3.1.7 | MIT | shell |
| `@formatjs/icu-messageformat-parser` | 3.5.16 | MIT | shell |
| `@formatjs/icu-skeleton-parser` | 2.1.11 | MIT | shell |
| `@kurkle/color` | 0.3.4 | MIT | eip-console, memo |
| `@lezer/common` | 1.5.2 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/css` | 1.3.6 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/highlight` | 1.2.3 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/html` | 1.3.13 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/java` | 1.1.3 | MIT | text-editor |
| `@lezer/javascript` | 1.5.4 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/json` | 1.0.3 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/lr` | 1.4.10 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/markdown` | 1.7.2 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/php` | 1.0.5 | MIT | text-editor |
| `@lezer/python` | 1.1.19 | MIT | text-editor |
| `@lezer/xml` | 1.0.6 | MIT | content-browser, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@lezer/yaml` | 1.0.4 | MIT | text-editor |
| `@marijn/find-cluster-break` | 1.0.3 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `@mintjamsinc/ichigojs` | 0.1.91 | MIT | bpm-console, bpmn-modeler, chat, content-browser, dashboard, eip-console, eip-modeler, identity-manager, mail, memo, minesweeper, numberplace, osgi-console, pdf-viewer, preferences, radio, reversi, schema-manager, sheet, sticky-notes, tasks, text-editor-preview, text-editor, workspace-manager, wt-ui, shell |
| `@radix-ui/primitive` | 1.2.0 | MIT | sheet |
| `@radix-ui/react-collection` | 1.2.0 | MIT | sheet |
| `@radix-ui/react-compose-refs` | 1.1.5 | MIT | sheet |
| `@radix-ui/react-context` | 1.3.0 | MIT | sheet |
| `@radix-ui/react-dialog` | 1.3.1 | MIT | sheet |
| `@radix-ui/react-direction` | 1.2.0 | MIT | sheet |
| `@radix-ui/react-dismissable-layer` | 1.2.1 | MIT | sheet |
| `@radix-ui/react-dropdown-menu` | 2.2.1 | MIT | sheet |
| `@radix-ui/react-focus-guards` | 1.2.0 | MIT | sheet |
| `@radix-ui/react-focus-scope` | 1.3.1 | MIT | sheet |
| `@radix-ui/react-hover-card` | 1.2.1 | MIT | sheet |
| `@radix-ui/react-id` | 1.1.4 | MIT | sheet |
| `@radix-ui/react-menu` | 2.2.1 | MIT | sheet |
| `@radix-ui/react-popover` | 1.3.1 | MIT | sheet |
| `@radix-ui/react-popper` | 1.4.0 | MIT | sheet |
| `@radix-ui/react-portal` | 1.2.0 | MIT | sheet |
| `@radix-ui/react-presence` | 1.1.11 | MIT | sheet |
| `@radix-ui/react-primitive` | 2.2.0 | MIT | sheet |
| `@radix-ui/react-roving-focus` | 1.2.1 | MIT | sheet |
| `@radix-ui/react-separator` | 1.2.0 | MIT | sheet |
| `@radix-ui/react-slot` | 1.5.0 | MIT | sheet |
| `@radix-ui/react-use-callback-ref` | 1.1.5 | MIT | sheet |
| `@radix-ui/react-use-controllable-state` | 1.3.0 | MIT | sheet |
| `@radix-ui/react-use-effect-event` | 0.0.5 | MIT | sheet |
| `@radix-ui/react-use-is-hydrated` | 0.1.3 | MIT | sheet |
| `@radix-ui/react-use-layout-effect` | 1.1.4 | MIT | sheet |
| `@radix-ui/react-use-size` | 1.1.5 | MIT | sheet |
| `@tiptap/core` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-blockquote` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-bold` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-code` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-code-block` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-document` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-hard-break` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-heading` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-highlight` | 3.32.0 | MIT | memo, wt-memo |
| `@tiptap/extension-horizontal-rule` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-image` | 3.32.0 | MIT | memo, wt-markdown, wt-memo |
| `@tiptap/extension-italic` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-link` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-list` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-paragraph` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-strike` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-table` | 3.32.0 | MIT | memo, wt-markdown, wt-memo |
| `@tiptap/extension-text` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extension-text-align` | 3.32.0 | MIT | memo, wt-memo |
| `@tiptap/extension-text-style` | 3.32.0 | MIT | memo, wt-memo |
| `@tiptap/extension-underline` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/extensions` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/markdown` | 3.32.0 | MIT | wt-markdown |
| `@tiptap/starter-kit` | 3.32.0 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `@tiptap/suggestion` | 3.32.0 | MIT | memo |
| `@univerjs/core` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/design` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/docs` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/docs-ui` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/drawing` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/engine-formula` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/engine-render` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/find-replace` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/icons` | 1.50.0 | MIT | sheet |
| `@univerjs/icons-svg` | 1.50.0 | MIT | sheet |
| `@univerjs/network` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/preset-sheets-core` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/preset-sheets-filter` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/preset-sheets-find-replace` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/preset-sheets-sort` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/presets` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/protocol` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/rpc` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-filter` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-filter-ui` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-find-replace` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-formula` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-formula-ui` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-numfmt` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-numfmt-ui` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-sort` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-sort-ui` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/sheets-ui` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/telemetry` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/themes` | 1.6.2 | Apache-2.0 | sheet |
| `@univerjs/ui` | 1.6.2 | Apache-2.0 | sheet |
| `@wendellhu/redi` | 1.1.3 | MIT | sheet |
| `aria-hidden` | 1.2.6 | MIT | sheet |
| `chart.js` | 4.5.1 | MIT | eip-console, memo |
| `class-variance-authority` | 0.7.1 | Apache-2.0 | sheet |
| `clsx` | 2.1.1 | MIT | sheet |
| `cmdk` | 1.1.1 | MIT | sheet |
| `collapse-white-space` | 2.1.0 | MIT | sheet |
| `crelt` | 1.0.7 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `decimal.js` | 10.6.0 | MIT | sheet |
| `franc-min` | 6.2.0 | MIT | sheet |
| `get-nonce` | 1.0.1 | MIT | sheet |
| `hls.js` | 1.7.3 | Apache-2.0 | radio |
| `intl-messageformat` | 11.2.13 | BSD-3-Clause | shell |
| `js-yaml` | 5.6.0 | MIT | memo |
| `kdbush` | 4.1.0 | ISC | sheet |
| `linkifyjs` | 4.3.3 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `lodash-es` | 4.18.1 | MIT | sheet |
| `marked` | 18.0.9 | MIT | content-browser, memo, pdf-viewer, sheet, text-editor-preview, text-editor, wt-markdown |
| `n-gram` | 2.0.2 | MIT | sheet |
| `orderedmap` | 2.1.1 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `ot-json1` | 1.0.2 | ISC | sheet |
| `ot-text-unicode` | 4.0.0 | ISC | sheet |
| `pdfjs-dist` | 6.3.289 | Apache-2.0 | pdf-viewer |
| `prosemirror-commands` | 1.7.2 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-dropcursor` | 1.8.4 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-gapcursor` | 1.4.1 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-history` | 1.5.1 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-keymap` | 1.2.3 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-model` | 1.25.12 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-schema-list` | 1.5.1 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-state` | 1.4.4 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-tables` | 1.8.5 | MIT | memo, wt-markdown, wt-memo |
| `prosemirror-transform` | 1.12.2 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `prosemirror-view` | 1.42.6 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `qrcode-generator` | 2.0.4 | MIT | preferences |
| `react` | 19.3.1 | MIT | sheet |
| `react-dom` | 19.3.1 | MIT | sheet |
| `react-remove-scroll` | 2.7.2 | MIT | sheet |
| `react-remove-scroll-bar` | 2.3.8 | MIT | sheet |
| `react-style-singleton` | 2.2.3 | MIT | sheet |
| `rope-sequence` | 1.3.4 | MIT | mail, memo, sticky-notes, wt-markdown, wt-memo |
| `rxjs` | 7.8.2 | Apache-2.0 | sheet |
| `scheduler` | 0.28.0 | MIT | sheet |
| `sonner` | 2.0.8 | MIT | sheet |
| `style-mod` | 4.1.3 | MIT | content-browser, eip-console, memo, pdf-viewer, schema-manager, sheet, text-editor |
| `trigram-utils` | 2.0.1 | MIT | sheet |
| `unicount` | 1.1.0 | ISC | sheet |
| `use-callback-ref` | 1.3.3 | MIT | sheet |
| `use-sidecar` | 1.1.3 | MIT | sheet |
| `w3c-keyname` | 2.2.8 | MIT | content-browser, eip-console, mail, memo, pdf-viewer, schema-manager, sheet, sticky-notes, text-editor, wt-markdown, wt-memo |

## Keeping this list

The list is what a production build contains, not what `package.json`
declares: it is read from the source maps of the built bundles
(`dist/webtop/**/*.js.map`), which name every `node_modules` package
whose code went into a bundle, and from each package's `package.json`
for the version and the license. Make it again when a dependency is
added, removed or upgraded: after a full production build, run
`npm run licenses` (`scripts/third-party-licenses.mjs`).
