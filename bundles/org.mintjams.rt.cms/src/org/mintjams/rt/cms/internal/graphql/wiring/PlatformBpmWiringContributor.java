/*
 * Copyright (c) 2026 MintJams Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.mintjams.rt.cms.internal.graphql.wiring;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.jcr.Node;

import org.operaton.bpm.engine.AuthorizationException;
import org.operaton.bpm.engine.OptimisticLockingException;
import org.operaton.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.operaton.bpm.engine.impl.persistence.entity.TaskEntity;
import org.mintjams.rt.cms.internal.graphql.ConflictException;
import org.operaton.bpm.engine.EntityTypes;
import org.operaton.bpm.engine.ProcessEngine;
import org.operaton.bpm.engine.history.HistoricActivityInstance;
import org.operaton.bpm.engine.history.HistoricProcessInstance;
import org.operaton.bpm.engine.history.HistoricProcessInstanceQuery;
import org.operaton.bpm.engine.history.HistoricTaskInstance;
import org.operaton.bpm.engine.history.UserOperationLogEntry;
import org.operaton.bpm.engine.impl.history.event.HistoryEventTypes;
import org.operaton.bpm.engine.history.HistoricVariableInstance;
import org.operaton.bpm.engine.migration.MigrationInstruction;
import org.operaton.bpm.engine.migration.MigrationInstructionsBuilder;
import org.operaton.bpm.engine.migration.MigrationPlan;
import org.operaton.bpm.engine.migration.MigrationPlanBuilder;
import org.operaton.bpm.engine.repository.Deployment;
import org.operaton.bpm.engine.repository.DeploymentBuilder;
import org.operaton.bpm.engine.repository.ProcessDefinition;
import org.operaton.bpm.engine.repository.ProcessDefinitionQuery;
import org.operaton.bpm.engine.runtime.Incident;
import org.operaton.bpm.engine.runtime.IncidentQuery;
import org.operaton.bpm.engine.runtime.Job;
import org.operaton.bpm.engine.runtime.ProcessInstance;
import org.operaton.bpm.engine.task.Comment;
import org.operaton.bpm.engine.task.IdentityLink;
import org.operaton.bpm.engine.task.IdentityLinkType;
import org.operaton.bpm.engine.task.Task;
import org.operaton.bpm.engine.task.TaskQuery;
import org.operaton.bpm.engine.variable.Variables;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.bpm.StartForms;
import org.mintjams.rt.cms.internal.bpm.record.ProcessRecords;
import org.mintjams.rt.cms.internal.job.JobNodes;
import org.mintjams.rt.cms.internal.job.JobStatus;
import org.mintjams.rt.cms.internal.graphql.type.PrincipalDisplayNameResolver;
import org.mintjams.rt.cms.internal.job.bpm.MigrateInstancesJob;
import org.mintjams.rt.cms.internal.util.ISO8601;

import graphql.language.OperationDefinition;
import graphql.schema.DataFetcher;
import graphql.schema.DataFetchingEnvironment;
import org.mintjams.rt.cms.internal.graphql.GraphQLExecutionContext;

/**
 * Contributes the platform's built-in BPM GraphQL schema — the
 * graphql-java migration target of the handmade {@code BpmQueryExecutor} /
 * {@code BpmMutationExecutor} — to the unified per-workspace
 * {@link org.mintjams.rt.cms.internal.graphql.engine.WorkspaceGraphQLEngineProvider}.
 *
 * <p>It is a side-by-side reimplementation: its SDL ({@code bpm-schema.graphqls})
 * {@code extend}s the core Query/Mutation roots, and its {@link DataFetcher}s
 * obtain the per-workspace {@code ProcessEngine} exactly as the handmade
 * executors do ({@code CmsService.getWorkspaceProcessEngineProvider(ws)
 * .getProcessEngine()}), running under the request's workspace from
 * {@link GraphQLExecutionContext}. Engine objects are projected into the same
 * flat maps the handmade engine produced (graphql-java then serves whatever the
 * client selects).
 *
 * <p>Coverage (all reads): process-definition / process-instance reads
 * ({@code processDefinition(s)}, {@code processDefinitionXml},
 * {@code processInstance(s)}, {@code activityHistory}), task reads
 * ({@code task}, {@code tasks}, {@code taskCounts}) and incident reads
 * ({@code incident}, {@code incidents}); process-instance mutations
 * ({@code startProcess}, suspend/activate/cancel/delete, {@code setProcessVariables})
 * and task mutations ({@code claimTask}, {@code unclaimTask}, {@code assignTask},
 * {@code setTaskAssignee}, {@code delegateTask}, {@code completeTask},
 * {@code setTaskVariables}, {@code addTaskComment}), and deployment/definition
 * mutations ({@code deployProcess}, {@code deleteDeployment},
 * {@code suspendProcessDefinition}, {@code activateProcessDefinition}),
 * incident mutations ({@code setJobRetries}, {@code resolveIncident},
 * {@code setIncidentAnnotation}) and migration mutations
 * ({@code createMigrationPlan}, and {@code migrateProcessInstance}, which
 * queues a CMS {@code MigrateInstancesJob}). The BPM subscription retyping
 * follows. All mutations run under the caller's identity (see
 * {@link #asCaller}). The engine checks no permission, so each one checks the
 * caller itself: see {@link #requireAdministrator}, {@link #requireAssignee} and
 * {@link #requireCandidate}.
 */
public final class PlatformBpmWiringContributor implements WiringContributor {

	private static final String SCHEMA_RESOURCE = "/org/mintjams/rt/cms/internal/graphql/engine/schema/bpm-schema.graphqls";

	@Override
	public SchemaContribution contribute(String workspaceName) throws Exception {
		return new SchemaContribution()
				.sdl(loadSchema())
				.domain("bpm", "Processes and tasks (BPM): definitions, instances, tasks, forms, history.")
				.dataFetcher("Query", "processDefinition",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processDefinition)
				.dataFetcher("Query", "processDefinitions",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processDefinitions)
				.dataFetcher("Query", "processDefinitionXml",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processDefinitionXml)
				.dataFetcher("Query", "processInstance",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processInstance)
				.dataFetcher("Query", "processInstances",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processInstances)
				.dataFetcher("Query", "activityHistory",
						(DataFetcher<Object>) PlatformBpmWiringContributor::activityHistory)
				.dataFetcher("Query", "processHistoryAccess",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processHistoryAccess)
				.dataFetcher("Query", "processHistory",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processHistory)
				.dataFetcher("Query", "processHistoryEntry",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processHistoryEntry)
				.dataFetcher("ProcessHistoryEntry", "steps",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processHistorySteps)
				.dataFetcher("ProcessHistoryEntry", "app",
						(DataFetcher<Object>) PlatformBpmWiringContributor::historyApp)
				.dataFetcher("ProcessHistoryEntry", "subject",
						(DataFetcher<Object>) PlatformBpmWiringContributor::historySubject)
				.dataFetcher("ProcessHistoryEntry", "latestRecord",
						(DataFetcher<Object>) PlatformBpmWiringContributor::historyLatestRecord)
				.dataFetcher("ProcessHistoryEntry", "records",
						(DataFetcher<Object>) PlatformBpmWiringContributor::historyRecords)
				.dataFetcher("ProcessHistoryEntry", "comments",
						(DataFetcher<Object>) PlatformBpmWiringContributor::historyComments)
				.dataFetcher("ProcessHistoryEntry", "latestComment",
						(DataFetcher<Object>) PlatformBpmWiringContributor::historyLatestComment)
				.dataFetcher("Query", "processCommentsEnabled",
						(DataFetcher<Object>) PlatformBpmWiringContributor::processCommentsEnabled)
				.dataFetcher("Task", "assigneeDisplayName",
						(DataFetcher<Object>) PlatformBpmWiringContributor::taskAssigneeDisplayName)
				.dataFetcher("Task", "app", (DataFetcher<Object>) PlatformBpmWiringContributor::taskApp)
				.dataFetcher("Task", "subject", (DataFetcher<Object>) PlatformBpmWiringContributor::taskSubject)
				.dataFetcher("Task", "latestRecord",
						(DataFetcher<Object>) PlatformBpmWiringContributor::taskLatestRecord)
				.dataFetcher("Task", "comments",
						(DataFetcher<Object>) PlatformBpmWiringContributor::taskComments)
				.dataFetcher("Task", "latestComment",
						(DataFetcher<Object>) PlatformBpmWiringContributor::taskLatestComment)
				.dataFetcher("ProcessDefinition", "app",
						(DataFetcher<Object>) PlatformBpmWiringContributor::definitionApp)
				.dataFetcher("ProcessDefinition", "startFormReadable",
						(DataFetcher<Object>) PlatformBpmWiringContributor::definitionStartFormReadable)
				.dataFetcher("Query", "task", (DataFetcher<Object>) PlatformBpmWiringContributor::task)
				.dataFetcher("Query", "tasks", (DataFetcher<Object>) PlatformBpmWiringContributor::tasks)
				.dataFetcher("Query", "taskCounts", (DataFetcher<Object>) PlatformBpmWiringContributor::taskCounts)
				.dataFetcher("Query", "incident", (DataFetcher<Object>) PlatformBpmWiringContributor::incident)
				.dataFetcher("Query", "incidents", (DataFetcher<Object>) PlatformBpmWiringContributor::incidents)
				.dataFetcher("Mutation", "startProcess",
						(DataFetcher<Object>) PlatformBpmWiringContributor::startProcess)
				.dataFetcher("Mutation", "suspendProcessInstance",
						(DataFetcher<Object>) PlatformBpmWiringContributor::suspendProcessInstance)
				.dataFetcher("Mutation", "activateProcessInstance",
						(DataFetcher<Object>) PlatformBpmWiringContributor::activateProcessInstance)
				.dataFetcher("Mutation", "cancelProcessInstance",
						(DataFetcher<Object>) PlatformBpmWiringContributor::cancelProcessInstance)
				.dataFetcher("Mutation", "deleteProcessInstance",
						(DataFetcher<Object>) PlatformBpmWiringContributor::deleteProcessInstance)
				.dataFetcher("Mutation", "setProcessVariables",
						(DataFetcher<Object>) PlatformBpmWiringContributor::setProcessVariables)
				.dataFetcher("Mutation", "claimTask",
						(DataFetcher<Object>) PlatformBpmWiringContributor::claimTask)
				.dataFetcher("Mutation", "unclaimTask",
						(DataFetcher<Object>) PlatformBpmWiringContributor::unclaimTask)
				.dataFetcher("Mutation", "assignTask",
						(DataFetcher<Object>) PlatformBpmWiringContributor::assignTask)
				.dataFetcher("Mutation", "setTaskAssignee",
						(DataFetcher<Object>) PlatformBpmWiringContributor::setTaskAssignee)
				.dataFetcher("Mutation", "delegateTask",
						(DataFetcher<Object>) PlatformBpmWiringContributor::delegateTask)
				.dataFetcher("Mutation", "completeTask",
						(DataFetcher<Object>) PlatformBpmWiringContributor::completeTask)
				.dataFetcher("Mutation", "setTaskVariables",
						(DataFetcher<Object>) PlatformBpmWiringContributor::setTaskVariables)
				.dataFetcher("Mutation", "addTaskComment",
						(DataFetcher<Object>) PlatformBpmWiringContributor::addTaskComment)
				.dataFetcher("Mutation", "deployProcess",
						(DataFetcher<Object>) PlatformBpmWiringContributor::deployProcess)
				.dataFetcher("Mutation", "deleteDeployment",
						(DataFetcher<Object>) PlatformBpmWiringContributor::deleteDeployment)
				.dataFetcher("Mutation", "suspendProcessDefinition",
						(DataFetcher<Object>) PlatformBpmWiringContributor::suspendProcessDefinition)
				.dataFetcher("Mutation", "activateProcessDefinition",
						(DataFetcher<Object>) PlatformBpmWiringContributor::activateProcessDefinition)
				.dataFetcher("Mutation", "setJobRetries",
						(DataFetcher<Object>) PlatformBpmWiringContributor::setJobRetries)
				.dataFetcher("Mutation", "resolveIncident",
						(DataFetcher<Object>) PlatformBpmWiringContributor::resolveIncident)
				.dataFetcher("Mutation", "setIncidentAnnotation",
						(DataFetcher<Object>) PlatformBpmWiringContributor::setIncidentAnnotation)
				.dataFetcher("Mutation", "createMigrationPlan",
						(DataFetcher<Object>) PlatformBpmWiringContributor::createMigrationPlan)
				.dataFetcher("Mutation", "migrateProcessInstance",
						(DataFetcher<Object>) PlatformBpmWiringContributor::migrateProcessInstance);
	}

	// ---- queries -----------------------------------------------------------

	private static Object processDefinition(DataFetchingEnvironment environment) {
		ProcessEngine engine = engine(environment);
		String id = environment.getArgument("id");
		String key = environment.getArgument("key");
		Integer version = environment.getArgument("version");

		ProcessDefinitionQuery q = engine.getRepositoryService().createProcessDefinitionQuery();
		if (id != null) {
			q.processDefinitionId(id);
		} else if (key != null) {
			q.processDefinitionKey(key);
			if (version != null) {
				q.processDefinitionVersion(version);
			} else {
				q.latestVersion();
			}
		}
		ProcessDefinition def = q.singleResult();
		return (def != null) ? mapProcessDefinition(engine, def) : null;
	}

