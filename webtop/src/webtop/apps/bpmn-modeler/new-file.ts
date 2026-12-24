// What a new BPMN file holds ("New File", extensions.new-file in app.yml): a
// process with its start event. Loaded by the Content Browser and the shell;
// see lib/new-file-types.ts.
//
// A file made under /etc/bpm/processes is deployed at once, so the process is
// not executable: the engine makes no definition of it until "Is Executable"
// is turned on in the modeler. Its id is new each time, since a process
// deployed under the id of another becomes that one's next version.

function randomId(): string {
	return Array.from(crypto.getRandomValues(new Uint8Array(4)), (b) => b.toString(16).padStart(2, '0')).join('');
}

function escapeXml(text: string): string {
	return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

export default function () {
	return {
		create(file: { name: string }): string {
			const process = `Process_${randomId()}`;
			const start = `StartEvent_${randomId()}`;
			return `<?xml version="1.0" encoding="UTF-8"?>
<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
                  xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI"
                  xmlns:dc="http://www.omg.org/spec/DD/20100524/DC"
                  xmlns:di="http://www.omg.org/spec/DD/20100524/DI"
                  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                  xmlns:operaton="http://operaton.org/schema/1.0/bpmn"
                  id="Definitions_1" targetNamespace="http://bpmn.io/schema/bpmn">
  <bpmn:process id="${process}" name="${escapeXml(file.name.replace(/\.bpmn$/i, ''))}" isExecutable="false">
    <bpmn:startEvent id="${start}"/>
  </bpmn:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_1">
    <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="${process}">
      <bpmndi:BPMNShape id="${start}_di" bpmnElement="${start}">
        <dc:Bounds x="180" y="160" width="36" height="36"/>
      </bpmndi:BPMNShape>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn:definitions>
`;
		},
	};
}
