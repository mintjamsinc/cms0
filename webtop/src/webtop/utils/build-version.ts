// The Webtop's build-time cache-busting token. The literal
// '__BUILD_VERSION__' is substituted by the rollup config's
// versionStampPlugin at build time, so every Webtop build produces a fresh
// value. Append "?v=${BUILD_VERSION}" to the URL of a Webtop file (static
// <link>/<script> hrefs are stamped by the HTML copy transform; this
// constant covers dynamic fetches). Not for an app's own files: an app's
// stamp is made from its contents and written into its files by the build,
// and the shell opens an app's pages without one (see appIconQuery).
export const BUILD_VERSION = '__BUILD_VERSION__';

// Convenience: returns "?v=<token>" for direct concatenation onto a URL
// that has no existing query string. For URLs that may already carry one,
// use the appendCacheBuster helper below.
export const CACHE_BUSTER = `?v=${BUILD_VERSION}`;

export function appendCacheBuster(url: string): string {
	if (!url) return url;
	const sep = url.includes('?') ? '&' : '?';
	return `${url}${sep}v=${BUILD_VERSION}`;
}

// The query for an app's icon: "?v=<the app's last-modified time>"
// (index.html, else app.yml), or nothing when that is not known. A URL with
// ?v= is cached for good, so the icon of an app that a package installs or
// updates is fetched anew. The app's pages (index.html, a widget's page) are
// opened without a query: the server has the browser check them each time,
// and they reach the rest of the app's files with the app's own stamp.
export function appIconQuery(app?: { modified?: Date } | null): string {
	const millis = app?.modified instanceof Date ? app.modified.getTime() : NaN;
	return Number.isNaN(millis) ? '' : `?v=${millis}`;
}
