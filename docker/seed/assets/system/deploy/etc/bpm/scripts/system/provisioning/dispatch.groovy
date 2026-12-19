// Queues the application of the provisioning descriptors the initiator
// chose.
//
// Invoked by the "Dispatch Application" service task of
// provisioning-apply.bpmn via CmsDelegate with
// runAs=provisioning-service-user. Because the session user is the service
// account, the ADMIN GATE below validates the process *initiator* — the start
// form's role check is display control only — and ProvisioningAPI checks the
// role again for the user it acts for.
//
// The application runs as a background job (ProvisioningAPI.requestApply):
// it reads the descriptors again, refuses everything when one has changed
// since the start form showed it or has an error, and applies them together.
// The progress form watches the job; this script only queues it. The re-run
// path comes back here and queues a new job for the same selection.
//
// Inputs (process variables):
//   initiator             - set by operaton:initiator on the start event
//   provisioningSelection - JSON list of { source, name, sha256 } (start form)
// Outputs:
//   jobId                 - the application job; jobProgress(jobId) follows it

import org.operaton.bpm.engine.delegate.BpmnError;

if (!initiator) {
	throw new BpmnError('provisioning.apply.unauthorized', 'The process has no initiator.');
}

// ---- ADMIN GATE -----------------------------------------------------------
def user = repositorySession.getIdentityProvider().getUser(initiator);
if (user == null || !user.hasRole('administrator')) {
	log.warn("Provisioning rejected: '${initiator}' does not have the administrator role.");
	throw new BpmnError('provisioning.apply.unauthorized',
			"User '${initiator}' is not permitted to apply provisioning descriptors.");
}

// ---- Dispatch -------------------------------------------------------------
jobId = ProvisioningAPI.requestApply(provisioningSelection, initiator);
log.info("Provisioning queued by '${initiator}': job ${jobId}");