	private static Object processDefinitions(DataFetchingEnvironment environment) {
		ProcessEngine engine = engine(environment);
		int first = firstArg(environment, 100);
		String after = environment.getArgument("after");
		String key = environment.getArgument("key");
		String name = environment.getArgument("name");
		Boolean latestVersion = environment.getArgument("latestVersion");
		Boolean suspended = environment.getArgument("suspended");

		ProcessDefinitionQuery q = engine.getRepositoryService().createProcessDefinitionQuery();
		if (key != null && !key.isEmpty()) {
			q.processDefinitionKeyLike("%" + key + "%");
		}
		if (name != null && !name.isEmpty()) {
			q.processDefinitionNameLike("%" + name + "%");
		}
		if (Boolean.TRUE.equals(latestVersion)) {
			q.latestVersion();
		}
		if (Boolean.TRUE.equals(suspended)) {
			q.suspended();
		} else if (Boolean.FALSE.equals(suspended)) {
			q.active();
		}
		q.orderByProcessDefinitionKey().asc().orderByProcessDefinitionVersion().desc();

		List<Map<String, Object>> items = new ArrayList<>();
		for (ProcessDefinition def : q.list()) {
			items.add(mapProcessDefinition(engine, def));
		}
		return connection(items, first, after);
	}

	private static Object processDefinitionXml(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = environment.getArgument("id");
		if (id == null || id.isEmpty()) {
			return null;
		}
		ProcessEngine engine = engine(environment);
		ProcessDefinition def = engine.getRepositoryService().createProcessDefinitionQuery()
				.processDefinitionId(id).singleResult();
		if (def == null) {
			return null;
		}
		try (InputStream is = engine.getRepositoryService().getProcessModel(id)) {
			return new String(is.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static Object processInstance(DataFetchingEnvironment environment) throws Exception {
		String id = environment.getArgument("id");
		if (id == null || id.isEmpty()) {
			return null;
		}
		ProcessEngine engine = engine(environment);
		HistoricProcessInstance historic = engine.getHistoryService()
				.createHistoricProcessInstanceQuery().processInstanceId(id).singleResult();
		if (historic == null) {
			return null;
		}
		boolean withVariables = environment.getSelectionSet().contains("variables");
		if (withVariables) {
			requireInvolved(callerSession(environment), engine, id);
		}
		return mapHistoricProcessInstance(engine, historic, withVariables);
	}

	private static Object processInstances(DataFetchingEnvironment environment) {
		ProcessEngine engine = engine(environment);
		int first = firstArg(environment, 20);
		String after = environment.getArgument("after");
		String definitionKey = environment.getArgument("definitionKey");
		String definitionId = environment.getArgument("definitionId");
		String businessKey = environment.getArgument("businessKey");
		Boolean active = environment.getArgument("active");
		Boolean suspended = environment.getArgument("suspended");
		Boolean withIncidents = environment.getArgument("withIncidents");
		String startedBefore = environment.getArgument("startedBefore");
		String startedAfter = environment.getArgument("startedAfter");

		HistoricProcessInstanceQuery q = engine.getHistoryService().createHistoricProcessInstanceQuery();
		if (definitionKey != null && !definitionKey.isEmpty()) {
			q.processDefinitionKey(definitionKey);
		}
		if (definitionId != null && !definitionId.isEmpty()) {
			q.processDefinitionId(definitionId);
		}
		if (businessKey != null && !businessKey.isEmpty()) {
			q.processInstanceBusinessKey(businessKey);
		}
		if (Boolean.TRUE.equals(active)) {
			q.unfinished();
		} else if (Boolean.FALSE.equals(active)) {
			q.finished();
		}
		if (startedBefore != null && !startedBefore.isEmpty()) {
			q.startedBefore(parseDate(startedBefore));
		}
		if (startedAfter != null && !startedAfter.isEmpty()) {
			q.startedAfter(parseDate(startedAfter));
		}
		if (Boolean.TRUE.equals(withIncidents)) {
			q.withIncidents();
		}
		q.orderByProcessInstanceStartTime().desc();

		List<HistoricProcessInstance> instances = q.list();
		if (suspended != null) {
			// Historic query has no direct suspended filter — post-filter on state.
			List<HistoricProcessInstance> filtered = new ArrayList<>();
			for (HistoricProcessInstance inst : instances) {
				boolean isSuspended = inst.getState() != null && inst.getState().contains("SUSPENDED");
				if (suspended.equals(isSuspended)) {
					filtered.add(inst);
				}
			}
			instances = filtered;
		}

		List<Map<String, Object>> items = new ArrayList<>();
		for (HistoricProcessInstance inst : instances) {
			items.add(mapHistoricProcessInstance(engine, inst, false));
		}
		return connection(items, first, after);
	}

	private static Object activityHistory(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String processInstanceId = environment.getArgument("processInstanceId");
		if (processInstanceId == null || processInstanceId.isEmpty()) {
			throw new IllegalArgumentException("processInstanceId is required");
		}
		ProcessEngine engine = engine(environment);
		List<Map<String, Object>> items = new ArrayList<>();
		for (HistoricActivityInstance act : engine.getHistoryService().createHistoricActivityInstanceQuery()
				.processInstanceId(processInstanceId).orderByHistoricActivityInstanceStartTime().asc().list()) {
			Map<String, Object> m = new HashMap<>();
			m.put("id", act.getId());
			m.put("activityId", act.getActivityId());
			m.put("activityName", act.getActivityName());
			m.put("activityType", act.getActivityType());
			m.put("processInstanceId", act.getProcessInstanceId());
			m.put("startTime", formatDate(act.getStartTime()));
			m.put("endTime", (act.getEndTime() != null) ? formatDate(act.getEndTime()) : null);
			m.put("durationInMillis", act.getDurationInMillis());
			m.put("canceled", act.isCanceled());
			m.put("completeScope", act.isCompleteScope());
			items.add(m);
		}
		return items;
	}

	// ---- queries: process history, scoped to the caller ---------------------

	/** Upper bound on the instances a history listing considers, newest first. */
	private static final int HISTORY_SCAN_LIMIT = 1000;

	/** What the caller may see of the process history, for the client to shape its view. */
	private static Object processHistoryAccess(DataFetchingEnvironment environment) throws Exception {
		ProcessEngine engine = engine(environment);
		Map<String, Object> m = new HashMap<>();
		m.put("all", isAdminOrSupervisor(callerSession(environment)));
		m.put("operationsRecorded", operationsRecorded(engine));
		return m;
	}

	/**
	 * Whether the engine records the user operation log — who claimed, released,
	 * reassigned or completed a task, step by step: at history level
	 * {@code audit} (as a workspace runs it, see WorkspaceAuditHistoryLevel) and
	 * {@code full}.
	 */
	private static boolean operationsRecorded(ProcessEngine engine) {
		try {
			return ((ProcessEngineConfigurationImpl) engine.getProcessEngineConfiguration()).getHistoryLevel()
					.isHistoryEventProduced(HistoryEventTypes.USER_OPERATION_LOG, null);
		} catch (Exception ex) {
			return false;
		}
	}

	/**
	 * Process instances, running and finished, newest first — the history the
	 * Tasks app shows.
	 *
	 * <p>The scope is decided here, from the caller's session, never from what the
	 * client sends about who it is: {@code MINE} (the default) is limited to the
	 * instances the caller started or held a task in; {@code ALL} is refused
	 * unless the caller is an Admin or a Supervisor. Process variables are not
	 * part of the result on purpose: they carry what other participants entered.
	 */
	private static Object processHistory(DataFetchingEnvironment environment) throws Exception {
		ProcessEngine engine = engine(environment);
		javax.jcr.Session session = callerSession(environment);
		String userId = session.getUserID();
		int first = firstArg(environment, 50);
		String after = environment.getArgument("after");
		boolean all = "ALL".equals(String.valueOf((Object) environment.getArgument("scope")));
		if (all && !isAdminOrSupervisor(session)) {
			throw new javax.jcr.AccessDeniedException(
					"Only an administrator or a supervisor can view the history of every process.");
		}

		Map<String, HistoricProcessInstance> found = new LinkedHashMap<>();
		if (all) {
			for (HistoricProcessInstance inst : historyQuery(engine, environment)
					.orderByProcessInstanceStartTime().desc().listPage(0, HISTORY_SCAN_LIMIT)) {
				found.put(inst.getId(), inst);
			}
		} else {
			for (HistoricProcessInstance inst : historyQuery(engine, environment).startedBy(userId)
					.orderByProcessInstanceStartTime().desc().listPage(0, HISTORY_SCAN_LIMIT)) {
				found.put(inst.getId(), inst);
			}
			Set<String> ids = heldTaskInstanceIds(engine, userId);
			ids.removeAll(found.keySet());
			if (!ids.isEmpty()) {
				for (HistoricProcessInstance inst : historyQuery(engine, environment).processInstanceIds(ids)
						.orderByProcessInstanceStartTime().desc().listPage(0, HISTORY_SCAN_LIMIT)) {
					found.put(inst.getId(), inst);
				}
			}
		}

		List<HistoricProcessInstance> sorted = new ArrayList<>(found.values());
		sorted.sort((a, b) -> {
			Date x = a.getStartTime();
			Date y = b.getStartTime();
			if (x == null || y == null) {
				return (x == null) ? ((y == null) ? 0 : 1) : -1;
			}
			return y.compareTo(x);
		});
		PrincipalDisplayNameResolver resolver = displayNames(environment);
		List<Map<String, Object>> items = new ArrayList<>();
		for (HistoricProcessInstance inst : sorted) {
			items.add(mapHistoryEntry(inst, resolver));
		}
		return connection(items, first, after);
	}

	/** A single history entry, or {@code null} when it does not exist or the caller was not involved in it. */
	private static Object processHistoryEntry(DataFetchingEnvironment environment) throws Exception {
		String id = environment.getArgument("id");
		if (id == null || id.isEmpty()) {
			return null;
		}
		ProcessEngine engine = engine(environment);
		javax.jcr.Session session = callerSession(environment);
		String userId = session.getUserID();
		HistoricProcessInstance inst = engine.getHistoryService().createHistoricProcessInstanceQuery()
				.processInstanceId(id).singleResult();
		if (inst == null) {
			return null;
		}
		if (!isAdminOrSupervisor(session) && !userId.equals(inst.getStartUserId())
				&& !heldTaskIn(engine, id, userId)) {
			// Not theirs: indistinguishable from an instance that does not exist.
			return null;
		}
		return mapHistoryEntry(inst, displayNames(environment));
	}

	/** Whether the user holds or held a task of the process instance (see {@link #heldTaskInstanceIds}). */
	private static boolean heldTaskIn(ProcessEngine engine, String processInstanceId, String userId) {
		if (engine.getHistoryService().createHistoricTaskInstanceQuery()
				.processInstanceId(processInstanceId).taskAssignee(userId).count() > 0) {
			return true;
		}
		try {
			return engine.getHistoryService().createHistoricTaskInstanceQuery()
					.processInstanceId(processInstanceId).taskInvolvedUser(userId).count() > 0;
		} catch (Exception ignore) {
			// no identity link history at this level
			return false;
		}
	}

	/** The filters of {@code processHistory}, applied to a fresh query. */
	private static HistoricProcessInstanceQuery historyQuery(ProcessEngine engine, DataFetchingEnvironment environment) {
		HistoricProcessInstanceQuery q = engine.getHistoryService().createHistoricProcessInstanceQuery();
		String definitionKey = environment.getArgument("definitionKey");
		if (definitionKey != null && !definitionKey.isEmpty()) {
			q.processDefinitionKey(definitionKey);
		}
		Boolean finished = environment.getArgument("finished");
		if (Boolean.TRUE.equals(finished)) {
			q.finished();
		} else if (Boolean.FALSE.equals(finished)) {
			q.unfinished();
		}
		String startedAfter = environment.getArgument("startedAfter");
		if (startedAfter != null && !startedAfter.isEmpty()) {
			q.startedAfter(parseDate(startedAfter));
		}
		String startedBefore = environment.getArgument("startedBefore");
		if (startedBefore != null && !startedBefore.isEmpty()) {
			q.startedBefore(parseDate(startedBefore));
		}
		return q;
	}

	/**
	 * The process instances the user held a task in. A task only remembers its
	 * last assignee, so a user who released a task or passed it on is found by
	 * the identity link history, kept at {@code audit} and {@code full}: below
	 * that, and for what ran before it was kept, only the last assignee counts.
	 */
	private static Set<String> heldTaskInstanceIds(ProcessEngine engine, String userId) {
		Set<String> ids = new HashSet<>();
		for (HistoricTaskInstance task : engine.getHistoryService().createHistoricTaskInstanceQuery()
				.taskAssignee(userId).orderByHistoricActivityInstanceStartTime().desc()
				.listPage(0, HISTORY_SCAN_LIMIT)) {
			if (task.getProcessInstanceId() != null) {
				ids.add(task.getProcessInstanceId());
			}
		}
		try {
			for (HistoricTaskInstance task : engine.getHistoryService().createHistoricTaskInstanceQuery()
					.taskInvolvedUser(userId).orderByHistoricActivityInstanceStartTime().desc()
					.listPage(0, HISTORY_SCAN_LIMIT)) {
				if (task.getProcessInstanceId() != null) {
					ids.add(task.getProcessInstanceId());
				}
			}
		} catch (Exception ignore) {
			// no identity link history at this level
		}
		return ids;
	}

	private static Map<String, Object> mapHistoryEntry(HistoricProcessInstance inst, PrincipalDisplayNameResolver resolver) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", inst.getId());
		// Not part of the type: read by the app / subject / record resolvers.
		m.put("definitionId", inst.getProcessDefinitionId());
		m.put("definitionKey", inst.getProcessDefinitionKey());
		m.put("definitionName", inst.getProcessDefinitionName());
		m.put("definitionVersion", inst.getProcessDefinitionVersion());
		m.put("businessKey", inst.getBusinessKey());
		m.put("startUserId", inst.getStartUserId());
		m.put("startUserDisplayName", resolver.getUserDisplayName(inst.getStartUserId()));
		m.put("startTime", formatDate(inst.getStartTime()));
		m.put("endTime", formatDate(inst.getEndTime()));
		m.put("durationInMillis", inst.getDurationInMillis());
		String state = inst.getState();
		if (state == null) {
			state = (inst.getEndTime() != null) ? "COMPLETED" : "ACTIVE";
		}
		m.put("state", state);
		return m;
	}

	/** Task properties whose operation-log values are user ids, so they get a display name too. */
	private static final Set<String> USER_VALUED_TASK_PROPERTIES = Set.of("assignee", "owner");

	/**
	 * The user tasks of a history entry, in start order, each with the operations
	 * recorded on it. Resolved lazily for {@code ProcessHistoryEntry.steps}; the
	 * entry itself was produced by a resolver that already checked the caller.
	 */
	@SuppressWarnings("unchecked")
	private static Object processHistorySteps(DataFetchingEnvironment environment) {
		Object source = environment.getSource();
		if (!(source instanceof Map)) {
			return new ArrayList<>();
		}
		String instanceId = (String) ((Map<String, Object>) source).get("id");
		ProcessEngine engine = engine(environment);
		PrincipalDisplayNameResolver resolver = displayNames(environment);

		// Empty below history level audit; what ran before the operations were
		// kept simply has none.
		Map<String, List<Map<String, Object>>> operations = new HashMap<>();
		try {
			for (UserOperationLogEntry entry : engine.getHistoryService().createUserOperationLogQuery()
					.processInstanceId(instanceId).entityType(EntityTypes.TASK).orderByTimestamp().asc().list()) {
				if (entry.getTaskId() == null) {
					continue;
				}
				Map<String, Object> op = new HashMap<>();
				op.put("id", entry.getId());
				op.put("time", formatDate(entry.getTimestamp()));
				op.put("userId", entry.getUserId());
				op.put("userDisplayName", resolver.getUserDisplayName(entry.getUserId()));
				op.put("type", entry.getOperationType());
				op.put("property", entry.getProperty());
				op.put("oldValue", entry.getOrgValue());
				op.put("newValue", entry.getNewValue());
				if (USER_VALUED_TASK_PROPERTIES.contains(entry.getProperty())) {
					op.put("oldValueDisplayName", resolver.getUserDisplayName(entry.getOrgValue()));
					op.put("newValueDisplayName", resolver.getUserDisplayName(entry.getNewValue()));
				}
				operations.computeIfAbsent(entry.getTaskId(), k -> new ArrayList<>()).add(op);
			}
		} catch (Exception ignore) {
			// no operation log: steps are still reported, without operations
		}

		List<Map<String, Object>> steps = new ArrayList<>();
		for (HistoricTaskInstance task : engine.getHistoryService().createHistoricTaskInstanceQuery()
				.processInstanceId(instanceId).orderByHistoricActivityInstanceStartTime().asc().list()) {
			Map<String, Object> m = new HashMap<>();
			m.put("id", task.getId());
			m.put("taskDefinitionKey", task.getTaskDefinitionKey());
			m.put("name", task.getName());
			m.put("assignee", task.getAssignee());
			m.put("assigneeDisplayName", resolver.getUserDisplayName(task.getAssignee()));
			m.put("startTime", formatDate(task.getStartTime()));
			m.put("endTime", formatDate(task.getEndTime()));
			m.put("durationInMillis", task.getDurationInMillis());
			boolean ended = task.getEndTime() != null;
			boolean completed = ended && "completed".equals(task.getDeleteReason());
			m.put("state", !ended ? "ACTIVE" : (completed ? "COMPLETED" : "CANCELED"));
			List<Map<String, Object>> ops = operations.get(task.getId());
			m.put("operations", (ops != null) ? ops : new ArrayList<>());
			steps.add(m);
		}
		return steps;
	}

	private static Object task(DataFetchingEnvironment environment) throws Exception {
		String id = environment.getArgument("id");
		if (id == null || id.isEmpty()) {
			return null;
		}
		ProcessEngine engine = engine(environment);
		Task task = engine.getTaskService().createTaskQuery().taskId(id).initializeFormKeys().singleResult();
		if (task == null) {
			return null;
		}
		requireInvolved(callerSession(environment), engine, task.getProcessInstanceId());
		Map<String, Map<String, Object>> instanceMap = buildProcessInstanceMap(engine, Collections.singletonList(task));
		return mapTask(engine, task, true, instanceMap);
	}

	/**
	 * Open tasks. An Admin and a Supervisor see all of them; anyone else sees
	 * their own, those they are a candidate for (also while another candidate
	 * holds them) and those open to everyone.
	 */
	private static Object tasks(DataFetchingEnvironment environment) throws Exception {
		ProcessEngine engine = engine(environment);
		String claimableBy = environment.getArgument("claimableBy");
		int first = firstArg(environment, 20);
		String after = environment.getArgument("after");
		String assignee = environment.getArgument("assignee");
		List<String> assigneeIn = environment.getArgument("assigneeIn");
		String candidateUser = environment.getArgument("candidateUser");
		String candidateGroup = environment.getArgument("candidateGroup");
		List<String> candidateGroups = environment.getArgument("candidateGroups");
		Boolean unassigned = environment.getArgument("unassigned");
		String processInstanceId = environment.getArgument("processInstanceId");
		String processDefinitionId = environment.getArgument("processDefinitionId");
		String processDefinitionKey = environment.getArgument("processDefinitionKey");
		String taskDefinitionKey = environment.getArgument("taskDefinitionKey");
		String dueBefore = environment.getArgument("dueBefore");
		String dueAfter = environment.getArgument("dueAfter");
		String createdBefore = environment.getArgument("createdBefore");
		String createdAfter = environment.getArgument("createdAfter");
		Integer priority = environment.getArgument("priority");
		Integer priorityGte = environment.getArgument("priorityHigherThanOrEquals");
		Integer priorityLte = environment.getArgument("priorityLowerThanOrEquals");
		String sortBy = environment.getArgument("sortBy");
		String sortOrder = environment.getArgument("sortOrder");

		TaskQuery q = engine.getTaskService().createTaskQuery().initializeFormKeys();
		if (assignee != null && !assignee.isEmpty()) {
			q.taskAssignee(assignee);
		}
		if (assigneeIn != null && !assigneeIn.isEmpty()) {
			q.taskAssigneeIn(assigneeIn.toArray(new String[0]));
		}
		if (candidateUser != null && !candidateUser.isEmpty()) {
			q.taskCandidateUser(candidateUser);
		}
		if (candidateGroup != null && !candidateGroup.isEmpty()) {
			q.taskCandidateGroup(candidateGroup);
		}
		if (candidateGroups != null && !candidateGroups.isEmpty()) {
			q.taskCandidateGroupIn(candidateGroups);
		}
		if (Boolean.TRUE.equals(unassigned) || (claimableBy != null && !claimableBy.isEmpty())) {
			q.taskUnassigned();
		}
		if (processInstanceId != null && !processInstanceId.isEmpty()) {
			q.processInstanceId(processInstanceId);
		}
		if (processDefinitionId != null && !processDefinitionId.isEmpty()) {
			q.processDefinitionId(processDefinitionId);
		}
		if (processDefinitionKey != null && !processDefinitionKey.isEmpty()) {
			q.processDefinitionKey(processDefinitionKey);
		}
		if (taskDefinitionKey != null && !taskDefinitionKey.isEmpty()) {
			q.taskDefinitionKey(taskDefinitionKey);
		}
		if (dueBefore != null && !dueBefore.isEmpty()) {
			q.dueBefore(parseDate(dueBefore));
		}
		if (dueAfter != null && !dueAfter.isEmpty()) {
			q.dueAfter(parseDate(dueAfter));
		}
		if (createdBefore != null && !createdBefore.isEmpty()) {
			q.taskCreatedBefore(parseDate(createdBefore));
		}
		if (createdAfter != null && !createdAfter.isEmpty()) {
			q.taskCreatedAfter(parseDate(createdAfter));
		}
		if (priority != null) {
			q.taskPriority(priority);
		}
		if (priorityGte != null) {
			q.taskMinPriority(priorityGte);
		}
		if (priorityLte != null) {
			q.taskMaxPriority(priorityLte);
		}

		if ("NAME".equals(sortBy)) {
			q.orderByTaskName();
		} else if ("DUE".equals(sortBy)) {
			q.orderByDueDate();
		} else if ("PRIORITY".equals(sortBy)) {
			q.orderByTaskPriority();
		} else if ("ASSIGNEE".equals(sortBy)) {
			q.orderByTaskAssignee();
		} else {
			q.orderByTaskCreateTime();
		}
		if ("ASC".equals(sortOrder)) {
			q.asc();
		} else {
			q.desc();
		}

		List<Task> tasks = new ArrayList<>(q.list());
		if (claimableBy != null && !claimableBy.isEmpty()) {
			Set<String> claimable = idsOfTasksOpenTo(engine, claimableBy);
			tasks.removeIf(task -> !claimable.contains(task.getId()));
		}
		javax.jcr.Session session = callerSession(environment);
		if (!isAdminOrSupervisor(session)) {
			String userId = session.getUserID();
			Set<String> open = idsOfTasksOpenTo(engine, userId);
			tasks.removeIf(task -> !userId.equals(task.getAssignee()) && !open.contains(task.getId()));
		}
		Map<String, Map<String, Object>> instanceMap = buildProcessInstanceMap(engine, tasks);
		List<Map<String, Object>> items = new ArrayList<>();
		for (Task task : tasks) {
			items.add(mapTask(engine, task, false, instanceMap));
		}
		return connection(items, first, after);
	}

	/**
	 * The tasks the user is a candidate for, held by somebody or not, and those
	 * nobody holds that name no candidate: everyone can claim these.
	 */
	private static Set<String> idsOfTasksOpenTo(ProcessEngine engine, String userId) {
		Set<String> ids = new HashSet<>();
		for (Task task : engine.getTaskService().createTaskQuery().taskCandidateUser(userId)
				.includeAssignedTasks().list()) {
			ids.add(task.getId());
		}
		for (Task task : openToEveryone(engine).list()) {
			ids.add(task.getId());
		}
		return ids;
	}

	private static TaskQuery openToEveryone(ProcessEngine engine) {
		return engine.getTaskService().createTaskQuery().taskUnassigned()
				.withoutCandidateUsers().withoutCandidateGroups();
	}

	private static Object taskCounts(DataFetchingEnvironment environment) {
		ProcessEngine engine = engine(environment);
		String claimableBy = environment.getArgument("claimableBy");
		String assignee = environment.getArgument("assignee");
		String candidateUser = environment.getArgument("candidateUser");
		List<String> candidateGroups = environment.getArgument("candidateGroups");
		ZoneId zone = resolveZone(environment.getArgument("timeZone"));

		TaskQuery base = engine.getTaskService().createTaskQuery();
		if (assignee != null && !assignee.isEmpty()) {
			base.taskAssignee(assignee);
		} else if (candidateUser != null && !candidateUser.isEmpty()) {
			if (candidateGroups != null && !candidateGroups.isEmpty()) {
				base.taskCandidateGroupIn(candidateGroups);
			} else {
				base.taskCandidateUser(candidateUser);
			}
		}
		long total = base.count();

		TaskQuery unassignedQ = engine.getTaskService().createTaskQuery().taskUnassigned();
		// The engine takes the groups or the user, not both (as above): with the
		// user alone it looks the user's groups up itself.
		if (candidateGroups != null && !candidateGroups.isEmpty()) {
			unassignedQ.taskCandidateGroupIn(candidateGroups);
		} else if (candidateUser != null && !candidateUser.isEmpty()) {
			unassignedQ.taskCandidateUser(candidateUser);
		}
		long unassigned = unassignedQ.count();
		if (claimableBy != null && !claimableBy.isEmpty()) {
			// What this user can claim: none of it is held by anyone.
			total = engine.getTaskService().createTaskQuery().taskCandidateUser(claimableBy).count()
					+ openToEveryone(engine).count();
			unassigned = total;
		}
		long assigned = total - unassigned;

		TaskQuery overdueQ = engine.getTaskService().createTaskQuery().dueBefore(new Date());
		if (assignee != null && !assignee.isEmpty()) {
			overdueQ.taskAssignee(assignee);
		}
		long overdue = overdueQ.count();

		// "Due today" / "due this week" boundaries are calendar days resolved
		// in the caller's time zone (atStartOfDay is DST-safe) and converted to
		// absolute instants, because the engine compares dueDate as an instant.
		// The window matches the original semantics: [start of today, +1 day)
		// for "today" and [start of today, +7 days) for "this week".
		ZonedDateTime startOfToday = ZonedDateTime.now(zone).toLocalDate().atStartOfDay(zone);
		Date startOfDay = Date.from(startOfToday.toInstant());
		Date endOfDay = Date.from(startOfToday.plusDays(1).toInstant());
		TaskQuery dueTodayQ = engine.getTaskService().createTaskQuery().dueAfter(startOfDay).dueBefore(endOfDay);
		if (assignee != null && !assignee.isEmpty()) {
			dueTodayQ.taskAssignee(assignee);
		}
		long dueToday = dueTodayQ.count();

		Date endOfWeek = Date.from(startOfToday.plusDays(7).toInstant());
		TaskQuery dueWeekQ = engine.getTaskService().createTaskQuery().dueAfter(startOfDay).dueBefore(endOfWeek);
		if (assignee != null && !assignee.isEmpty()) {
			dueWeekQ.taskAssignee(assignee);
		}
		long dueThisWeek = dueWeekQ.count();

		Map<String, Object> counts = new HashMap<>();
		counts.put("total", (int) total);
		counts.put("unassigned", (int) unassigned);
		counts.put("assigned", (int) assigned);
		counts.put("overdue", (int) overdue);
		counts.put("dueToday", (int) dueToday);
		counts.put("dueThisWeek", (int) dueThisWeek);
		return counts;
	}

	private static Object incident(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = environment.getArgument("id");
		if (id == null || id.isEmpty()) {
			return null;
		}
		// default true for a single fetch
		boolean withStack = !Boolean.FALSE.equals(environment.getArgument("includeStackTrace"));
		ProcessEngine engine = engine(environment);
		Incident inc = engine.getRuntimeService().createIncidentQuery().incidentId(id).singleResult();
		return (inc != null) ? mapIncident(engine, inc, withStack) : null;
	}

	private static Object incidents(DataFetchingEnvironment environment) {
		ProcessEngine engine = engine(environment);
		int first = firstArg(environment, 50);
		String after = environment.getArgument("after");
		String processInstanceId = environment.getArgument("processInstanceId");
		String processDefinitionId = environment.getArgument("processDefinitionId");
		String processDefinitionKey = environment.getArgument("processDefinitionKey");
		String incidentType = environment.getArgument("incidentType");
		String activityId = environment.getArgument("activityId");
		boolean withStack = Boolean.TRUE.equals(environment.getArgument("includeStackTrace"));

		IncidentQuery q = engine.getRuntimeService().createIncidentQuery();
		if (processInstanceId != null && !processInstanceId.isEmpty()) {
			q.processInstanceId(processInstanceId);
		}
		if (processDefinitionId != null && !processDefinitionId.isEmpty()) {
			q.processDefinitionId(processDefinitionId);
		}
		if (processDefinitionKey != null && !processDefinitionKey.isEmpty()) {
			q.processDefinitionKeyIn(processDefinitionKey);
		}
		if (incidentType != null && !incidentType.isEmpty()) {
			q.incidentType(incidentType);
		}
		if (activityId != null && !activityId.isEmpty()) {
			q.activityId(activityId);
		}
		List<Map<String, Object>> items = new ArrayList<>();
		for (Incident inc : q.list()) {
			items.add(mapIncident(engine, inc, withStack));
		}
		return connection(items, first, after);
	}

	// ---- mutations: process instances (mirror BpmMutationExecutor) ---------

	@SuppressWarnings("unchecked")
	private static Object startProcess(DataFetchingEnvironment environment) throws Exception {
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String definitionKey = (String) input.get("definitionKey");
		String definitionId = (String) input.get("definitionId");
		String businessKey = (String) input.get("businessKey");
		Map<String, Object> vars = toVariableMap((List<Map<String, Object>>) input.get("variables"));
		return asCaller(environment, engine -> {
			requireStartFormReadable(environment, engine, definitionKey, definitionId);
			ProcessInstance instance;
			if (definitionKey != null && !definitionKey.isEmpty()) {
				instance = (businessKey != null)
						? engine.getRuntimeService().startProcessInstanceByKey(definitionKey, businessKey, vars)
						: engine.getRuntimeService().startProcessInstanceByKey(definitionKey, vars);
			} else if (definitionId != null && !definitionId.isEmpty()) {
				instance = (businessKey != null)
						? engine.getRuntimeService().startProcessInstanceById(definitionId, businessKey, vars)
						: engine.getRuntimeService().startProcessInstanceById(definitionId, vars);
			} else {
				throw new IllegalArgumentException("Either definitionKey or definitionId is required");
			}
			return mapProcessInstance(engine, instance);
		});
	}

	/**
	 * Refuses to start a process whose start form the caller may not read. Only
	 * this mutation checks it: a process started by a route or a script through
	 * the engine is the work of the one who wrote that route or script. A
	 * definition that does not exist is left for the engine to report.
	 */
	private static void requireStartFormReadable(DataFetchingEnvironment environment, ProcessEngine engine,
			String definitionKey, String definitionId) throws Exception {
		ProcessDefinitionQuery q = engine.getRepositoryService().createProcessDefinitionQuery();
		if (definitionKey != null && !definitionKey.isEmpty()) {
			q.processDefinitionKey(definitionKey).latestVersion();
		} else if (definitionId != null && !definitionId.isEmpty()) {
			q.processDefinitionId(definitionId);
		} else {
			return;
		}
		ProcessDefinition def = q.singleResult();
		if (def != null) {
			StartForms.checkReadable(callerSession(environment),
					engine.getFormService().getStartFormKey(def.getId()));
		}
	}

	private static Object suspendProcessInstance(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		return asCaller(environment, engine -> {
			engine.getRuntimeService().suspendProcessInstanceById(id);
			return historicInstance(engine, id);
		});
	}

	private static Object activateProcessInstance(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		return asCaller(environment, engine -> {
			engine.getRuntimeService().activateProcessInstanceById(id);
			return historicInstance(engine, id);
		});
	}

	private static Object cancelProcessInstance(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		String reason = environment.getArgument("reason");
		return asCaller(environment, engine -> {
			engine.getRuntimeService()
					.deleteProcessInstance(id, (reason != null) ? reason : "Cancelled via BPM Console");
			return true;
		});
	}

	private static Object deleteProcessInstance(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		boolean skip = Boolean.TRUE.equals(environment.getArgument("skipCustomListeners"));
		return asCaller(environment, engine -> {
			engine.getRuntimeService().deleteProcessInstance(id, "Deleted via BPM Console", skip);
			return true;
		});
	}

	@SuppressWarnings("unchecked")
	private static Object setProcessVariables(DataFetchingEnvironment environment) throws Exception {
		String processInstanceId = requireId(environment.getArgument("processInstanceId"));
		Map<String, Object> vars = toVariableMap((List<Map<String, Object>>) environment.getArgument("variables"));
		javax.jcr.Session session = callerSession(environment);
		return asCaller(environment, engine -> {
			// A task form writes the variables of the process its task belongs to.
			if (!isAdminOrSupervisor(session) && engine.getTaskService().createTaskQuery()
					.processInstanceId(processInstanceId).taskAssignee(session.getUserID()).count() == 0) {
				throw new javax.jcr.AccessDeniedException(
						"Only the assignee of a task of this process can change its variables.");
			}
			// REPLACE semantics: remove existing variables not present in the incoming set.
			Map<String, Object> existing = engine.getRuntimeService().getVariables(processInstanceId);
			List<String> toRemove = new ArrayList<>();
			for (String existingName : existing.keySet()) {
				if (!vars.containsKey(existingName)) {
					toRemove.add(existingName);
				}
			}
			if (!toRemove.isEmpty()) {
				engine.getRuntimeService().removeVariables(processInstanceId, toRemove);
			}
			if (!vars.isEmpty()) {
				engine.getRuntimeService().setVariables(processInstanceId, vars);
			}
			Map<String, Object> instance = historicInstance(engine, processInstanceId);
			if (instance != null) {
				// Echo the variables as they stand after this write. mapHistoricInstance
				// leaves variables empty (it serves metadata-only mutation results), and
				// historic variable records lag the current transaction — so read the
				// authoritative runtime state we just applied. Without this the result's
				// `variables` came back as an empty list.
				instance.put("variables",
						variableList(engine.getRuntimeService().getVariables(processInstanceId)));
			}
			return instance;
		});
	}

	/** A BPM mutation body, given the per-workspace engine; may throw. */
	@FunctionalInterface
	private interface BpmMutation {
		Object run(ProcessEngine engine) throws Exception;
	}

	/**
	 * Runs a BPM mutation with the caller's identity propagated to the
	 * engine, so the engine attributes the work to the caller — process initiator
	 * ({@code startUserId}), task history, and comment authors. The thread-local
	 * authentication is always cleared afterward so it never leaks to the next
	 * pooled request. (These engines run with authorization disabled, so
	 * this affects attribution only, not permission checks.)
	 */
	private static Object asCaller(DataFetchingEnvironment environment, BpmMutation mutation) throws Exception {
		ProcessEngine engine = engine(environment);
		String userId = callerSession(environment).getUserID();
		try {
			engine.getIdentityService().setAuthenticatedUserId(userId);
			return mutation.run(engine);
		} catch (org.operaton.bpm.engine.BadUserRequestException ex) {
			// A bad request rejected by the engine (e.g. resolving a failedJob
			// incident, which only accepts custom incidents) is a client error, not
			// a server fault. Rethrow as IllegalArgumentException so the platform
			// exception handler classifies it BAD_REQUEST and surfaces the engine's
			// message ("Cannot resolve an incident of type failedJob") instead of a
			// generic "Internal server error".
			throw new IllegalArgumentException(ex.getMessage(), ex);
		} finally {
			engine.getIdentityService().clearAuthentication();
		}
	}

	private static String requireId(String id) {
		if (id == null || id.isEmpty()) {
			throw new IllegalArgumentException("id is required");
		}
		return id;
	}

	/** Re-reads a process instance from history and maps it (or null if gone). */
	private static Map<String, Object> historicInstance(ProcessEngine engine, String id) {
		HistoricProcessInstance historic = engine.getHistoryService()
				.createHistoricProcessInstanceQuery().processInstanceId(id).singleResult();
		return (historic != null) ? mapHistoricInstance(engine, historic) : null;
	}

	/** Runtime ProcessInstance → map (definitionKey + startTime resolved). */
	private static Map<String, Object> mapProcessInstance(ProcessEngine engine, ProcessInstance instance) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", instance.getId());
		m.put("definitionId", instance.getProcessDefinitionId());
		m.put("definitionKey", instance.getProcessDefinitionId());
		m.put("businessKey", instance.getBusinessKey());
		m.put("suspended", instance.isSuspended());
		m.put("ended", instance.isEnded());
		m.put("startTime", null);
		m.put("endTime", null);
		m.put("durationInMillis", null);
		m.put("incidentCount", 0);
		m.put("variables", new ArrayList<>());
		try {
			ProcessDefinition def = engine.getRepositoryService().createProcessDefinitionQuery()
					.processDefinitionId(instance.getProcessDefinitionId()).singleResult();
			if (def != null) {
				m.put("definitionKey", def.getKey());
			}
		} catch (Exception ignore) {}
		try {
			HistoricProcessInstance historic = engine.getHistoryService()
					.createHistoricProcessInstanceQuery().processInstanceId(instance.getId()).singleResult();
			if (historic != null) {
				m.put("startTime", formatDate(historic.getStartTime()));
			}
		} catch (Exception ignore) {}
		return m;
	}

	/** HistoricProcessInstance → map (post-mutation re-read). */
	private static Map<String, Object> mapHistoricInstance(ProcessEngine engine, HistoricProcessInstance inst) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", inst.getId());
		m.put("definitionId", inst.getProcessDefinitionId());
		m.put("definitionKey", inst.getProcessDefinitionKey());
		m.put("businessKey", inst.getBusinessKey());
		m.put("suspended", inst.getState() != null && inst.getState().contains("SUSPENDED"));
		m.put("ended", inst.getEndTime() != null);
		m.put("startTime", formatDate(inst.getStartTime()));
		m.put("endTime", formatDate(inst.getEndTime()));
		m.put("durationInMillis", inst.getDurationInMillis());
		m.put("incidentCount", 0);
		m.put("variables", new ArrayList<>());
		return m;
	}

