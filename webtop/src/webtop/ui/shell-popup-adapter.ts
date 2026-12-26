// Popup adapter backed by the webtop shell popup API (instance.popup), so
// wt-select menus and wt-autocomplete matches escape the app window's iframe. Every app wires it the
// same way, as soon as the shell hands over the application instance:
//
//     import { initUi } from '../../ui/index.js';
//     import { createShellPopupAdapter } from '../../ui/shell-popup-adapter.js';
//
//     window.appLaunch = async (instance) => {
//         initUi({ popupAdapter: createShellPopupAdapter(instance) });
//         ...
//     };
//
// A page inside a frame of the app's window (a BPMN form in the Tasks app)
// cannot reach the shell itself: the app makes it an adapter with
// createFramePopupAdapter(), which opens the same popups from the frame.
//
// Environments without a shell (the gallery) skip this and wt-select falls
// back to its inline menu.

import {
	UiPopupAdapter,
	UiSelectPopupRequest,
	UiSuggestionPopupHandle,
	UiSuggestionPopupItem,
	UiSuggestionPopupRequest,
} from './ui-config.js';

function suggestionRows(items: UiSuggestionPopupItem[]): any[] {
	const rows = items.map((item, index) => ({
		id: String(index),
		label: item.label,
		description: item.description,
		icon: item.icon,
		highlighted: !!item.highlighted,
		disabled: !!item.disabled,
	}));
	if (!items.some((item) => item.group)) {
		return rows;
	}
	const groups: { label: string; items: any[] }[] = [];
	items.forEach((item, index) => {
		const label = item.group || '';
		if (groups.length === 0 || groups[groups.length - 1].label !== label) {
			groups.push({ label, items: [] });
		}
		groups[groups.length - 1].items.push(rows[index]);
	});
	return groups;
}

/** The adapter of a frame inside the app's window. */
export interface FramePopupAdapter extends UiPopupAdapter {
	/** Closes every popup the frame's page still has open. */
	closeAll(): void;
}

interface AnchorRect {
	left: number;
	top: number;
	right: number;
	bottom: number;
	width: number;
	height: number;
}

function buildAdapter(instance: any, frame: (() => Element | null) | null): FramePopupAdapter {
	// The popups still open, so that a frame whose page goes away can close them.
	const open = new Set<{ close(): void }>();

	// The shell places a popup by a rectangle in the app window's own
	// viewport. An anchor inside a frame is measured in the frame's viewport,
	// so the frame's place in the window is added.
	function anchorOf(element: HTMLElement): AnchorRect {
		const rect = element.getBoundingClientRect();
		const origin = frame?.()?.getBoundingClientRect();
		const dx = origin ? origin.left : 0;
		const dy = origin ? origin.top : 0;
		return {
			left: rect.left + dx,
			top: rect.top + dy,
			right: rect.right + dx,
			bottom: rect.bottom + dy,
			width: rect.width,
			height: rect.height,
		};
	}

	function track(handle: any): void {
		open.add(handle);
		Promise.resolve(handle.result).catch(() => undefined).then(() => open.delete(handle));
	}

	return {
		openSelect(request: UiSelectPopupRequest): void {
			if (!instance?.popup) {
				return;
			}
			const rect = anchorOf(request.anchor);
			const handle = instance.popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				maxHeight: 360,
				// Option values may be any type (including ''), so items are
				// addressed by index and mapped back on selection.
				items: request.options.map((option, index) => ({
					id: String(index),
					label: option.label,
					selected: option.value === request.value,
					disabled: !!option.disabled,
				})),
			});
			track(handle);
			Promise.resolve(handle.result).then((id: any) => {
				if (id == null) {
					return;
				}
				const option = request.options[Number(id)];
				if (option && !option.disabled) {
					request.onSelect(option.value);
				}
			}).catch(() => {
				// Popup dismissed.
			});
		},
		openSuggestions(request: UiSuggestionPopupRequest): UiSuggestionPopupHandle | null {
			if (!instance?.popup) {
				return null;
			}
			const rect = anchorOf(request.anchor);
			const handle = instance.popup.open({
				anchor: rect,
				placement: 'bottom-start',
				minWidth: rect.width,
				maxHeight: 360,
				items: suggestionRows(request.items),
			});
			track(handle);
			// close() resolves the result with null too; that is not a dismissal.
			let closed = false;
			Promise.resolve(handle.result).then((id: any) => {
				if (closed) {
					return;
				}
				closed = true;
				if (id == null) {
					request.onDismiss();
				} else {
					request.onPick(Number(id));
				}
			}).catch(() => {
				// Popup dismissed.
			});
			return {
				update(items: UiSuggestionPopupItem[]): void {
					if (!closed) {
						handle.update(suggestionRows(items));
					}
				},
				close(): void {
					if (!closed) {
						closed = true;
						handle.close();
					}
				},
			};
		},
		closeAll(): void {
			for (const handle of Array.from(open)) {
				try {
					handle.close();
				} catch {
					// Already gone.
				}
			}
			open.clear();
		},
	};
}

export function createShellPopupAdapter(instance: any): UiPopupAdapter {
	return buildAdapter(instance, null);
}

/**
 * The adapter for a page shown in a frame of the app's window, such as a BPMN
 * form in the Tasks app. `frame` answers the frame element (or null while
 * there is none); its place in the window is added to every anchor, which the
 * page measures in its own viewport. The page hands the adapter to initUi()
 * as an app does; the app calls closeAll() when the frame's page goes away.
 */
export function createFramePopupAdapter(instance: any, frame: () => Element | null): FramePopupAdapter {
	return buildAdapter(instance, frame);
}
