// What a new HTML file holds ("New File", extensions.new-file in app.yml): an
// empty page titled after the file. The other types of the Text Editor start
// empty and do not name this module. Loaded by the Content Browser and the
// shell; see lib/new-file-types.ts.

function escapeHtml(text: string): string {
	return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

export default function (ctx: { locale: string | null }) {
	return {
		create: (file: { name: string }) => `<!DOCTYPE html>
<html lang="${escapeHtml(ctx.locale || 'en')}">
<head>
	<meta charset="UTF-8">
	<meta name="viewport" content="width=device-width, initial-scale=1">
	<title>${escapeHtml(file.name.replace(/\.html$/i, ''))}</title>
</head>
<body>

</body>
</html>
`,
	};
}