	/**
	 * Builds an engine variable map from ProcessVariableInput list (typed values).
	 * {@code valueInfo: {transient: true}} makes a transient variable, as in
	 * the engine's REST API: the process sees it until it next waits, and it is
	 * never stored nor kept in the history.
	 */
	private static Map<String, Object> toVariableMap(List<Map<String, Object>> variableInputs) {
		Map<String, Object> vars = new HashMap<>();
		if (variableInputs == null) {
			return vars;
		}
		for (Map<String, Object> v : variableInputs) {
			String name = (String) v.get("name");
			if (name == null) {
				continue;
			}
			Object valueInfo = v.get("valueInfo");
			boolean isTransient = (valueInfo instanceof Map)
					&& Boolean.parseBoolean(String.valueOf(((Map<?, ?>) valueInfo).get("transient")));
			vars.put(name, convertVariableValue(v.get("value"), (String) v.get("type"), isTransient));
		}
		return vars;
	}

	/** Coerces a value to an engine TypedValue per the declared type (mirrors convertVariableValue). */
	private static Object convertVariableValue(Object value, String type, boolean isTransient) {
		String str = (value != null) ? value.toString() : null;
		if (type == null) {
			return Variables.stringValue(str, isTransient);
		}
		switch (type) {
		case "Long":
		case "Integer": {
			Long parsed = null;
			if (str != null && !str.isEmpty()) {
				try {
					parsed = Long.parseLong(str);
				} catch (Exception ignore) {}
			}
			return Variables.longValue(parsed, isTransient);
		}
		case "Double": {
			Double parsed = null;
			if (str != null && !str.isEmpty()) {
				try {
					parsed = Double.parseDouble(str);
				} catch (Exception ignore) {}
			}
			return Variables.doubleValue(parsed, isTransient);
		}
		case "Boolean": {
			Boolean parsed = null;
			if (str != null && !str.isEmpty()) {
				parsed = Boolean.parseBoolean(str);
			}
			return Variables.booleanValue(parsed, isTransient);
		}
		case "Date": {
			Date parsed = null;
			if (str != null && !str.isEmpty()) {
				try {
					parsed = Date.from(ISO8601.parseInstant(str));
				} catch (Exception e1) {
					try {
						// A zoneless value is interpreted as UTC so the stored
						// instant never depends on the server's OS time zone.
						java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(str);
						parsed = Date.from(ldt.toInstant(ZoneOffset.UTC));
					} catch (Exception ignore) {}
				}
			}
			return Variables.dateValue(parsed, isTransient);
		}
		default:
			return Variables.stringValue(str, isTransient);
		}
	}

