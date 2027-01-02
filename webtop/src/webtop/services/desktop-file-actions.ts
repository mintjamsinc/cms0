/**
 * Locking, referenceability and version control in the context menu of the
 * desktop's icons: which items a selection is offered, and what each does. The
 * rules are those of the Content Browser's menu (apps/content-browser/app.ts,
 * onContextMenu), so a file is offered the same on the desktop as in its folder.
 */
import type { ContentServiceGraphQL } from './content-service-graphql.js';
import type { LockInfo } from '../graphql/types.js';

/** What of a desktop item the actions go by. */
export interface DesktopFile {
	path: string;
	name: string;
	isCollection: boolean;
	isReferenceable: boolean;
	isLocked: boolean;
	lockInfo?: LockInfo | null;
	isVersionable: boolean;
	isCheckedOut: boolean;
	baseVersionName?: string | null;
}

interface FileAction {
	id: string;
	icon: string;
	/** The label: webtop.contextMenu.<label>, and its English text. */
	label: [string, string];
	/** The note when it failed: webtop.fileAction.<failed>, and its English text. */
	failed: [string, string];
	/** The items of the selection the action is for. None: it is not offered. */
	applies: (item: DesktopFile) => boolean;
	run: (content: ContentServiceGraphQL, item: DesktopFile) => Promise<unknown>;
}

const isFile = (item: DesktopFile) => !item.isCollection;

const ACTIONS: FileAction[] = [
	{
		// A file is always locked deep (its content is in jcr:content, which a
		// shallow lock would leave writable), a folder by this item alone.
		id: 'lock', icon: 'bi-lock', label: ['lock', 'Lock'], failed: ['lockFailed', 'Failed to lock'],
		applies: (item) => !item.isLocked,
		run: (content, item) => content.lockNode(item.path, { isDeep: isFile(item) }),
	},
	{
		id: 'lock-deep', icon: 'bi-lock-fill', label: ['lockDeep', 'Lock Including Contents'], failed: ['lockFailed', 'Failed to lock'],
		applies: (item) => item.isCollection && !item.isLocked,
		run: (content, item) => content.lockNode(item.path, { isDeep: true }),
	},
	{
		id: 'unlock', icon: 'bi-unlock', label: ['unlock', 'Unlock'], failed: ['unlockFailed', 'Failed to unlock'],
		applies: (item) => item.isLocked,
		run: (content, item) => content.unlockNode(item.path),
	},
	{
		id: 'enable-referenceable', icon: 'bi-link-45deg', label: ['enableReferenceable', 'Enable Referenceable'],
		failed: ['enableReferenceableFailed', 'Failed to enable referenceable'],
		applies: (item) => isFile(item) && !item.isReferenceable,
		run: (content, item) => content.addMixin(item.path, 'mix:referenceable'),
	},
	{
		// Not for a file under version control: mix:versionable needs it.
		id: 'disable-referenceable', icon: 'bi-link', label: ['disableReferenceable', 'Disable Referenceable'],
		failed: ['disableReferenceableFailed', 'Failed to disable referenceable'],
		applies: (item) => item.isReferenceable && !item.isVersionable,
		run: (content, item) => content.deleteMixin(item.path, 'mix:referenceable'),
	},
	{
		id: 'enable-version-control', icon: 'bi-clock-history', label: ['enableVersionControl', 'Enable Version Control'],
		failed: ['enableVersionControlFailed', 'Failed to enable version control'],
		applies: (item) => isFile(item) && !item.isVersionable,
		run: (content, item) => content.addVersionControl(item.path),
	},
	{
		id: 'checkout', icon: 'bi-box-arrow-up-right', label: ['checkout', 'Checkout'], failed: ['checkoutFailed', 'Failed to checkout'],
		applies: (item) => isFile(item) && item.isVersionable && !item.isCheckedOut,
		run: (content, item) => content.checkout(item.path),
	},
	{
		id: 'checkin', icon: 'bi-box-arrow-in-down-left', label: ['checkin', 'Checkin'], failed: ['checkinFailed', 'Failed to checkin'],
		applies: (item) => isFile(item) && item.isCheckedOut,
		run: (content, item) => content.checkin(item.path),
	},
	{
		id: 'checkpoint', icon: 'bi-save', label: ['checkpoint', 'Checkpoint'], failed: ['checkpointFailed', 'Failed to create checkpoint'],
		applies: (item) => isFile(item) && item.isCheckedOut,
		run: (content, item) => content.checkpoint(item.path),
	},
	{
		// Without a version to go back to there is nothing to cancel.
		id: 'uncheckout', icon: 'bi-x-circle', label: ['cancelCheckout', 'Cancel Checkout'],
		failed: ['cancelCheckoutFailed', 'Failed to cancel checkout'],
		applies: (item) => isFile(item) && item.isCheckedOut && item.baseVersionName !== 'jcr:rootVersion',
		run: (content, item) => content.uncheckout(item.path),
	},
];

type Translate = (id: string, params?: Record<string, unknown>, fallback?: string) => string;

/**
 * Whether the user can release the lock of the item, as the server decides
 * (JcrLockManager): the owner can, and an administrator on the owner's behalf
 * unless the lock belongs to a session.
 */
export function canUnlock(item: DesktopFile, isAdmin: boolean): boolean {
	if (!item.isLocked) return false;
	if (item.lockInfo?.isLockOwner) return true;
	return isAdmin && !item.lockInfo?.isSessionScoped;
}

/** The items of the menu for a selection, in the order of the Content Browser's. */
export function fileActionItems(selection: DesktopFile[], isAdmin: boolean, t: Translate) {
	return ACTIONS
		.filter((action) => selection.some(action.applies))
		.map((action) => ({
			id: action.id,
			label: t(`webtop.contextMenu.${action.label[0]}`, undefined, action.label[1]),
			icon: action.icon,
			// A lock nobody else can release is shown, and cannot be chosen.
			disabled: action.id === 'unlock' && !selection.some((item) => canUnlock(item, isAdmin)),
		}));
}

/** The items of the selection an action is carried out on; null when it is no action of these. */
export function fileActionTargets(actionId: string, selection: DesktopFile[], isAdmin: boolean): DesktopFile[] | null {
	const action = ACTIONS.find((a) => a.id === actionId);
	if (!action) return null;
	return selection.filter((item) => action.applies(item) && (actionId !== 'unlock' || canUnlock(item, isAdmin)));
}

/**
 * Carries out an action on each item in turn, up to the first that fails.
 * Resolves to the failure to show (named after its item when there were
 * several), or null.
 */
export async function runFileAction(
	actionId: string, targets: DesktopFile[], content: ContentServiceGraphQL, t: Translate,
): Promise<{ title: string; message: string } | null> {
	const action = ACTIONS.find((a) => a.id === actionId);
	if (!action) return null;
	for (const item of targets) {
		try {
			await action.run(content, item);
		} catch (error: any) {
			const title = t(`webtop.fileAction.${action.failed[0]}`, undefined, action.failed[1]);
			const message = error?.message || title;
			return { title, message: targets.length > 1 ? `${item.name}: ${message}` : message };
		}
	}
	return null;
}
