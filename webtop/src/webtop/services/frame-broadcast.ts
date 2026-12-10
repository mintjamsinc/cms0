// What the shell tells the windows: a message to every frame of the shell
// (app windows and widgets), and to the shell itself.
//
// Shell-only. An app does not broadcast: what an app changes it changes on
// the server, and every window learns of it from the server's events
// (GraphQL subscriptions). The shell uses this for what is the shell's own
// state — the theme it shows, the locale and zone it formats with, the
// language bundles it has loaded — and for what it relays to a bundled app.

/** A message to the windows: its type, and what goes with it. */
export type ShellMessage = { type: string; [key: string]: unknown };

/** Posts the message to every frame of the shell and tells the shell itself (`webtop-message`). */
export function broadcastToFrames(message: ShellMessage): void {
	for (const iframe of document.querySelectorAll('iframe')) {
		iframe.contentWindow?.postMessage(message, window.location.origin);
	}
	notifyShell(message);
}

/** Tells the shell only (the CustomEvent `webtop-message` on its document). */
export function notifyShell(message: ShellMessage): void {
	document.dispatchEvent(new CustomEvent('webtop-message', { detail: message }));
}