	// ---- mutations: tasks (mirror BpmMutationExecutor) ---------------------

	private static Object claimTask(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		Integer expectedRevision = environment.getArgument("expectedRevision");
		javax.jcr.Session session = callerSession(environment);
		String userId = session.getUserID();
		return asCaller(environment, engine -> {
			onTask(engine, taskId, expectedRevision, task -> {
				requireCandidate(session, engine, task);
				engine.getTaskService().claim(taskId, userId);
				return null;
			});
			return getTaskMap(engine, taskId);
		});
	}

	private static Object unclaimTask(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		Integer expectedRevision = environment.getArgument("expectedRevision");
		javax.jcr.Session session = callerSession(environment);
		return asCaller(environment, engine -> {
			onTask(engine, taskId, expectedRevision, task -> {
				requireAssignee(session, task.getAssignee());
				engine.getTaskService().claim(taskId, null);
				return null;
			});
			return getTaskMap(engine, taskId);
		});
	}

	private interface TaskAction {
		Object run(TaskEntity task) throws Exception;
	}

	/** Carries a checked exception of a {@link TaskAction} out of the engine command. */
	private static final class TaskActionFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;

		private TaskActionFailure(Exception cause) {
			super(cause);
		}
	}

	/**
	 * Runs {@code action} on a task inside a single engine command (one
	 * transaction), so what the action decides on — the task's assignee, its
	 * revision — cannot change between the check and the write: the engine's own
	 * optimistic locking fails the command when another transaction touched the
	 * task in the meantime, and nothing of the action is kept.
	 *
	 * <p>When {@code expectedRevision} is given, the task must still be at that
	 * revision — the one the caller last read ({@code Task.revision}). A stale
	 * revision means the caller is looking at an outdated task (somebody claimed,
	 * reassigned or changed it since), and the action is refused with a
	 * {@link ConflictException} before it runs. Without it only changes that land
	 * while the action runs are caught.
	 */
	private static Object onTask(ProcessEngine engine, String taskId, Integer expectedRevision, TaskAction action)
			throws Exception {
		ProcessEngineConfigurationImpl config = (ProcessEngineConfigurationImpl) engine.getProcessEngineConfiguration();
		try {
			return config.getCommandExecutorTxRequired().execute(commandContext -> {
				TaskEntity task = commandContext.getTaskManager().findTaskById(taskId);
				if (task == null) {
					if (expectedRevision != null) {
						throw new ConflictException("This task no longer exists. It may have been completed by someone else.");
					}
					throw new IllegalArgumentException("Task not found: " + taskId);
				}
				if (expectedRevision != null && expectedRevision.intValue() != task.getRevision()) {
					throw new ConflictException("This task has been changed by someone else. Reload it and try again.");
				}
				try {
					return action.run(task);
				} catch (RuntimeException ex) {
					throw ex;
				} catch (Exception ex) {
					throw new TaskActionFailure(ex);
				}
			});
		} catch (OptimisticLockingException ex) {
			throw new ConflictException("This task was changed by someone else at the same time. Reload it and try again.", ex);
		} catch (TaskActionFailure ex) {
			throw (Exception) ex.getCause();
		}
	}

	private static Object assignTask(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		String assignee = environment.getArgument("assignee");
		if (assignee == null || assignee.isEmpty()) {
			throw new IllegalArgumentException("assignee is required");
		}
		javax.jcr.Session session = callerSession(environment);
		return asCaller(environment, engine -> {
			onTask(engine, taskId, null, task -> {
				requireAssignee(session, task.getAssignee());
				engine.getTaskService().setAssignee(taskId, assignee);
				return null;
			});
			return getTaskMap(engine, taskId);
		});
	}

	/**
	 * Sets a task's assignee (null unassigns). Authorized — exactly as the handmade
	 * executor — for an Admin, a Supervisor, or the task's current assignee.
	 */
	private static Object setTaskAssignee(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		String assignee = environment.getArgument("assignee"); // may be null to unassign
		Integer expectedRevision = environment.getArgument("expectedRevision");
		javax.jcr.Session session = callerSession(environment);
		return asCaller(environment, engine -> {
			onTask(engine, taskId, expectedRevision, task -> {
				// An Admin or a Supervisor can assign to anyone; a user can
				// reassign their own task.
				if (!isAdminOrSupervisor(session) && !session.getUserID().equals(task.getAssignee())) {
					throw new AuthorizationException("User does not have permission to assign this task");
				}
				engine.getTaskService().setAssignee(taskId, assignee);
				return null;
			});
			return getTaskMap(engine, taskId);
		});
	}

	private static Object delegateTask(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		String assignee = environment.getArgument("assignee");
		if (assignee == null || assignee.isEmpty()) {
			throw new IllegalArgumentException("assignee is required");
		}
		javax.jcr.Session session = callerSession(environment);
		return asCaller(environment, engine -> {
			onTask(engine, taskId, null, task -> {
				requireAssignee(session, task.getAssignee());
				engine.getTaskService().delegateTask(taskId, assignee);
				return null;
			});
			return getTaskMap(engine, taskId);
		});
	}

	/**
	 * Completes a task. Only the task's assignee may complete it, so the assignee
	 * the history keeps for a completed task is always the user who completed it:
	 * an unassigned task, or one assigned to somebody else, is refused. An Admin or
	 * a Supervisor completing a task that is not theirs takes it over first — the
	 * task is reassigned to them and then completed — so the guarantee holds for
	 * them too. The check, the takeover and the completion run in one transaction
	 * (see {@link #onTask}): a failed completion leaves the assignee untouched, and
	 * a claim or reassignment landing in between fails the call instead of being
	 * overwritten. {@code input.expectedRevision} additionally refuses a caller
	 * whose view of the task is stale.
	 */
	@SuppressWarnings("unchecked")
	private static Object completeTask(DataFetchingEnvironment environment) throws Exception {
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String taskId = (String) input.get("taskId");
		if (taskId == null || taskId.isEmpty()) {
			throw new IllegalArgumentException("taskId is required");
		}
		Map<String, Object> vars = toVariableMap((List<Map<String, Object>>) input.get("variables"));
		javax.jcr.Session session = callerSession(environment);
		String userId = session.getUserID();
		Integer expectedRevision = (input.get("expectedRevision") instanceof Number)
				? Integer.valueOf(((Number) input.get("expectedRevision")).intValue()) : null;
		String comment = (input.get("comment") instanceof String) ? ((String) input.get("comment")).trim() : "";
		return asCaller(environment, engine -> {
			if (!comment.isEmpty()) {
				requireCommentsKept(engine);
			}
			onTask(engine, taskId, expectedRevision, task -> {
				String assignee = task.getAssignee();
				if (!userId.equals(assignee)) {
					if (!isAdminOrSupervisor(session)) {
						throw new javax.jcr.AccessDeniedException((assignee == null)
								? "This task is not assigned to anyone. Claim it before completing it."
								: "Only the assignee can complete this task.");
					}
					engine.getTaskService().setAssignee(taskId, userId);
				}
				// The comment belongs to the task and to its writer, and is kept
				// only if the task is completed: both are this one command.
				if (!comment.isEmpty()) {
					engine.getTaskService().createComment(taskId, task.getProcessInstanceId(), comment);
				}
				engine.getTaskService().complete(taskId, vars);
				return null;
			});
			// The task is gone after completion — return minimal info (mirrors handmade).
			Map<String, Object> m = new HashMap<>();
			m.put("id", taskId);
			m.put("name", null);
			return m;
		});
	}

	@SuppressWarnings("unchecked")
	private static Object setTaskVariables(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		Map<String, Object> vars = toVariableMap((List<Map<String, Object>>) environment.getArgument("variables"));
		boolean local = Boolean.TRUE.equals(environment.getArgument("local"));
		javax.jcr.Session session = callerSession(environment);
		return asCaller(environment, engine -> {
			onTask(engine, taskId, null, task -> {
				requireAssignee(session, task.getAssignee());
				if (local) {
					engine.getTaskService().setVariablesLocal(taskId, vars);
				} else {
					engine.getTaskService().setVariables(taskId, vars);
				}
				return null;
			});
			return getTaskMap(engine, taskId);
		});
	}

	/**
	 * Adds a comment to a task as the caller - a note for whoever takes the
	 * task over, say. Written by the task's assignee (an Admin or a Supervisor
	 * may write on any task), like the comment given with a completion; refused
	 * at history level none, where the engine keeps no comments.
	 */
	private static Object addTaskComment(DataFetchingEnvironment environment) throws Exception {
		String taskId = requireTaskId(environment.getArgument("taskId"));
		String raw = environment.getArgument("message");
		String message = (raw != null) ? raw.trim() : "";
		if (message.isEmpty()) {
			throw new IllegalArgumentException("message is required");
		}
		javax.jcr.Session session = callerSession(environment);
		String userId = session.getUserID();
		return asCaller(environment, engine -> {
			requireCommentsKept(engine);
			Task task = engine.getTaskService().createTaskQuery().taskId(taskId).singleResult();
			if (task == null) {
				throw new IllegalArgumentException("Task not found: " + taskId);
			}
			if (!userId.equals(task.getAssignee()) && !isAdminOrSupervisor(session)) {
				throw new javax.jcr.AccessDeniedException((task.getAssignee() == null)
						? "This task is not assigned to anyone. Claim it before commenting on it."
						: "Only the assignee can comment on this task.");
			}
			Comment comment = engine.getTaskService().createComment(taskId, task.getProcessInstanceId(), message);
			Map<String, Object> m = new HashMap<>();
			m.put("id", comment.getId());
			m.put("taskId", comment.getTaskId());
			m.put("userId", comment.getUserId());
			m.put("time", formatDate(comment.getTime()));
			m.put("message", comment.getFullMessage());
			return m;
		});
	}

	/** Refuses a comment the engine would not keep (history level none) with a message a person can act on. */
	private static void requireCommentsKept(ProcessEngine engine) {
		if (!ProcessRecords.commentsKept(engine)) {
			throw new IllegalArgumentException(
					"Comments are not kept in this workspace: its BPM history level is none (bpm.yml).");
		}
	}

	// ---- mutations: deployments / definitions (mirror BpmMutationExecutor) --

	@SuppressWarnings("unchecked")
	private static Object deployProcess(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String name = (String) input.get("name");
		String source = (String) input.get("source");
		List<Map<String, Object>> resources = (List<Map<String, Object>>) input.get("resources");
		if (name == null || name.isEmpty()) {
			throw new IllegalArgumentException("name is required");
		}
		if (resources == null || resources.isEmpty()) {
			throw new IllegalArgumentException("resources is required");
		}
		// enableDuplicateFiltering / deployChangedOnly are accepted by the input
		// but not applied — handmade parity (the defaults are no-ops anyway).
		return asCaller(environment, engine -> {
			DeploymentBuilder builder = engine.getRepositoryService().createDeployment().name(name);
			if (source != null && !source.isEmpty()) {
				builder.source(source);
			}
			for (Map<String, Object> resource : resources) {
				String resourceName = (String) resource.get("name");
				String content = (String) resource.get("content");
				if (resourceName != null && content != null) {
					builder.addString(resourceName, content);
				}
			}
			Deployment deployment = builder.deploy();
			Map<String, Object> m = new HashMap<>();
			m.put("id", deployment.getId());
			m.put("name", deployment.getName());
			m.put("deploymentTime", formatDate(deployment.getDeploymentTime()));
			m.put("source", deployment.getSource());
			m.put("tenantId", deployment.getTenantId());
			return m;
		});
	}

	private static Object deleteDeployment(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		boolean cascade = Boolean.TRUE.equals(environment.getArgument("cascade"));
		return asCaller(environment, engine -> {
			engine.getRepositoryService().deleteDeployment(id, cascade);
			return true;
		});
	}

	private static Object suspendProcessDefinition(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		boolean includeInstances = Boolean.TRUE.equals(environment.getArgument("includeInstances"));
		return asCaller(environment, engine -> {
			engine.getRepositoryService().suspendProcessDefinitionById(id, includeInstances, null);
			ProcessDefinition def = engine.getRepositoryService()
					.createProcessDefinitionQuery().processDefinitionId(id).singleResult();
			return (def != null) ? mapProcessDefinition(engine, def) : null;
		});
	}

	private static Object activateProcessDefinition(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		boolean includeInstances = Boolean.TRUE.equals(environment.getArgument("includeInstances"));
		return asCaller(environment, engine -> {
			engine.getRepositoryService().activateProcessDefinitionById(id, includeInstances, null);
			ProcessDefinition def = engine.getRepositoryService()
					.createProcessDefinitionQuery().processDefinitionId(id).singleResult();
			return (def != null) ? mapProcessDefinition(engine, def) : null;
		});
	}

	// ---- mutations: incidents (mirror BpmMutationExecutor) -----------------

	private static Object setJobRetries(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String incidentId = (String) input.get("incidentId");
		Integer retries = intValue(input.get("retries"));
		boolean clearAnnotation = Boolean.TRUE.equals(input.get("clearAnnotation"));
		if (incidentId == null || incidentId.isEmpty()) {
			throw new IllegalArgumentException("incidentId is required");
		}
		if (retries == null || retries < 1) {
			throw new IllegalArgumentException("retries must be >= 1");
		}
		return asCaller(environment, engine -> {
			Incident inc = engine.getRuntimeService().createIncidentQuery().incidentId(incidentId).singleResult();
			if (inc == null) {
				throw new IllegalArgumentException("Incident not found: " + incidentId);
			}
			if (!"failedJob".equals(inc.getIncidentType()) || inc.getConfiguration() == null) {
				throw new IllegalArgumentException(
						"setJobRetries only applies to failedJob incidents (incident type: "
								+ inc.getIncidentType() + ")");
			}
			String jobId = inc.getConfiguration();
			engine.getManagementService().setJobRetries(jobId, retries.intValue());
			if (clearAnnotation) {
				try {
					engine.getRuntimeService().clearAnnotationForIncidentById(incidentId);
				} catch (Exception ignore) {}
			}
			// Re-fetch — the incident may auto-resolve on the next executor cycle, but the
			// caller wants to see the updated retries meanwhile.
			Incident refreshed = engine.getRuntimeService().createIncidentQuery()
					.incidentId(incidentId).singleResult();
			return (refreshed != null) ? mapIncident(engine, refreshed, false) : null;
		});
	}

	private static Object resolveIncident(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		String id = requireId(environment.getArgument("id"));
		return asCaller(environment, engine -> {
			// resolveIncident only accepts custom incidents; the engine throws for
			// failedJob/failedExternalTask — let that propagate as the operation error.
			engine.getRuntimeService().resolveIncident(id);
			return true;
		});
	}

	private static Object setIncidentAnnotation(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String id = (String) input.get("id");
		String annotation = (String) input.get("annotation");
		if (id == null || id.isEmpty()) {
			throw new IllegalArgumentException("id is required");
		}
		return asCaller(environment, engine -> {
			if (annotation == null || annotation.isEmpty()) {
				engine.getRuntimeService().clearAnnotationForIncidentById(id);
			} else {
				engine.getRuntimeService().setAnnotationForIncidentById(id, annotation);
			}
			Incident inc = engine.getRuntimeService().createIncidentQuery().incidentId(id).singleResult();
			return (inc != null) ? mapIncident(engine, inc, false) : null;
		});
	}

	/** Coerces a JSON value to an Integer (mirrors BpmMutationExecutor.getIntValue). */
	private static Integer intValue(Object v) {
		if (v == null) {
			return null;
		}
		if (v instanceof Number) {
			return ((Number) v).intValue();
		}
		try {
			return Integer.parseInt(v.toString());
		} catch (Exception ex) {
			return null;
		}
	}

	// ---- mutations: migration (mirror BpmMutationExecutor) -----------------

	/**
	 * Builds (and returns) an in-memory migration plan preview. The plan is not
	 * persisted on the engine — the BPM Console uses it to confirm the activity
	 * mappings before committing via {@link #migrateProcessInstance}.
	 */
	private static Object createMigrationPlan(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String sourceId = (String) input.get("sourceProcessDefinitionId");
		String targetId = (String) input.get("targetProcessDefinitionId");
		Boolean mapEqualActivities = (Boolean) input.get("mapEqualActivities");
		Boolean updateEventTriggers = (Boolean) input.get("updateEventTriggers");
		if (sourceId == null || sourceId.isEmpty()) {
			throw new IllegalArgumentException("sourceProcessDefinitionId is required");
		}
		if (targetId == null || targetId.isEmpty()) {
			throw new IllegalArgumentException("targetProcessDefinitionId is required");
		}
		return asCaller(environment, engine ->
				mapMigrationPlan(buildMigrationPlan(engine, sourceId, targetId, mapEqualActivities, updateEventTriggers)));
	}

	/**
	 * Queues a process-instance migration as a CMS JobManager job (its worker
	 * drives the engine's batch and republishes progress via {@code jobProgress}).
	 * Returns the CMS job id immediately; the plan is built once up-front so
	 * obvious mis-configuration is reported synchronously. {@code abortable=false}
	 * because engine batches cannot be safely cancelled mid-flight.
	 */
	@SuppressWarnings("unchecked")
	private static Object migrateProcessInstance(DataFetchingEnvironment environment) throws Exception {
		requireAdministrator(environment);
		Map<String, Object> raw = environment.getArgument("input");
		Map<String, Object> input = (raw != null) ? raw : new HashMap<>();
		String sourceId = (String) input.get("sourceProcessDefinitionId");
		String targetId = (String) input.get("targetProcessDefinitionId");
		Boolean mapEqualActivities = (Boolean) input.get("mapEqualActivities");
		Boolean updateEventTriggers = (Boolean) input.get("updateEventTriggers");
		Boolean skipCustomListeners = (Boolean) input.get("skipCustomListeners");
		Boolean skipIoMappings = (Boolean) input.get("skipIoMappings");
		Boolean allActiveInstances = (Boolean) input.get("allActiveInstances");
		List<String> processInstanceIds = (List<String>) input.get("processInstanceIds");

		if (sourceId == null || sourceId.isEmpty()) {
			throw new IllegalArgumentException("sourceProcessDefinitionId is required");
		}
		if (targetId == null || targetId.isEmpty()) {
			throw new IllegalArgumentException("targetProcessDefinitionId is required");
		}
		boolean useAll = Boolean.TRUE.equals(allActiveInstances);
		boolean useIds = processInstanceIds != null && !processInstanceIds.isEmpty();
		if (!useAll && !useIds) {
			throw new IllegalArgumentException(
					"Either allActiveInstances=true or a non-empty processInstanceIds must be supplied");
		}

		// Build (and discard) the plan up-front so obvious mis-configuration — unknown
		// definition ids, incompatible activities — is reported synchronously instead
		// of disappearing into the worker thread's log. The worker rebuilds the plan on
		// its own engine handle.
		asCaller(environment, engine -> {
			buildMigrationPlan(engine, sourceId, targetId, mapEqualActivities, updateEventTriggers);
			// Reject an empty batch here too. The worker's executeAsync() would throw
			// "processInstanceIds is empty", which only reaches the caller as a job
			// that fails minutes after a successful-looking submit. Mirrors the query
			// MigrateInstancesJob seeds the batch with — running AND not suspended,
			// which is narrower than the "unfinished" counts the console's tree shows.
			// Only when the caller relies solely on allActiveInstances: combined with
			// explicit ids the batch covers the union, so an empty query is legitimate.
			if (useAll && !useIds) {
				long migratable = engine.getRuntimeService()
						.createProcessInstanceQuery()
						.processDefinitionId(sourceId)
						.active()
						.count();
				if (migratable == 0) {
					throw new IllegalArgumentException(
							"No running instances of the source process definition to migrate"
									+ " (suspended instances are not migrated)");
				}
			}
			return null;
		});

		MigrateInstancesJob.MigrationRequest req = new MigrateInstancesJob.MigrationRequest(
				sourceId,
				targetId,
				useIds ? processInstanceIds : null,
				useAll,
				mapEqualActivities == null || Boolean.TRUE.equals(mapEqualActivities),
				Boolean.TRUE.equals(updateEventTriggers),
				Boolean.TRUE.equals(skipCustomListeners),
				Boolean.TRUE.equals(skipIoMappings));

		String jobId = enqueueMigrationJob(environment, req);

		Map<String, Object> handle = new HashMap<>();
		handle.put("id", jobId);
		handle.put("jobType", MigrateInstancesJob.TYPE);
		handle.put("status", JobStatus.QUEUED.toExternalString());
		handle.put("abortable", false);
		return handle;
	}

	/** Builds the in-memory MigrationPlan (default mapEqualActivities; optional updateEventTriggers). */
	private static MigrationPlan buildMigrationPlan(ProcessEngine engine, String sourceId, String targetId,
			Boolean mapEqualActivities, Boolean updateEventTriggers) {
		MigrationPlanBuilder builder = engine.getRuntimeService().createMigrationPlan(sourceId, targetId);
		// Default to mapEqualActivities() — the only automatic strategy the engine offers.
		if (mapEqualActivities == null || Boolean.TRUE.equals(mapEqualActivities)) {
			MigrationInstructionsBuilder instructions = builder.mapEqualActivities();
			if (Boolean.TRUE.equals(updateEventTriggers)) {
				instructions = instructions.updateEventTriggers();
			}
			builder = instructions;
		}
		return builder.build();
	}

	private static Map<String, Object> mapMigrationPlan(MigrationPlan plan) {
		Map<String, Object> m = new HashMap<>();
		m.put("sourceProcessDefinitionId", plan.getSourceProcessDefinitionId());
		m.put("targetProcessDefinitionId", plan.getTargetProcessDefinitionId());
		List<Map<String, Object>> instructions = new ArrayList<>();
		List<MigrationInstruction> list = plan.getInstructions();
		if (list != null) {
			for (MigrationInstruction inst : list) {
				Map<String, Object> i = new HashMap<>();
				String src = inst.getSourceActivityId();
				String tgt = inst.getTargetActivityId();
				i.put("sourceActivityIds", (src != null) ? List.of(src) : List.of());
				i.put("targetActivityIds", (tgt != null) ? List.of(tgt) : List.of());
				i.put("updateEventTrigger", inst.isUpdateEventTrigger());
				instructions.add(i);
			}
		}
		m.put("instructions", instructions);
		return m;
	}

	/**
	 * Persists a fresh JCR job record under {@code /var/jobs/YYYY/MM/job-<id>} and
	 * submits a {@link MigrateInstancesJob}; returns the generated job id so the
	 * client can subscribe to {@code jobProgress(jobId)} immediately. The job runs
	 * as the caller (its node and worker carry the caller's user id).
	 */
	private static String enqueueMigrationJob(DataFetchingEnvironment environment,
			MigrateInstancesJob.MigrationRequest req) throws Exception {
		GraphQLExecutionContext context = GraphQLExecutionContext.from(environment);
		String workspaceName = context.getWorkspaceName();
		String userId = context.getCallerSession().getUserID();
		String jobId = JobNodes.newJobId();

		javax.jcr.Session mgmt = context.openServiceSession(userId);
		try {
			Node jobNode = JobNodes.createJobNode(mgmt, jobId, MigrateInstancesJob.TYPE, userId, 0);
			JobNodes.setNodeId(mgmt, JobNodes.getContent(jobNode));
			mgmt.save();
		} catch (Throwable ex) {
			try {
				mgmt.refresh(false);
			} catch (Throwable ignore) {}
			throw new RuntimeException("Failed to create JCR job node for migration job " + jobId, ex);
		} finally {
			try {
				mgmt.logout();
			} catch (Throwable ignore) {}
		}

		try {
			CmsService.getJobManager().submit(new MigrateInstancesJob(jobId, workspaceName, userId, 0, req));
		} catch (Throwable ex) {
			// The JCR record already exists; surface the error so the client doesn't poll
			// a job that will never start.
			throw new RuntimeException("Failed to submit MigrateInstancesJob " + jobId, ex);
		}
		return jobId;
	}

	/**
	 * The task's revision — the engine's optimistic-locking counter, increased by
	 * every change to the task itself (claim, assignment, due date, …) and by
	 * writes to its task-local variables, but not by process-scoped variable
	 * writes or comments — or {@code null} when the engine does not expose it for
	 * this task.
	 */
	private static Integer revisionOf(Task task) {
		return (task instanceof TaskEntity) ? Integer.valueOf(((TaskEntity) task).getRevision()) : null;
	}

	/** An Admin, or the server itself: the shared Dashboard cards query as a service, which is no user. */
	private static boolean isAdministrator(javax.jcr.Session session) {
		org.mintjams.jcr.Session caller = org.mintjams.jcr.Session.class.cast(session);
		return caller.isAdmin() || caller.isSystem() || caller.isService();
	}

	/**
	 * For what only the BPM Console offers, an app for administrators: the engine
	 * runs without authorization, so nothing else would stop anyone signed in
	 * from calling it directly.
	 */
	private static void requireAdministrator(DataFetchingEnvironment environment) throws Exception {
		if (!isAdministrator(callerSession(environment))) {
			throw new javax.jcr.AccessDeniedException("This operation requires the administrator role.");
		}
	}

	/** Refuses to change a task that is not the caller's, unless the caller is an Admin or a Supervisor. */
	private static void requireAssignee(javax.jcr.Session session, String assignee) throws Exception {
		if (!session.getUserID().equals(assignee) && !isAdminOrSupervisor(session)) {
			throw new javax.jcr.AccessDeniedException((assignee == null)
					? "This task is not assigned to anyone. Claim it before changing it."
					: "Only the assignee can change this task.");
		}
	}

	/**
	 * Refuses to show a task of a process instance, or its variables, to somebody
	 * who has nothing to do with it: they carry what its participants entered.
	 * Those who may read them are who started it, who holds or held a task of it, and who
	 * can claim one of its open tasks - so that a form shows its values to a
	 * person whose first task it is, before the task is claimed - and an Admin or
	 * a Supervisor.
	 */
	private static void requireInvolved(javax.jcr.Session session, ProcessEngine engine, String processInstanceId)
			throws Exception {
		if (!isInvolved(session, engine, processInstanceId)) {
			throw new javax.jcr.AccessDeniedException("Only those involved in this process can read this.");
		}
	}

	private static boolean isInvolved(javax.jcr.Session session, ProcessEngine engine, String processInstanceId)
			throws Exception {
		if (isAdminOrSupervisor(session)) {
			return true;
		}
		String userId = session.getUserID();
		if (processInstanceId != null) {
			HistoricProcessInstance inst = engine.getHistoryService().createHistoricProcessInstanceQuery()
					.processInstanceId(processInstanceId).singleResult();
			if ((inst != null && userId.equals(inst.getStartUserId()))
					|| heldTaskIn(engine, processInstanceId, userId)) {
				return true;
			}
			for (Task task : engine.getTaskService().createTaskQuery().processInstanceId(processInstanceId).list()) {
				// A task somebody holds is not open to everyone, though it may
				// name no candidate: it was given to its assignee directly.
				if (userId.equals(task.getAssignee()) || isCandidate(engine, task.getId(), userId)
						|| (task.getAssignee() == null && !namesCandidates(engine, task.getId()))) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Whether the task is the payload of an event. The task events go to every
	 * client as the signal to query again, and no caller session is left to check
	 * by then, so what people wrote in the process is not shown in them.
	 */
	private static boolean isEventPayload(DataFetchingEnvironment environment) {
		return environment.getOperationDefinition().getOperation() == OperationDefinition.Operation.SUBSCRIPTION;
	}

	private static boolean namesCandidates(ProcessEngine engine, String taskId) {
		for (IdentityLink link : engine.getTaskService().getIdentityLinksForTask(taskId)) {
			if (IdentityLinkType.CANDIDATE.equals(link.getType())) {
				return true;
			}
		}
		return false;
	}

	/** Whether the user is a candidate of the task, as a user or through a group or a role. */
	private static boolean isCandidate(ProcessEngine engine, String taskId, String userId) {
		return engine.getTaskService().createTaskQuery().taskId(taskId)
				.taskCandidateUser(userId).includeAssignedTasks().count() > 0;
	}

	/**
	 * Refuses to claim a task that names its candidates, unless the caller is one
	 * of them - as a user, or through a group or a role - or an Admin or a
	 * Supervisor. A task without candidates is open to everyone. Who is a
	 * candidate is the engine's answer, the same the list of the tasks one can
	 * claim is made with.
	 */
	private static void requireCandidate(javax.jcr.Session session, ProcessEngine engine, TaskEntity task)
			throws Exception {
		String userId = session.getUserID();
		if (userId.equals(task.getAssignee()) || isAdminOrSupervisor(session)) {
			return;
		}
		if (namesCandidates(engine, task.getId()) && !isCandidate(engine, task.getId(), userId)) {
			throw new javax.jcr.AccessDeniedException("Only a candidate for this task can claim it.");
		}
	}

	/** Whether the caller is an Admin or holds the {@code supervisor} role. */
	private static boolean isAdminOrSupervisor(javax.jcr.Session session) throws Exception {
		if (isAdministrator(session)) {
			return true;
		}
		return org.mintjams.jcr.Workspace.class.cast(session.getWorkspace())
				.getIdentityProvider()
				.getUser(session.getUserID())
				.hasRole("supervisor");
	}

	private static String requireTaskId(String taskId) {
		if (taskId == null || taskId.isEmpty()) {
			throw new IllegalArgumentException("taskId is required");
		}
		return taskId;
	}

	private static javax.jcr.Session callerSession(DataFetchingEnvironment environment) {
		return GraphQLExecutionContext.from(environment).getCallerSession();
	}

	private static final String CTX_DISPLAY_NAMES = PlatformBpmWiringContributor.class.getName() + ".displayNames";

	/**
	 * The display-name resolver of this request, shared by every field that maps
	 * a user id, so a list naming the same user many times looks it up once.
	 */
	private static PrincipalDisplayNameResolver displayNames(DataFetchingEnvironment environment) {
		return environment.getGraphQlContext().computeIfAbsent(CTX_DISPLAY_NAMES,
				k -> new PrincipalDisplayNameResolver(callerSession(environment)));
	}

	/** {@code Task.assigneeDisplayName}, for every query and mutation that returns a task. */
	@SuppressWarnings("unchecked")
	private static Object taskAssigneeDisplayName(DataFetchingEnvironment environment) {
		Object source = environment.getSource();
		if (!(source instanceof Map)) {
			return null;
		}
		Object assignee = ((Map<String, Object>) source).get("assignee");
		return (assignee instanceof String) ? displayNames(environment).getUserDisplayName((String) assignee) : null;
	}

	// ---- app, subject and records (ProcessRecords) ---------------------------
	// Resolved per field from the source map, so a list pays for them only when
	// they are selected. The records of an instance are read once per request.

	private static final String CTX_RECORDS = PlatformBpmWiringContributor.class.getName() + ".records";

	@SuppressWarnings("unchecked")
	private static Map<String, Object> sourceMap(DataFetchingEnvironment environment) {
		Object source = environment.getSource();
		return (source instanceof Map) ? (Map<String, Object>) source : null;
	}

	private static String stringOf(Map<String, Object> m, String key) {
		Object v = (m != null) ? m.get(key) : null;
		return (v instanceof String && !((String) v).isEmpty()) ? (String) v : null;
	}

	/** The key of a definition, from the map when it carries it, else from the engine. */
	private static String definitionKey(ProcessEngine engine, String definitionId, String known) {
		if (known != null) {
			return known;
		}
		if (definitionId == null) {
			return null;
		}
		try {
			return engine.getRepositoryService().getProcessDefinition(definitionId).getKey();
		} catch (Exception ex) {
			return null;
		}
	}

	/** The records and comments of an instance with display names, read once per request. */
	private static ProcessRecords.Trail trail(DataFetchingEnvironment environment, String processInstanceId,
			String definitionKey) {
		Map<String, ProcessRecords.Trail> cache = environment.getGraphQlContext()
				.computeIfAbsent(CTX_RECORDS, k -> new HashMap<String, ProcessRecords.Trail>());
		return cache.computeIfAbsent(processInstanceId, id -> {
			PrincipalDisplayNameResolver resolver = displayNames(environment);
			ProcessRecords.Trail trail = ProcessRecords.trail(engine(environment), id, definitionKey);
			for (Map<String, Object> r : trail.records) {
				r.put("userDisplayName", resolver.getUserDisplayName((String) r.get("userId")));
			}
			for (Map<String, Object> c : trail.comments) {
				c.put("userDisplayName", resolver.getUserDisplayName((String) c.get("userId")));
			}
			return trail;
		});
	}

	/** The records of an instance with display names, read once per request. */
	private static List<Map<String, Object>> records(DataFetchingEnvironment environment, String processInstanceId,
			String definitionKey) {
		if (processInstanceId == null || definitionKey == null) {
			return Collections.emptyList();
		}
		return trail(environment, processInstanceId, definitionKey).records;
	}

	/** The comments people wrote in an instance, oldest first, with display names; read once per request. */
	private static List<Map<String, Object>> comments(DataFetchingEnvironment environment, String processInstanceId,
			String definitionKey) {
		if (processInstanceId == null || definitionKey == null) {
			return Collections.emptyList();
		}
		return trail(environment, processInstanceId, definitionKey).comments;
	}

	private static Object last(List<Map<String, Object>> list) {
		return list.isEmpty() ? null : list.get(list.size() - 1);
	}

	/** The comments of a task's process instance; the key is resolved as for its records. */
	private static List<Map<String, Object>> commentsOfTask(DataFetchingEnvironment environment) {
		Map<String, Object> task = sourceMap(environment);
		ProcessEngine engine = engine(environment);
		return comments(environment, stringOf(task, "processInstanceId"),
				definitionKey(engine, stringOf(task, "processDefinitionId"), stringOf(task, "processDefinitionKey")));
	}

	private static Object taskComments(DataFetchingEnvironment environment) {
		return isEventPayload(environment) ? new ArrayList<>() : commentsOfTask(environment);
	}

	private static Object taskLatestComment(DataFetchingEnvironment environment) {
		return isEventPayload(environment) ? null : last(commentsOfTask(environment));
	}

	private static Object historyComments(DataFetchingEnvironment environment) {
		Map<String, Object> entry = sourceMap(environment);
		return comments(environment, stringOf(entry, "id"), stringOf(entry, "definitionKey"));
	}

	private static Object historyLatestComment(DataFetchingEnvironment environment) {
		Map<String, Object> entry = sourceMap(environment);
		return last(comments(environment, stringOf(entry, "id"), stringOf(entry, "definitionKey")));
	}

	/** Whether comments can be written: every history level but none. */
	private static Object processCommentsEnabled(DataFetchingEnvironment environment) {
		return ProcessRecords.commentsKept(engine(environment));
	}

	/**
	 * The record a list previews: the last one whose body says something. A
	 * step recorded without words after it (an outcome named by an event) does
	 * not blank the preview. Without any such body, the last record.
	 */
	private static Object latest(List<Map<String, Object>> records) {
		for (int i = records.size() - 1; i >= 0; i--) {
			if (ProcessRecords.hasBodyText(records.get(i))) {
				return records.get(i);
			}
		}
		return records.isEmpty() ? null : records.get(records.size() - 1);
	}

	private static Object taskApp(DataFetchingEnvironment environment) {
		return ProcessRecords.app(engine(environment), stringOf(sourceMap(environment), "processDefinitionId"));
	}

	private static Object taskSubject(DataFetchingEnvironment environment) {
		if (isEventPayload(environment)) {
			return null;
		}
		Map<String, Object> task = sourceMap(environment);
		ProcessEngine engine = engine(environment);
		String definitionId = stringOf(task, "processDefinitionId");
		return ProcessRecords.subject(engine, definitionId,
				definitionKey(engine, definitionId, stringOf(task, "processDefinitionKey")),
				stringOf(task, "processInstanceId"), false);
	}

	private static Object taskLatestRecord(DataFetchingEnvironment environment) {
		if (isEventPayload(environment)) {
			return null;
		}
		Map<String, Object> task = sourceMap(environment);
		ProcessEngine engine = engine(environment);
		String definitionId = stringOf(task, "processDefinitionId");
		return latest(records(environment, stringOf(task, "processInstanceId"),
				definitionKey(engine, definitionId, stringOf(task, "processDefinitionKey"))));
	}

	private static Object definitionApp(DataFetchingEnvironment environment) {
		return ProcessRecords.app(engine(environment), stringOf(sourceMap(environment), "id"));
	}

	private static Object definitionStartFormReadable(DataFetchingEnvironment environment) {
		String formKey = stringOf(sourceMap(environment), "startFormKey");
		if (formKey == null || formKey.isEmpty()) {
			return null;
		}
		try {
			StartForms.checkReadable(callerSession(environment), formKey);
			return true;
		} catch (javax.jcr.AccessDeniedException ex) {
			return false;
		} catch (javax.jcr.RepositoryException ex) {
			// One form key that cannot be looked up must not fail the whole list;
			// opening the form tells what is wrong with it.
			CmsService.getLogger(PlatformBpmWiringContributor.class)
					.warn("The start form could not be looked up: " + formKey, ex);
			return true;
		}
	}

	private static Object historyApp(DataFetchingEnvironment environment) {
		return ProcessRecords.app(engine(environment), stringOf(sourceMap(environment), "definitionId"));
	}

	private static Object historySubject(DataFetchingEnvironment environment) {
		Map<String, Object> entry = sourceMap(environment);
		String state = stringOf(entry, "state");
		boolean ended = !"ACTIVE".equals(state) && !"SUSPENDED".equals(state);
		return ProcessRecords.subject(engine(environment), stringOf(entry, "definitionId"),
				stringOf(entry, "definitionKey"), stringOf(entry, "id"), ended);
	}

	private static Object historyLatestRecord(DataFetchingEnvironment environment) {
		Map<String, Object> entry = sourceMap(environment);
		return latest(records(environment, stringOf(entry, "id"), stringOf(entry, "definitionKey")));
	}

	private static Object historyRecords(DataFetchingEnvironment environment) {
		Map<String, Object> entry = sourceMap(environment);
		return records(environment, stringOf(entry, "id"), stringOf(entry, "definitionKey"));
	}

	/**
	 * Partial {@code Task} projection returned by the task mutations (mirrors the
	 * handmade {@code BpmMutationExecutor.getTaskMap}): a flat map of the scalar
	 * fields, with candidate users/groups and variables left empty — the Webtop
	 * re-queries the task to refresh those. {@code processInstance} is intentionally
	 * not embedded; mutation selection sets never request it.
	 */
	private static Map<String, Object> getTaskMap(ProcessEngine engine, String taskId) {
		Task task = engine.getTaskService().createTaskQuery().taskId(taskId).initializeFormKeys().singleResult();
		if (task == null) {
			Map<String, Object> m = new HashMap<>();
			m.put("id", taskId);
			m.put("name", null);
			m.put("assignee", null);
			m.put("owner", null);
			return m;
		}
		Map<String, Object> m = new HashMap<>();
		m.put("id", task.getId());
		m.put("name", task.getName());
		m.put("description", task.getDescription());
		m.put("assignee", task.getAssignee());
		m.put("owner", task.getOwner());
		m.put("created", formatDate(task.getCreateTime()));
		m.put("due", formatDate(task.getDueDate()));
		m.put("followUp", formatDate(task.getFollowUpDate()));
		m.put("priority", task.getPriority());
		m.put("suspended", task.isSuspended());
		m.put("revision", revisionOf(task));
		m.put("processInstanceId", task.getProcessInstanceId());
		m.put("processDefinitionId", task.getProcessDefinitionId());
		m.put("executionId", task.getExecutionId());
		m.put("taskDefinitionKey", task.getTaskDefinitionKey());
		m.put("formKey", task.getFormKey());
		m.put("processDefinitionKey", null);
		m.put("candidateUsers", new ArrayList<>());
		m.put("candidateGroups", new ArrayList<>());
		m.put("variables", new ArrayList<>());
		m.put("localVariables", new ArrayList<>());
		return m;
	}

	// ---- mappers (mirror BpmQueryExecutor) ---------------------------------

	private static Map<String, Object> mapProcessDefinition(ProcessEngine engine, ProcessDefinition def) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", def.getId());
		m.put("key", def.getKey());
		m.put("name", def.getName());
		m.put("description", def.getDescription());
		m.put("version", def.getVersion());
		m.put("deploymentId", def.getDeploymentId());
		try {
			Deployment deployment = engine.getRepositoryService().createDeploymentQuery()
					.deploymentId(def.getDeploymentId()).singleResult();
			m.put("deploymentName", (deployment != null) ? deployment.getName() : null);
		} catch (Exception ex) {
			m.put("deploymentName", null);
		}
		m.put("resourceName", def.getResourceName());
		m.put("diagramResourceName", def.getDiagramResourceName());
		m.put("suspended", def.isSuspended());
		m.put("category", def.getCategory());
		try {
			m.put("startFormKey", engine.getFormService().getStartFormKey(def.getId()));
		} catch (Exception ex) {
			m.put("startFormKey", null);
		}
		return m;
	}

	private static Map<String, Object> mapHistoricProcessInstance(ProcessEngine engine, HistoricProcessInstance inst,
			boolean includeVariables) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", inst.getId());
		m.put("definitionId", inst.getProcessDefinitionId());
		m.put("definitionKey", inst.getProcessDefinitionKey());
		m.put("businessKey", inst.getBusinessKey());
		m.put("suspended", inst.getState() != null && inst.getState().contains("SUSPENDED"));
		m.put("ended", inst.getEndTime() != null);
		m.put("startTime", formatDate(inst.getStartTime()));
		m.put("endTime", formatDate(inst.getEndTime()));
		m.put("durationInMillis", inst.getDurationInMillis());
		try {
			IncidentQuery incQuery = engine.getRuntimeService().createIncidentQuery().processInstanceId(inst.getId());
			m.put("incidentCount", (int) incQuery.count());
		} catch (Exception ex) {
			m.put("incidentCount", 0);
		}
		List<Map<String, Object>> varList = new ArrayList<>();
		if (includeVariables) {
			try {
				for (HistoricVariableInstance v : engine.getHistoryService().createHistoricVariableInstanceQuery()
						.processInstanceId(inst.getId()).list()) {
					varList.add(mapHistoricVariable(v));
				}
			} catch (Exception ignore) {
				// fall through with whatever was collected
			}
		}
		m.put("variables", varList);
		return m;
	}

	private static Map<String, Object> mapHistoricVariable(HistoricVariableInstance v) {
		Map<String, Object> m = new HashMap<>();
		m.put("name", v.getName());
		m.put("type", v.getTypeName());
		Object val = v.getValue();
		if (val instanceof Date) {
			m.put("value", formatDate((Date) val));
		} else if (val instanceof byte[]) {
			// A bytes variable is how a script passes a text longer than the
			// 4000 characters a string variable may hold; hand it back as text.
			m.put("value", new String((byte[]) val, StandardCharsets.UTF_8));
		} else {
			m.put("value", val != null ? val.toString() : null);
		}
		m.put("valueInfo", null);
		return m;
	}

	private static Map<String, Object> mapTask(ProcessEngine engine, Task task, boolean includeDetails,
			Map<String, Map<String, Object>> instanceMap) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", task.getId());
		m.put("name", task.getName());
		m.put("description", task.getDescription());
		m.put("assignee", task.getAssignee());
		m.put("owner", task.getOwner());
		m.put("created", formatDate(task.getCreateTime()));
		m.put("due", formatDate(task.getDueDate()));
		m.put("followUp", formatDate(task.getFollowUpDate()));
		m.put("priority", task.getPriority());
		m.put("suspended", task.isSuspended());
		m.put("revision", revisionOf(task));
		m.put("processInstanceId", task.getProcessInstanceId());
		m.put("processDefinitionId", task.getProcessDefinitionId());
		m.put("executionId", task.getExecutionId());
		m.put("taskDefinitionKey", task.getTaskDefinitionKey());
		m.put("formKey", task.getFormKey());

		// Embed the parent process instance so `task { processInstance { businessKey } }`
		// resolves (the engine's Task does not expose businessKey directly).
		Map<String, Object> piMap = (instanceMap != null && task.getProcessInstanceId() != null)
				? instanceMap.get(task.getProcessInstanceId())
				: null;
		if (piMap == null) {
			piMap = new HashMap<>();
			piMap.put("id", task.getProcessInstanceId());
			piMap.put("definitionId", task.getProcessDefinitionId());
			piMap.put("definitionKey", null);
			piMap.put("businessKey", null);
			piMap.put("suspended", task.isSuspended());
			piMap.put("ended", false);
			piMap.put("startTime", null);
			piMap.put("endTime", null);
			piMap.put("durationInMillis", null);
			piMap.put("incidentCount", 0);
			piMap.put("variables", new ArrayList<>());
		}
		m.put("processInstance", piMap);

		Object piDefKey = piMap.get("definitionKey");
		if (piDefKey instanceof String && !((String) piDefKey).isEmpty()) {
			m.put("processDefinitionKey", piDefKey);
		} else if (task.getProcessDefinitionId() != null) {
			try {
				ProcessDefinition def = engine.getRepositoryService().createProcessDefinitionQuery()
						.processDefinitionId(task.getProcessDefinitionId()).singleResult();
				m.put("processDefinitionKey", (def != null) ? def.getKey() : null);
			} catch (Exception ex) {
				m.put("processDefinitionKey", null);
			}
		} else {
			m.put("processDefinitionKey", null);
		}

		if (includeDetails) {
			List<String> candidateUsers = new ArrayList<>();
			List<String> candidateGroups = new ArrayList<>();
			try {
				for (IdentityLink link : engine.getTaskService().getIdentityLinksForTask(task.getId())) {
					if (IdentityLinkType.CANDIDATE.equals(link.getType())) {
						if (link.getUserId() != null) {
							candidateUsers.add(link.getUserId());
						}
						if (link.getGroupId() != null) {
							candidateGroups.add(link.getGroupId());
						}
					}
				}
			} catch (Exception ignore) {}
			m.put("candidateUsers", candidateUsers);
			m.put("candidateGroups", candidateGroups);

			m.put("variables", variableList(engine.getTaskService().getVariables(task.getId())));
			m.put("localVariables", variableList(engine.getTaskService().getVariablesLocal(task.getId())));
		} else {
			m.put("candidateUsers", new ArrayList<>());
			m.put("candidateGroups", new ArrayList<>());
			m.put("variables", new ArrayList<>());
			m.put("localVariables", new ArrayList<>());
		}
		return m;
	}

	private static List<Map<String, Object>> variableList(Map<String, Object> vars) {
		List<Map<String, Object>> varList = new ArrayList<>();
		if (vars != null) {
			for (Map.Entry<String, Object> e : vars.entrySet()) {
				varList.add(mapSimpleVariable(e.getKey(), e.getValue()));
			}
		}
		return varList;
	}

	/** Batch-fetch HistoricProcessInstance for the tasks → {id → ProcessInstance map} (mirrors buildProcessInstanceMap). */
	private static Map<String, Map<String, Object>> buildProcessInstanceMap(ProcessEngine engine, List<Task> tasks) {
		if (tasks == null || tasks.isEmpty()) {
			return Collections.emptyMap();
		}
		Set<String> ids = new HashSet<>();
		for (Task t : tasks) {
			String pid = t.getProcessInstanceId();
			if (pid != null && !pid.isEmpty()) {
				ids.add(pid);
			}
		}
		if (ids.isEmpty()) {
			return Collections.emptyMap();
		}
		Map<String, Map<String, Object>> out = new HashMap<>();
		try {
			for (HistoricProcessInstance hpi : engine.getHistoryService().createHistoricProcessInstanceQuery()
					.processInstanceIds(ids).list()) {
				Map<String, Object> m = new HashMap<>();
				m.put("id", hpi.getId());
				m.put("definitionId", hpi.getProcessDefinitionId());
				m.put("definitionKey", hpi.getProcessDefinitionKey());
				m.put("businessKey", hpi.getBusinessKey());
				m.put("suspended", hpi.getState() != null && hpi.getState().contains("SUSPENDED"));
				m.put("ended", hpi.getEndTime() != null);
				m.put("startTime", formatDate(hpi.getStartTime()));
				m.put("endTime", formatDate(hpi.getEndTime()));
				m.put("durationInMillis", hpi.getDurationInMillis());
				// Complete the ProcessInstance shape so non-null fields resolve if selected.
				m.put("incidentCount", 0);
				m.put("variables", new ArrayList<>());
				out.put(hpi.getId(), m);
			}
		} catch (Exception ignore) {
			// Callers handle a missing entry gracefully (fallback piMap in mapTask).
		}
		return out;
	}

	private static Map<String, Object> mapSimpleVariable(String name, Object value) {
		Map<String, Object> m = new HashMap<>();
		m.put("name", name);
		m.put("valueInfo", null);
		if (value == null) {
			m.put("type", "Null");
			m.put("value", null);
		} else if (value instanceof Date) {
			m.put("type", "Date");
			m.put("value", formatDate((Date) value));
		} else if (value instanceof String) {
			m.put("type", "String");
			m.put("value", value.toString());
		} else if (value instanceof Long) {
			m.put("type", "Long");
			m.put("value", value.toString());
		} else if (value instanceof Integer) {
			m.put("type", "Integer");
			m.put("value", value.toString());
		} else if (value instanceof Double || value instanceof Float) {
			m.put("type", "Double");
			m.put("value", value.toString());
		} else if (value instanceof Boolean) {
			m.put("type", "Boolean");
			m.put("value", value.toString());
		} else if (value instanceof byte[]) {
			// A bytes variable is how a script passes a text longer than the
			// 4000 characters a string variable may hold; hand it back as text.
			m.put("type", "Bytes");
			m.put("value", new String((byte[]) value, StandardCharsets.UTF_8));
		} else {
			m.put("type", "Object");
			m.put("value", value.toString());
		}
		return m;
	}

	private static Map<String, Object> mapIncident(ProcessEngine engine, Incident inc, boolean withStack) {
		Map<String, Object> m = new HashMap<>();
		m.put("id", inc.getId());
		m.put("type", inc.getIncidentType());
		m.put("message", inc.getIncidentMessage());
		m.put("incidentTimestamp", formatDate(inc.getIncidentTimestamp()));
		m.put("activityId", inc.getActivityId());
		m.put("executionId", inc.getExecutionId());
		m.put("processInstanceId", inc.getProcessInstanceId());
		m.put("processDefinitionId", inc.getProcessDefinitionId());
		m.put("causeIncidentId", inc.getCauseIncidentId());
		m.put("rootCauseIncidentId", inc.getRootCauseIncidentId());
		m.put("configuration", inc.getConfiguration());
		m.put("annotation", inc.getAnnotation());
		m.put("tenantId", inc.getTenantId());
		// activityName falls back to activityId (display names are resolved client-side).
		m.put("activityName", inc.getActivityId());

		String defKey = null;
		try {
			ProcessDefinition def = engine.getRepositoryService().createProcessDefinitionQuery()
					.processDefinitionId(inc.getProcessDefinitionId()).singleResult();
			if (def != null) {
				defKey = def.getKey();
			}
		} catch (Exception ignore) {}
		m.put("processDefinitionKey", defKey);

		// For failedJob incidents, configuration holds the Job id → jobRetries / stackTrace.
		String jobId = null;
		int retries = 0;
		String stackTrace = null;
		if ("failedJob".equals(inc.getIncidentType()) && inc.getConfiguration() != null) {
			jobId = inc.getConfiguration();
			try {
				Job job = engine.getManagementService().createJobQuery().jobId(jobId).singleResult();
				if (job != null) {
					retries = job.getRetries();
				}
			} catch (Exception ignore) {}
			if (withStack) {
				try {
					stackTrace = engine.getManagementService().getJobExceptionStacktrace(jobId);
				} catch (Exception ignore) {}
			}
		}
		m.put("jobId", jobId);
		m.put("jobRetries", retries);
		m.put("stackTrace", stackTrace);
		return m;
	}

	// ---- helpers (mirror BpmQueryExecutor) ---------------------------------

	private static ProcessEngine engine(DataFetchingEnvironment environment) {
		String workspaceName = GraphQLExecutionContext.from(environment).getWorkspaceName();
		return CmsService.getWorkspaceProcessEngineProvider(workspaceName).getProcessEngine();
	}

	private static int firstArg(DataFetchingEnvironment environment, int defaultValue) {
		Integer first = environment.getArgument("first");
		return (first != null) ? first : defaultValue;
	}

	/** Relay connection over the full list (cursor = base64("cursor:" + index)), mirroring buildConnection. */
	private static Map<String, Object> connection(List<Map<String, Object>> items, int first, String afterCursor) {
		int totalCount = items.size();
		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}
		List<Map<String, Object>> edges = new ArrayList<>();
		int endPosition = Math.min(startPosition + first, totalCount);
		for (int i = startPosition; i < endPosition; i++) {
			Map<String, Object> edge = new HashMap<>();
			edge.put("node", items.get(i));
			edge.put("cursor", encodeCursor(i));
			edges.add(edge);
		}
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", endPosition < totalCount);
		pageInfo.put("hasPreviousPage", startPosition > 0);
		pageInfo.put("startCursor", edges.isEmpty() ? null : encodeCursor(startPosition));
		pageInfo.put("endCursor", edges.isEmpty() ? null : encodeCursor(endPosition - 1));
		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", totalCount);
		return connection;
	}

	private static String encodeCursor(int position) {
		return Base64.getEncoder().encodeToString(("cursor:" + position).getBytes(StandardCharsets.UTF_8));
	}

	private static int decodeCursor(String cursor) {
		try {
			String decoded = new String(Base64.getDecoder().decode(cursor), StandardCharsets.UTF_8);
			if (decoded.startsWith("cursor:")) {
				return Integer.parseInt(decoded.substring("cursor:".length()));
			}
		} catch (Exception ignore) {}
		return 0;
	}

	private static String formatDate(Date date) {
		return ISO8601.format(date);
	}

	/**
	 * Parses an ISO-8601 date filter argument. An unparseable value is a
	 * client error and surfaces as such, rather than being swallowed and the
	 * filter silently dropped from the query.
	 */
	private static Date parseDate(String isoString) {
		return Date.from(ISO8601.parseInstant(isoString));
	}

	/**
	 * Resolves the time zone in which calendar-day boundaries ("today", "this
	 * week") are computed for {@code taskCounts}. A blank argument falls back
	 * to UTC so the result is deterministic and independent of the server's
	 * operating-system time zone. A malformed or tzdata-unknown zone name (for
	 * example a client sending {@code Europe/Kyiv} to a JVM whose bundled
	 * tzdata predates the rename) also falls back to UTC rather than failing:
	 * the zone only shifts two of the six counts by a day boundary, so it must
	 * not abort the whole aggregate and blank the dashboard.
	 */
	private static ZoneId resolveZone(String timeZone) {
		if (timeZone != null && !timeZone.isEmpty()) {
			try {
				return ZoneId.of(timeZone);
			} catch (RuntimeException ignore) {
				// Fall through to UTC (graceful degradation, see above).
			}
		}
		return ZoneOffset.UTC;
	}

	private static String loadSchema() throws Exception {
		try (InputStream in = PlatformBpmWiringContributor.class.getResourceAsStream(SCHEMA_RESOURCE)) {
			if (in == null) {
				throw new IllegalStateException("BPM GraphQL schema resource not found: " + SCHEMA_RESOURCE);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
