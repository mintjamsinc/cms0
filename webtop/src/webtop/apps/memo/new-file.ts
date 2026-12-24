// What a new memo holds ("New File", extensions.new-file in app.yml): the
// empty document the app itself starts a memo with. Loaded by the Content
// Browser and the shell (see lib/new-file-types.ts), so it does not import
// memo-document.ts, which would bring the editor along.

export default function () {
	return {
		create: () => JSON.stringify({ version: 1, type: 'tiptap', doc: { type: 'doc', content: [{ type: 'paragraph' }] } }),
	};
}
