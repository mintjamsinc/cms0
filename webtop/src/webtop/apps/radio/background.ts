/**
 * Radio — the background page.
 *
 * Shown nowhere: the shell opens it for the first screen of the app that
 * connects (the window or the mini player) and ends it after the last one.
 * See engine.ts.
 */

import type { BackgroundInstance } from '../../services/webtop-service.js';
import { RadioEngine } from './engine.js';
import { LibraryStore } from './library.js';

window.backgroundLaunch = async (background: BackgroundInstance): Promise<RadioEngine> => {
	const { api, currentUser } = background;
	const engine = new RadioEngine(new LibraryStore({
		userId: currentUser?.id || '',
		db: api.db,
		content: api.systemContent,
		eventHub: api.systemEventHub,
	}));
	background.setBeforeEndCallback(() => engine.end());
	await engine.start();
	return engine;
};
