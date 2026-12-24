// What a new sheet holds ("New File", extensions.new-file in app.yml).
// Loaded by the Content Browser and the shell; see lib/new-file-types.ts.
import { EMPTY_SHEET_CONTENT } from './sheet-document.js';

export default function () {
	return {
		create: () => EMPTY_SHEET_CONTENT,
	};
}
