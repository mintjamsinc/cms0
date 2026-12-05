/**
 * The spreadsheet library's questions ("Delete this sheet?", "All rows would
 * be hidden", ...) asked in a Webtop dialog of the app's instead of the
 * library's own.
 *
 * The library asks through one service (IConfirmService); a small plugin of
 * the app's puts a service of its own in its place before anything has asked
 * for it. A question whose title and text are plain text is handed to the
 * app (`ConfirmHost`), which shows it in a `wt-dialog` and answers. A
 * question that carries a form of the library's (the sort's "expand the
 * range?" choice, for one) cannot be drawn by the app and is left to the
 * library's own dialog.
 */

import { Injector, IConfirmService, Plugin, UniverInstanceType, setDependencies } from '@univerjs/presets';
import type { IDisposable } from '@univerjs/presets';
import { DesktopConfirmService, type IConfirmPartMethodOptions } from '@univerjs/preset-sheets-core';

/** One question as the app shows it. */
export interface ConfirmRequest {
	/** The library's id of the question (e.g. `sheet.confirm.remove-sheet`). */
	id: string;
	title: string;
	message: string;
	/** The button that answers yes. */
	confirmText: string;
	/** The button that answers no; none when the library gives none (a notice). */
	cancelText: string;
	/** The yes button deletes something. */
	danger: boolean;
}

/** The app's side: shows a question and settles with the answer; `hide` takes it away unanswered. */
export interface ConfirmHost {
	show(request: ConfirmRequest): Promise<boolean>;
	hide(id: string): void;
}

/** Questions whose yes deletes something. */
const DANGER_IDS = new Set(['sheet.confirm.remove-sheet']);

/**
 * The text of one of the library's labels, or null when it is more than
 * text: a component of the library's, or a React element.
 */
function plainText(label: unknown): string | null {
	if (label == null) return '';
	if (typeof label === 'string') return label;
	if (typeof label !== 'object') return null;
	const props = label as { title?: unknown; label?: unknown };
	if (props.label != null) return null;
	if (props.title == null) return '';
	return typeof props.title === 'string' ? props.title : null;
}

function toRequest(params: IConfirmPartMethodOptions): ConfirmRequest | null {
	const title = plainText(params.title);
	const message = plainText(params.children);
	if (title == null || message == null) return null;
	return {
		id: params.id,
		title,
		message,
		confirmText: params.confirmText || '',
		cancelText: params.cancelText || '',
		danger: DANGER_IDS.has(params.id),
	};
}

let host: ConfirmHost | null = null;

/** The library's confirm service, with plain-text questions asked by the app. */
class WebtopConfirmService extends DesktopConfirmService {
	override confirm(params: IConfirmPartMethodOptions): Promise<boolean> {
		const request = host && toRequest(params);
		if (!host || !request) return super.confirm(params);
		return host.show(request);
	}

	override open(params: IConfirmPartMethodOptions): IDisposable {
		const request = host && toRequest(params);
		if (!host || !request) return super.open(params);
		const shown = host;
		shown.show(request).then((yes) => {
			if (yes) params.onConfirm?.();
			else params.onClose?.();
		});
		return { dispose: () => shown.hide(request.id) };
	}

	override close(id: string): void {
		host?.hide(id);
		super.close(id);
	}
}

/**
 * Puts WebtopConfirmService in the library's place. Registered after the
 * presets, so it starts after the library's UI plugin has registered its
 * own service, and before anything has asked for one (that happens once the
 * sheet is drawn).
 */
class WebtopConfirmPlugin extends Plugin {
	static override pluginName = 'WEBTOP_CONFIRM_PLUGIN';
	static override type = UniverInstanceType.UNIVER_UNKNOWN;

	constructor(_config: unknown, protected readonly _injector: Injector) {
		super();
	}

	override onStarting(): void {
		try {
			this._injector.replace([IConfirmService, { useClass: WebtopConfirmService, lazy: true }]);
		} catch (e) {
			// Already asked for: the library's own dialog stays.
			console.warn('[Sheet] The confirmation dialogs stay the library\'s:', e);
		}
	}
}
setDependencies(WebtopConfirmPlugin, [Injector], 1);

/** The plugin to give `createUniver`, with the app's side of the questions. */
export function webtopConfirmPlugin(confirmHost: ConfirmHost): typeof WebtopConfirmPlugin {
	host = confirmHost;
	return WebtopConfirmPlugin;
}
