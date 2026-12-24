// What a new route file holds ("New File", extensions.new-file in app.yml): a
// route that logs what it is sent. Loaded by the Content Browser and the
// shell; see lib/new-file-types.ts.
//
// A route file under /etc/eip/routes is deployed as soon as it is written, so
// the route starts from a direct: endpoint, which does nothing until another route calls it.
// Its id and the endpoint are new each time: a route deployed under the id of
// another replaces it, and two routes cannot listen on one direct: endpoint.

export default function () {
	return {
		create(): string {
			const id = Array.from(crypto.getRandomValues(new Uint8Array(4)), (b) => b.toString(16).padStart(2, '0')).join('');
			return `<?xml version="1.0" encoding="UTF-8"?>
<camel>
  <route id="route-${id}">
    <from uri="direct:start-${id}"/>
    <log message="\${body}"/>
  </route>
</camel>
`;
		},
	};
}
