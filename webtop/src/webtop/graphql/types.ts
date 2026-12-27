/**
 * GraphQL Type Definitions
 * Generated from GRAPHQL_SCHEMA.graphql
 */

// =============================================================================
// Common Types
// =============================================================================

export interface PageInfo {
  hasNextPage: boolean;
  hasPreviousPage: boolean;
  startCursor: string | null;
  endCursor: string | null;
}

/** Self-service profile update: the caller's own display name and email. */
export interface UpdateMyProfileInput {
  displayName?: string;
  /** An empty string clears the address. */
  mail?: string;
}

export type SortOrder = 'ASC' | 'DESC';

// =============================================================================
// Content Management (JCR)
// =============================================================================

export interface LockInfo {
  lockOwner: string;
  lockOwnerDisplayName?: string | null;
  isDeep: boolean;
  isSessionScoped: boolean;
  isLockOwningSession: boolean;
  // True when the lock is held by the current user. Unlike isLockOwningSession,
  // this also matches open-scoped locks taken by the same principal in an
  // earlier session (e.g. locks created from the content browser).
  isLockOwner?: boolean;
}

export interface Node {
  path: string;
  name: string;
  nodeType: string;
  // Stable JCR identifier, present for EVERY node (unlike uuid, which is set only
  // for mix:referenceable nodes). Prefer this as the durable identity key.
  id: string;
  uuid?: string;
  created: string;
  createdBy: string;
  createdByDisplayName?: string | null;
  modified: string;
  modifiedBy: string;
  modifiedByDisplayName?: string | null;
  mimeType?: string;
  size?: number;
  encoding?: string;
  downloadUrl?: string;
  scriptable?: boolean;
  webRender?: WebRender;
  dataset?: Dataset | null;
  hasChildren?: boolean;
  isLocked?: boolean;
  lockInfo?: LockInfo;
  isVersionable?: boolean;
  isCheckedOut?: boolean;
  baseVersionName?: string;
  properties: Property[];
  score?: number;
  /** The caller's effective privileges; fetched only by the queries that ask for it. */
  permissions?: NodePermissions;
}

/** What the caller may do with a node, from the repository's access control. */
export interface NodePermissions {
  read: boolean;
  write: boolean;
  /** Whether files and folders can be created in it; false for a file. */
  addChildren: boolean;
  remove: boolean;
  lock: boolean;
  manageVersions: boolean;
  readAccessControl: boolean;
  modifyAccessControl: boolean;
}

/**
 * A folder as the folder picker lists it: the node fields it needs and
 * whether the caller may create something in it.
 */
export interface FolderEntry {
  path: string;
  name: string;
  nodeType: string;
  hasChildren: boolean;
  addChildren: boolean;
}

export interface Property {
  name: string;
  propertyValue: PropertyValue;
}

/**
 * How a file node is rendered when served over the web. The server resolves the
 * template binding from the file's own `web.template` property or, failing that,
 * the nearest ancestor folder's `.web.yml` descriptor, so clients do not have to
 * re-derive it (and could not, when the binding lives in a folder descriptor
 * rather than a per-file property).
 */
export interface WebRender {
  /** Whether the file is bound to a template and is therefore served as rendered output. */
  templated: boolean;
  /** Whether the binding comes from a folder `.web.yml` descriptor rather than a per-file property. */
  fromDescriptor: boolean;
  /** The source extension the file name carries (e.g. `md`), or null if it carries none. */
  source?: string | null;
  /** Allowed output extensions (e.g. `["html", "rss"]`); empty means any. */
  outputs: string[];
  /**
   * Nearest ancestor site document root path (e.g. `/content/public`), or null
   * when no ancestor folder declares one via `.web.yml` (`site.root: true`).
   * The folder the public site is mounted at; clients rewrite site-root-absolute
   * references (e.g. `/docs/css/docs.css`) beneath it for the active mount point.
   */
  documentRoot?: string | null;
}

/**
 * A dataset: a folder carrying a `.dataset.yml` descriptor, whose direct child
 * files are its rows. The server resolves it for the folder itself and for
 * every file directly inside it, so a client looking at one row sees the
 * columns declared in the folder (see Datasets.java for the descriptor format).
 */
export interface Dataset {
  /** The descriptor's id, and the prefix of every stored property name. Fixed for the dataset's lifetime. */
  id: string;
  /** Path of the dataset folder. */
  path: string;
  /** Display name; falls back to the id. */
  label: string;
  description?: string | null;
  /** The columns, in declaration order. */
  properties: DatasetProperty[];
  /** The rows are written by a process, not by people: shown, not edited. */
  managed: boolean;
  /** The block attributes a block starts with when linked to the folder, or null. */
  view?: Record<string, any> | null;
}

/** JCR property types a dataset column may declare. */
export type DatasetPropertyType = 'STRING' | 'LONG' | 'DOUBLE' | 'DECIMAL' | 'BOOLEAN' | 'DATE';

/** One column of a dataset. */
export interface DatasetProperty {
  /** The key as written in the descriptor. */
  key: string;
  /** The property name the value is stored under on each row: `<dataset id>_<key>`. */
  name: string;
  /** Display name; falls back to the key. */
  label: string;
  description?: string | null;
  type: DatasetPropertyType;
  multiple: boolean;
  required: boolean;
  /** Whether the column is included when the rows are printed; true unless the descriptor says `print: false`. */
  print: boolean;
  /** What a row added by a client starts with, as text; several only for a multi-valued column, empty for nothing. */
  defaultValues: string[];
  /** Allowed values; empty when any value of the type is allowed. */
  choices: DatasetChoice[];
}

/** One allowed value of a dataset column. */
export interface DatasetChoice {
  value: string;
  label: string;
  /** A swatch key from the shared palette (lib/color-palette) the value is shown with; null for none. */
  color?: string | null;
}

/**
 * Detect whether a JCR node represents a folder (collection).
 *
 * The GraphQL schema does not expose `isCollection` directly, so callers must
 * derive it from `nodeType` (with `hasChildren`/`mimeType` as a fallback for
 * unknown types). Accepts a partial Node so it can be used against raw query
 * results or already-mapped objects without forcing a full type cast.
 */
export function isFolderNode(
  node: Pick<Node, 'nodeType' | 'hasChildren' | 'mimeType'> | null | undefined
): boolean {
  if (!node) return false;
  const t = node.nodeType;
  if (t === 'nt:folder') return true;
  if (t?.endsWith(':folder') || t?.endsWith('Folder')) return true;
  return node.hasChildren === true && !node.mimeType;
}

export type PropertyValue =
  | StringPropertyValue
  | StringPropertyValueArray
  | LongPropertyValue
  | LongPropertyValueArray
  | DoublePropertyValue
  | DoublePropertyValueArray
  | DecimalPropertyValue
  | DecimalPropertyValueArray
  | BooleanPropertyValue
  | BooleanPropertyValueArray
  | DatePropertyValue
  | DatePropertyValueArray
  | BinaryPropertyValue
  | BinaryPropertyValueArray
  | NamePropertyValue
  | NamePropertyValueArray
  | PathPropertyValue
  | PathPropertyValueArray
  | ReferencePropertyValue
  | ReferencePropertyValueArray
  | WeakreferencePropertyValue
  | WeakreferencePropertyValueArray
  | UriPropertyValue
  | UriPropertyValueArray;

export interface StringPropertyValue {
  __typename: 'StringPropertyValue';
  type: string;
  value: string;
}

export interface StringPropertyValueArray {
  __typename: 'StringPropertyValueArray';
  type: string;
  values: string[];
}

export interface LongPropertyValue {
  __typename: 'LongPropertyValue';
  type: string;
  value: number;
}

export interface LongPropertyValueArray {
  __typename: 'LongPropertyValueArray';
  type: string;
  values: number[];
}

export interface DoublePropertyValue {
  __typename: 'DoublePropertyValue';
  type: string;
  value: number;
}

export interface DoublePropertyValueArray {
  __typename: 'DoublePropertyValueArray';
  type: string;
  values: number[];
}

/**
 * Decimal values are serialized as strings (BigDecimal.toPlainString) to
 * preserve arbitrary precision — e.g. money amounts — which a JS number
 * (IEEE double) cannot guarantee.
 */
export interface DecimalPropertyValue {
  __typename: 'DecimalPropertyValue';
  type: string;
  value: string;
}

export interface DecimalPropertyValueArray {
  __typename: 'DecimalPropertyValueArray';
  type: string;
  values: string[];
}

export interface BooleanPropertyValue {
  __typename: 'BooleanPropertyValue';
  type: string;
  value: boolean;
}

export interface BooleanPropertyValueArray {
  __typename: 'BooleanPropertyValueArray';
  type: string;
  values: boolean[];
}

export interface DatePropertyValue {
  __typename: 'DatePropertyValue';
  type: string;
  value: string;
}

export interface DatePropertyValueArray {
  __typename: 'DatePropertyValueArray';
  type: string;
  values: string[];
}

export interface BinaryPropertyValue {
  __typename: 'BinaryPropertyValue';
  type: string;
  value: string | null;
  mimeType?: string;
  size?: number;
}

export interface BinaryPropertyValueArray {
  __typename: 'BinaryPropertyValueArray';
  type: string;
  mimeTypes: (string | null)[];
  sizes: (number | null)[];
}

export interface NamePropertyValue {
  __typename: 'NamePropertyValue';
  type: string;
  value: string;
}

export interface NamePropertyValueArray {
  __typename: 'NamePropertyValueArray';
  type: string;
  values: string[];
}

export interface PathPropertyValue {
  __typename: 'PathPropertyValue';
  type: string;
  value: string;
}

export interface PathPropertyValueArray {
  __typename: 'PathPropertyValueArray';
  type: string;
  values: string[];
}

export interface ReferencePropertyValue {
  __typename: 'ReferencePropertyValue';
  type: string;
  value: string;
  path: string | null;
}

export interface ReferencePropertyValueArray {
  __typename: 'ReferencePropertyValueArray';
  type: string;
  values: string[];
  paths: (string | null)[];
}

export interface WeakreferencePropertyValue {
  __typename: 'WeakreferencePropertyValue';
  type: string;
  value: string;
  path: string | null;
}

export interface WeakreferencePropertyValueArray {
  __typename: 'WeakreferencePropertyValueArray';
  type: string;
  values: string[];
  paths: (string | null)[];
}

export interface UriPropertyValue {
  __typename: 'UriPropertyValue';
  type: string;
  value: string;
}

export interface UriPropertyValueArray {
  __typename: 'UriPropertyValueArray';
  type: string;
  values: string[];
}

export interface NodeEdge {
  node: Node;
  cursor: string;
}

export interface NodeConnection {
  edges: NodeEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

/** One label of a facet dimension and the number of matching nodes carrying it. */
export interface FacetEntry {
  label: string;
  count: number;
  /** Decimal value of a `facet accumulate` statistic; null when undefined. */
  number: number | null;
}

/** One facet dimension of a query's `facet accumulate` clause. */
export interface Facet {
  dimension: string;
  entries: FacetEntry[];
}

/** The count and facets of a query, with no node fetched. */
export interface FacetConnection {
  totalCount: number;
  facets: Facet[];
}

export interface PropertyValueInput {
  stringValue?: string;
  stringArrayValue?: string[];
  longValue?: number;
  longArrayValue?: number[];
  doubleValue?: number;
  doubleArrayValue?: number[];
  /** Decimal values travel as strings to preserve arbitrary precision. */
  decimalValue?: string;
  decimalArrayValue?: string[];
  booleanValue?: boolean;
  booleanArrayValue?: boolean[];
  dateValue?: string;
  dateArrayValue?: string[];
  binaryValue?: string;
  binaryUploadId?: string;
  binaryArrayUploadIds?: string[];
  binaryArrayItems?: { keepIndex?: number; uploadId?: string }[];
  nameValue?: string;
  nameArrayValue?: string[];
  pathValue?: string;
  pathArrayValue?: string[];
  referenceValue?: string;
  referenceArrayValue?: string[];
  weakReferenceValue?: string;
  weakReferenceArrayValue?: string[];
  uriValue?: string;
  uriArrayValue?: string[];
}

export interface PropertyInput {
  name: string;
  value: PropertyValueInput;
}

export interface SetPropertiesResult {
  node: Node | null;
  errors: PropertyError[];
}

export interface PropertyError {
  propertyName: string;
  message: string;
}

export interface Version {
  name: string;
  created: string;
  createdBy?: string;
  /** Display name of createdBy; only the version history query fills it. */
  createdByDisplayName?: string | null;
  predecessors: string[];
  successors: string[];
  frozenNodePath?: string;
  /** Labels attached to the version; only the version history query fills it. */
  labels?: string[];
}

export interface VersionEdge {
  node: Version;
  cursor: string;
}

export interface VersionConnection {
  edges: VersionEdge[];
  pageInfo: PageInfo;
  totalCount: number;
  baseVersion: Version | null;
  versionableUuid: string;
}

export interface Principal {
  id: string;
  displayName: string | null;
  isGroup: boolean;
  isRole?: boolean;
}

export interface AccessControlEntry {
  principal: Principal;
  privileges: string[];
  allow: boolean;
}

export interface AccessControl {
  entries: AccessControlEntry[];
}

export interface AccessControlEntryInput {
  principal: string;
  privileges: string[];
  allow?: boolean;
}

export interface EffectiveAccessControlPolicy {
  path: string;
  entries: AccessControlEntry[];
}

export interface PrincipalInfo {
  identifier: string;
  isGroup: boolean;
  isRole?: boolean;
  isService?: boolean;
  displayName?: string | null;
}

// =============================================================================
// Business Process Management (BPM)
// =============================================================================

export interface ProcessDefinition {
  id: string;
  key: string;
  name?: string;
  description?: string;
  version: number;
  deploymentId: string;
  deploymentName?: string;
  resourceName?: string;
  diagramResourceName?: string;
  suspended: boolean;
  tenantId?: string;
  category?: string;
  startFormKey?: string;
  /** False when the user may not read the start form, and so not start the process; null without a start form. */
  startFormReadable?: boolean | null;
  /** The Webtop app the process belongs to (relPath); selected by the process lists. */
  app?: string | null;
}

/** A value a subject or body shows: `date` is an ISO-8601 instant, `number` a number or its digits. */
export interface ProcessTextParam {
  type: 'string' | 'number' | 'boolean' | 'date';
  value: string | number | boolean;
}

/**
 * A subject or body of a process: the template the BPMN writes (`{{name}}`
 * placeholders), the i18n key whose message replaces it in the reader's
 * language, and the values of the variables it names.
 */
export interface ProcessText {
  key: string;
  template: string;
  params: Record<string, ProcessTextParam>;
}

/** A step somebody took in a process, as recorded (ProcessRecords on the server). */
export interface ProcessRecord {
  id: string;
  time?: string | null;
  userId?: string | null;
  userDisplayName?: string | null;
  /** The user task it belongs to; null for any other step. */
  taskId?: string | null;
  activityId?: string | null;
  /** startEvent | userTask | intermediateCatchEvent | boundaryEvent | receiveTask */
  activityType?: string | null;
  activityName?: string | null;
  body?: ProcessText | null;
}

/**
 * A comment somebody wrote in a process (TaskService.createComment): at a task
 * (given with its completion, or left for whoever takes it over), or on the
 * process itself (`taskId` null), written by an app when it started the
 * process or told it something.
 */
export interface ProcessComment {
  id: string;
  time?: string | null;
  userId?: string | null;
  userDisplayName?: string | null;
  /** The task it was written at; null when written on the process. */
  taskId?: string | null;
  message: string;
}

/** What an inbox shows of a process: selected only where it is shown. */
export interface ProcessSummary {
  app?: string | null;
  subject?: ProcessText | null;
  latestRecord?: ProcessRecord | null;
  latestComment?: ProcessComment | null;
}

export interface ProcessDefinitionEdge {
  node: ProcessDefinition;
  cursor: string;
}

export interface ProcessDefinitionConnection {
  edges: ProcessDefinitionEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface ProcessInstance {
  id: string;
  definitionId: string;
  definitionKey: string;
  businessKey?: string;
  caseInstanceId?: string;
  suspended: boolean;
  ended: boolean;
  tenantId?: string;
  startTime: string;
  endTime?: string;
  durationInMillis?: number;
  variables: ProcessVariable[];
  incidentCount: number;
}

export interface ProcessInstanceEdge {
  node: ProcessInstance;
  cursor: string;
}

export interface ProcessInstanceConnection {
  edges: ProcessInstanceEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface Task extends ProcessSummary {
  id: string;
  name: string;
  description?: string;
  assignee?: string;
  assigneeDisplayName?: string | null;
  owner?: string;
  created: string;
  due?: string;
  followUp?: string;
  priority: number;
  suspended: boolean;
  // The engine's optimistic-locking counter. Sent back as `expectedRevision`
  // so a write based on an outdated view of the task is refused (CONFLICT).
  revision?: number | null;
  processInstanceId: string;
  processDefinitionId: string;
  processDefinitionKey: string;
  executionId: string;
  taskDefinitionKey: string;
  formKey?: string;
  candidateUsers: string[];
  candidateGroups: string[];
  variables: ProcessVariable[];
  localVariables: ProcessVariable[];
  // Flattened from `processInstance.businessKey` so callers can read it
  // without traversing the relation. Populated by listTasks/getTask.
  businessKey?: string | null;
  // `definitionKey` is selected by the task subscriptions (event-hub).
  processInstance?: { businessKey?: string | null; definitionKey?: string | null } | null;
}

export interface TaskEdge {
  node: Task;
  cursor: string;
}

export interface TaskConnection {
  edges: TaskEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export type TaskSortField =
  | 'ID'
  | 'NAME'
  | 'ASSIGNEE'
  | 'CREATED'
  | 'DUE'
  | 'FOLLOW_UP'
  | 'PRIORITY'
  | 'PROCESS_INSTANCE_ID';

export interface TaskCounts {
  total: number;
  unassigned: number;
  assigned: number;
  overdue: number;
  dueToday: number;
  dueThisWeek: number;
}

export interface ProcessVariable {
  name: string;
  type: string;
  value: unknown;
  valueInfo?: unknown;
}

export type IncidentType = 'failedJob' | 'failedExternalTask' | 'custom';

export interface Incident {
  id: string;
  type: IncidentType;
  message: string;
  stackTrace?: string;
  activityId: string;
  activityName?: string;
  processInstanceId: string;
  processDefinitionId: string;
  processDefinitionKey?: string;
  executionId?: string;
  jobId?: string;
  jobRetries: number;
  causeIncidentId?: string;
  rootCauseIncidentId?: string;
  configuration?: string;
  annotation?: string;
  incidentTimestamp: string;
  tenantId?: string;
}

export interface IncidentEdge {
  node: Incident;
  cursor: string;
}

export interface IncidentConnection {
  edges: IncidentEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface ProcessVariableInput {
  name: string;
  type?: string;
  value: unknown;
  valueInfo?: unknown;
}

// ---- Process history (the Tasks app's history view) ----

export type ProcessHistoryScope = 'MINE' | 'ALL';

export interface ProcessHistoryAccess {
  /** Whether the caller may ask for scope ALL (Admin or Supervisor). */
  all: boolean;
  /** Whether the engine records who claimed / reassigned / completed each task. */
  operationsRecorded: boolean;
}

export interface ProcessHistoryOperation {
  id: string;
  time?: string | null;
  userId?: string | null;
  userDisplayName?: string | null;
  type: string;
  property?: string | null;
  oldValue?: string | null;
  newValue?: string | null;
  /** Set only when `property` names a user (assignee, owner). */
  oldValueDisplayName?: string | null;
  /** Set only when `property` names a user (assignee, owner). */
  newValueDisplayName?: string | null;
}

export interface ProcessHistoryStep {
  id: string;
  taskDefinitionKey?: string | null;
  name?: string | null;
  assignee?: string | null;
  assigneeDisplayName?: string | null;
  startTime?: string | null;
  endTime?: string | null;
  durationInMillis?: number | null;
  /** ACTIVE | COMPLETED | CANCELED */
  state: string;
  operations: ProcessHistoryOperation[];
}

export interface ProcessHistoryEntry extends ProcessSummary {
  id: string;
  definitionKey: string;
  definitionName?: string | null;
  definitionVersion?: number | null;
  businessKey?: string | null;
  startUserId?: string | null;
  startUserDisplayName?: string | null;
  startTime?: string | null;
  endTime?: string | null;
  durationInMillis?: number | null;
  /** ACTIVE | SUSPENDED | COMPLETED | EXTERNALLY_TERMINATED | INTERNALLY_TERMINATED */
  state: string;
  /** Selected only for a single entry. */
  steps?: ProcessHistoryStep[];
  /** Every record, oldest first. Selected only for a single entry. */
  records?: ProcessRecord[];
  /** Every comment, oldest first. Selected only for a single entry. */
  comments?: ProcessComment[];
}

export interface ProcessHistoryEdge {
  node: ProcessHistoryEntry;
  cursor: string;
}

export interface ProcessHistoryConnection {
  edges: ProcessHistoryEdge[];
  pageInfo: Pick<PageInfo, 'hasNextPage' | 'endCursor'>;
  totalCount: number;
}

export interface ListProcessHistoryOptions {
  first?: number;
  after?: string;
  scope?: ProcessHistoryScope;
  definitionKey?: string;
  finished?: boolean;
}

export interface ActivityInstance {
  id: string;
  activityId: string;
  activityName?: string;
  activityType: string;
  startTime: string;
  endTime?: string;
  durationInMillis?: number;
  canceled: boolean;
  completeScope: boolean;
}

export interface TaskComment {
  id: string;
  taskId: string;
  userId: string;
  time: string;
  message: string;
}

export interface Deployment {
  id: string;
  name?: string;
  deploymentTime: string;
  source?: string;
  tenantId?: string;
}

export interface StartProcessInput {
  definitionKey?: string;
  definitionId?: string;
  businessKey?: string;
  variables?: ProcessVariableInput[];
}

export interface CompleteTaskInput {
  taskId: string;
  variables?: ProcessVariableInput[];
  // The `Task.revision` last read; a task changed since is not completed.
  expectedRevision?: number | null;
  // A comment given with the completion, kept as a comment of the task.
  comment?: string | null;
  withVariablesInReturn?: boolean;
}

export interface DeploymentResourceInput {
  name: string;
  content: string;
}

export interface DeployProcessInput {
  name: string;
  source?: string;
  resources: DeploymentResourceInput[];
  enableDuplicateFiltering?: boolean;
  deployChangedOnly?: boolean;
}

// =============================================================================
// Process Instance Migration
// =============================================================================

export interface MigrationInstruction {
  sourceActivityIds: string[];
  targetActivityIds: string[];
  updateEventTrigger: boolean;
}

export interface MigrationPlan {
  sourceProcessDefinitionId: string;
  targetProcessDefinitionId: string;
  instructions: MigrationInstruction[];
}

/**
 * Handle to the CMS background job that drives a process-instance migration.
 * The mutation returns this immediately; live progress is delivered via
 * `jobProgress(jobId: id)`. `abortable` is `false` for migrations because the
 * underlying batch cannot be safely cancelled mid-flight — the client uses
 * it to hide the Abort button on the migration overlay.
 */
export interface MigrationJob {
  id: string;
  jobType: string;
  status: string;
  abortable: boolean;
}

export interface CreateMigrationPlanInput {
  sourceProcessDefinitionId: string;
  targetProcessDefinitionId: string;
  mapEqualActivities?: boolean;
  updateEventTriggers?: boolean;
}

export interface MigrateProcessInstanceInput {
  sourceProcessDefinitionId: string;
  targetProcessDefinitionId: string;
  processInstanceIds?: string[];
  allActiveInstances?: boolean;
  mapEqualActivities?: boolean;
  updateEventTriggers?: boolean;
  skipCustomListeners?: boolean;
  skipIoMappings?: boolean;
}

// =============================================================================
// Enterprise Integration Patterns (Apache Camel)
// =============================================================================

// Mirrors Camel's org.apache.camel.ServiceStatus enum constant names
// (PascalCase), as returned by the server (ServiceStatus.name()); 'Unknown'
// is the server's fallback when the status is unavailable.
export type RouteState =
  | 'Started'
  | 'Stopped'
  | 'Suspended'
  | 'Starting'
  | 'Stopping'
  | 'Suspending'
  | 'Unknown';

export interface Route {
  id: string;
  routeId: string;
  description?: string;
  group?: string;
  status: RouteState;
  /** Readiness from Camel Health Checks: 'UP' | 'DOWN' | 'UNKNOWN'. */
  health?: HealthState | null;
  uptime?: string;
  uptimeMillis?: number;
  exchangesTotal: number;
  exchangesCompleted: number;
  exchangesFailed: number;
  exchangesInflight: number;
  meanProcessingTime?: number;
  maxProcessingTime?: number;
  minProcessingTime?: number;
  lastProcessingTime?: number;
  totalProcessingTime?: number;
  lastError?: RouteError;
  firstExchangeCompletedTime?: string;
  lastExchangeCompletedTime?: string;
  firstExchangeFailureTime?: string;
  lastExchangeFailureTime?: string;
  definition: RouteDefinition;
  endpoints: Endpoint[];
  consumers: Endpoint[];
  producers: Endpoint[];
  /** The state operators asked every node to keep the route in; FOLLOW when nobody did. */
  desiredState?: RouteDesiredState;
  /** The route's status on each registered node (administrators only; empty otherwise). */
  nodes?: RouteNodeState[];
}

/** The state operators asked every node to keep a route in; FOLLOW: the definition decides. */
export type RouteDesiredState = 'FOLLOW' | 'STARTED' | 'STOPPED' | 'SUSPENDED';

/** A route's status on one node. */
export interface RouteNodeState {
  nodeId: string;
  hostName: string | null;
  /** Whether this is the node that served the request. */
  self: boolean;
  /** Whether the node's heartbeat is fresh. */
  alive: boolean;
  /** 'Unknown' when the node has not reported the route. */
  status: RouteState;
}

export interface RouteError {
  exchangeId?: string;
  timestamp: string;
  message: string;
  stackTrace?: string;
  endpoint?: string;
}

export interface RouteEdge {
  node: Route;
  cursor: string;
}

export interface RouteConnection {
  edges: RouteEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

/**
 * A route's structured model, dumped from the live engine. Both Camel DSL
 * interchange formats are provided:
 *   - xml  : Camel XML DSL — fed to the shared <eip-canvas> for a faithful,
 *            auto-laid-out, read-only diagram.
 *   - yaml : Camel YAML DSL — human-friendly export.
 * Either may be null if the engine could not dump that representation.
 */
export interface RouteDefinition {
  id: string;
  xml: string | null;
  yaml: string | null;
}

export type EndpointState = 'STARTED' | 'STOPPED' | 'SUSPENDED';

export type HealthState = 'UP' | 'DOWN' | 'UNKNOWN';

export interface Endpoint {
  uri: string;
  component: string;
  state: EndpointState;
  remote: boolean;
  singleton: boolean;
  exchangesTotal?: number;
  exchangesCompleted?: number;
  exchangesFailed?: number;
  /**
   * Readiness from Camel Health Checks: reflects whether the external system
   * this endpoint talks to is actually reachable (as opposed to `state`, which
   * is the endpoint's lifecycle). 'UNKNOWN' when no health check covers it.
   */
  health?: HealthState | null;
}

export interface StartRouteInput {
  id: string;
}

export interface StopRouteInput {
  id: string;
  timeout?: number;
}

export interface SuspendRouteInput {
  id: string;
  timeout?: number;
}

export interface ResumeRouteInput {
  id: string;
}

// =============================================================================
// Subscription Events
// =============================================================================

export type NodeEventType =
  | 'CREATED'
  | 'MODIFIED'
  | 'DELETED'
  | 'MOVED'
  | 'LOCKED'
  | 'UNLOCKED'
  | 'CHECKED_IN'
  | 'CHECKED_OUT';

/**
 * A topic message (Subscription.topicMessage): a notification published by a
 * mutation or a script, not a record. The payload is data from `userId`.
 */
export interface TopicMessageEvent {
  topic: string;
  payload: unknown;
  // Who published it; null when the platform did.
  userId: string | null;
  messageId: string;
  timestamp: string;
}

export interface NodeChangeEvent {
  eventType: NodeEventType;
  // Absent on a DELETED drop signal for a node the subscriber cannot read: the
  // server withholds the path/name and the client drops the item by `identifier`.
  path?: string;
  // JCR identifier (UUID for referenceable nodes); the drop key for DELETED.
  identifier?: string;
  // Original path for MOVED events.
  sourcePath?: string;
  node?: Node;
  timestamp: string;
  userId: string;
  // The cluster node that committed the change (its org.mintjams.jcr.cluster.nodeId).
  nodeId?: string;
}

/** One folder's or file's total content size, as emitted by the `contentLengths` subscription. */
export interface ContentLengthEvent {
  /** The folder or file path, exactly as requested. */
  path: string;
  /** Total bytes of every nt:file under the folder, or of the file itself; null when it could not be determined. */
  size: number | null;
  /** Number of files counted in `size` (1 for a file); null together with `size`. */
  fileCount: number | null;
}

// =============================================================================
// Background jobs
// =============================================================================

export type JobStatus =
  | 'init'
  | 'queued'
  | 'running'
  | 'aborting'
  | 'completed'
  | 'aborted'
  | 'failed';

export interface InitDeleteNodesResult {
  jobId: string;
  status: JobStatus;
}

export interface AppendDeleteNodesResult {
  jobId: string;
  status: JobStatus;
  itemsAccepted: number;
}

export interface StartDeleteNodesResult {
  jobId: string;
  status: JobStatus;
  itemsTotal: number;
}

export interface AbortDeleteNodesResult {
  jobId: string;
  status: JobStatus;
}

/**
 * A job queued by a `start…` mutation that does its work in one go (the cloud
 * upload jobs): its id, its status, and the total when it is known at once.
 */
export interface JobRef {
  jobId: string;
  status: JobStatus;
  itemsTotal?: number | null;
}

export interface InitDownloadArchiveResult {
  jobId: string;
  status: JobStatus;
}

export interface AppendDownloadArchiveResult {
  jobId: string;
  status: JobStatus;
  itemsAccepted: number;
}

export interface StartDownloadArchiveResult {
  jobId: string;
  status: JobStatus;
  itemsTotal: number;
}

export interface AbortDownloadArchiveResult {
  jobId: string;
  status: JobStatus;
}

export interface InitImportArchiveResult {
  jobId: string;
  status: JobStatus;
}

export interface StartImportArchiveResult {
  jobId: string;
  status: JobStatus;
}

export interface AbortImportArchiveResult {
  jobId: string;
  status: JobStatus;
}

/**
 * Identifier-conflict behaviour, as the integer codes of the server's
 * ImportContentHandler: 0 throw on collision, 1 new identifier on collision,
 * 2 always a new identifier.
 */
export type ImportUuidBehavior = 0 | 1 | 2;
/**
 * Path-conflict behaviour, as the integer codes of the server's
 * ImportContentHandler: 0 throw on conflict, 1 skip, 2 overwrite.
 */
export type ImportPathBehavior = 0 | 1 | 2;

export interface ImportArchiveOptions {
  /** Repository path of the uploaded CMS Archive (nt:file). */
  archivePath: string;
  /** Original file name of the uploaded archive (recorded on the job). */
  filename?: string;
  /** Destination the archive is imported under. */
  destinationPath: string;
  /** Identifier-conflict behaviour. Default 0 (throw on collision). */
  uuidBehavior?: ImportUuidBehavior;
  /** Path-conflict behaviour. Default 0 (throw on conflict). */
  pathBehavior?: ImportPathBehavior;
  /** Reinstate access control carried by the archive. Default false. */
  importAcl?: boolean;
  /**
   * Carry over each node's original `jcr:created`/`jcr:lastModified` from the
   * archive. Default true. When false the repository stamps the import time.
   * `jcr:createdBy`/`jcr:lastModifiedBy` are always the importing user regardless.
   */
  preserveTimestamps?: boolean;
  /** Validate and report only; make no changes. Default false. */
  dryRun?: boolean;
}

export interface JobProgressEvent {
  jobId: string;
  status: JobStatus;
  itemsTotal: number;
  itemsProcessed: number;
  /** Delete jobs only: number of items removed (nt:file and nt:folder only). */
  itemsDeleted?: number;
  /** Archive jobs only: number of files written into the ZIP. */
  itemsArchived?: number;
  /** Import jobs only: number of nodes created/updated. */
  itemsImported?: number;
  /** Import jobs only: per-file outcome counts (the four sum to itemsTotal). */
  itemsNew?: number;
  itemsOverwritten?: number;
  itemsSkipped?: number;
  itemsError?: number;
  /** Import jobs only: first errors (up to 20), each `path\tmessage`. */
  errorSamples?: string[];
  /**
   * Import dry-run verdict (present only on a dry run's terminal event): whether
   * the rehearsal hit a problem that would make the real import fail.
   */
  dryRunHasErrors?: boolean;
  /** Import dry run: number of nodes the archive would import (manifest count). */
  dryRunNodeCount?: number;
  /** Import dry run: number of binaries the archive carries (manifest count). */
  dryRunBinaryCount?: number;
  /** Import dry run: human-readable detail of the blocking problem, when `dryRunHasErrors`. */
  dryRunDetail?: string;
  currentPath?: string;
  errorMessage?: string;
  /** Set on the terminal event of jobs that produce a downloadable artifact (archive jobs). */
  downloadUrl?: string;
  /**
   * Coarse phase of a multi-step job, mapped by the UI to a localized progress
   * message. Workspace lifecycle jobs publish `creating`/`starting` (create)
   * and `stopping`/`deleting` (delete); absent on jobs with no sub-phases.
   */
  phase?: string;
  /** Workspace a lifecycle job acts upon; absent on other job types. */
  targetWorkspace?: string;
  /**
   * Set on completion by jobs whose result is a summary rather than an
   * artifact, as JSON text: the package jobs' result, the written CloudEntry
   * of a cloud upload job.
   */
  resultDetail?: string;
  timestamp: string;
}

/**
 * Emitted when any workspace's runtime state changes (started or stopped)
 * anywhere in the repository. Carries the affected workspace name; subscribers
 * re-read the workspace list — the live source of truth for which workspaces
 * are selectable — rather than trusting a state snapshot in the event.
 */
export interface WorkspaceChangeEvent {
  workspace: string;
  timestamp: string;
}

export type TaskEventType = 'CREATED' | 'ASSIGNED' | 'COMPLETED' | 'DELETED';

export interface TaskEvent {
  eventType: TaskEventType;
  task?: Task;
  timestamp: string;
}

export type ProcessEventType =
  | 'STARTED'
  | 'SUSPENDED'
  | 'ACTIVATED'
  | 'ENDED'
  | 'CANCELLED';

export interface ProcessEvent {
  eventType: ProcessEventType;
  processInstance?: ProcessInstance;
  timestamp: string;
}

export interface RouteStateEvent {
  routeId: string;
  previousState?: RouteState;
  currentState: RouteState;
  timestamp: string;
  error?: string;
}

// =============================================================================
// Multipart Upload
// =============================================================================

export interface MultipartUploadInfo {
  uploadId: string;
  /** The bytes held from offset 0 without a gap. */
  totalSize: number;
  /** The most bytes one append may carry. */
  chunkSize: number;
}

export interface AppendMultipartUploadChunkInput {
  uploadId: string;
  data: string; // Base64 encoded chunk
  /** Where the chunk goes; without it, after the last chunk. */
  offset?: number;
}

export interface CompleteMultipartUploadInput {
  uploadId: string;
  path: string;
  name: string;
  mimeType: string;
  overwrite?: boolean;
  /** The size of the whole, checked by the server. */
  totalSize?: number;
}

export interface AbortMultipartUploadInput {
  uploadId: string;
}

export interface InitiateMultipartUploadInput {
  // Reserved for future use
  _placeholder?: string;
}

// =============================================================================
// Preferences
// =============================================================================

/**
 * Preference values for a single category (e.g., "appearance").
 * Matches the GraphQL subscription type PreferenceUpdate defined on the server.
 *
 * Server-side: when /home/users/{userId}/preferences/{category}/jcr:content changes,
 * the CMS reads all non-jcr: string properties and publishes them as `data`.
 */
export interface PreferenceUpdate {
  /** Preference category (e.g., "appearance", "regional") */
  category: string;
  /** Preference values as a key-value map */
  data: Record<string, unknown>;
}

/**
 * SSE event payload for the preferenceChanged subscription.
 * GraphQL subscription: preferenceChanged(userId: "<userId>")
 */
export interface PreferenceChangeEvent extends PreferenceUpdate {
  timestamp: string;
  userId: string;
}

/**
 * SSE event payload for the avatarChanged subscription.
 * GraphQL subscription: avatarChanged(userId: "<userId>")
 */
export interface AvatarChangeEvent {
  userId: string;
  timestamp: string;
}

/**
 * SSE event payload for the wallpaperChanged subscription.
 * GraphQL subscription: wallpaperChanged(userId: "<userId>")
 */
export interface WallpaperChangeEvent {
  userId: string;
  action: 'added' | 'updated' | 'deleted';
  filename: string;
  timestamp: string;
}

// =============================================================================
// IdP — User, Role, Group Management
// =============================================================================

export interface IdpRole {
  roleId: string;
  name: string;
  displayName: string | null;
  description: string | null;
  depth: number;
  hasChildren: boolean;
  descendantCount: number;
  parent?: IdpRole | null;
  ancestors?: IdpRole[];
  created: string | null;
  lastModified: string | null;
}

export interface IdpRoleTreeNode {
  roleId: string;
  name: string;
  displayName: string | null;
  hasChildren: boolean;
  depth: number;
  children: IdpRoleTreeNode[];
}

export interface IdpGroup {
  groupId: string;
  name: string;
  displayName: string | null;
  description: string | null;
  depth: number;
  hasChildren: boolean;
  descendantCount: number;
  parent?: IdpGroup | null;
  ancestors?: IdpGroup[];
  created: string | null;
  lastModified: string | null;
}

export interface IdpGroupTreeNode {
  groupId: string;
  name: string;
  displayName: string | null;
  hasChildren: boolean;
  depth: number;
  memberCount: number;
  children: IdpGroupTreeNode[];
}

/** A user id that a user once held (see the `usedUserId` query). */
export interface IdpUsedUserId {
  username: string;
  firstCreated: string | null;
  lastCreated: string | null;
  lastDeleted: string | null;
}

/** A group id that a group once held (see the `usedGroupId` query). */
export interface IdpUsedGroupId {
  groupId: string;
  firstCreated: string | null;
  lastCreated: string | null;
  lastDeleted: string | null;
  /** When the group holding the id was last moved or renamed to another id. */
  lastRenamed: string | null;
}

/** A role id that a role once held (see the `usedRoleId` query). */
export interface IdpUsedRoleId {
  roleId: string;
  firstCreated: string | null;
  lastCreated: string | null;
  lastDeleted: string | null;
}

export interface IdpUser {
  username: string;
  sn: string | null;
  givenName: string | null;
  displayName: string | null;
  mail: string | null;
  /** When the address was confirmed by a code sent to it; null when never, or changed since. Only a confirmed address receives sign-in codes. */
  mailVerifiedAt: string | null;
  /** An address an administrator entered that waits for the user to confirm it in Preferences; mail is unchanged until then. */
  pendingMail: string | null;
  enabled: boolean;
  /**
   * Whether this is a service account: a non-interactive identity used by
   * integrations (via runAs). Service accounts have no password and can never
   * sign in. Defaults to false.
   */
  isService: boolean;
  roles: IdpRole[];
  memberOf: IdpGroup[];
  effectiveGroups: IdpGroup[];
  hasAvatar: boolean;
  avatarUrl: string | null;
  created: string | null;
  lastModified: string | null;
  lastLogin: string | null;
}

export interface IdpUserEdge {
  cursor: string;
  node: IdpUser;
}

export interface IdpUserConnection {
  edges: IdpUserEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface IdpRoleEdge {
  cursor: string;
  node: IdpRole;
}

export interface IdpRoleConnection {
  edges: IdpRoleEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface IdpGroupEdge {
  cursor: string;
  node: IdpGroup;
}

export interface IdpGroupConnection {
  edges: IdpGroupEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface IdpMutationError {
  field: string | null;
  message: string;
  code: IdpErrorCode;
}

export type IdpErrorCode =
  | 'NOT_FOUND'
  | 'ALREADY_EXISTS'
  | 'INVALID_INPUT'
  | 'PERMISSION_DENIED'
  | 'PASSWORD_TOO_WEAK'
  | 'INVALID_CREDENTIALS'
  | 'PASSWORD_UNCHANGED'
  | 'HAS_CHILDREN'
  | 'HAS_MEMBERS'
  | 'CIRCULAR_REFERENCE'
  | 'INTERNAL_ERROR'
  | 'INVALID_CODE'
  | 'NOT_ENROLLED'
  | 'INVALID_STATE'
  | 'INVALID_CREDENTIAL'
  | 'NOT_AVAILABLE';

export type UserOrderField = 'USERNAME' | 'DISPLAY_NAME' | 'MAIL' | 'CREATED' | 'LAST_LOGIN';
export type RoleOrderField = 'ROLE_ID' | 'DISPLAY_NAME' | 'CREATED';
export type GroupOrderField = 'GROUP_ID' | 'DISPLAY_NAME' | 'CREATED';

// --- User mutation inputs & payloads ---

export interface CreateUserInput {
  username: string;
  /** Required for interactive users; omitted for service accounts (service: true). */
  password?: string;
  sn?: string;
  givenName?: string;
  displayName?: string;
  /** Waits as pendingMail until the user confirms it, while the server can send mail. */
  mail?: string;
  /** Save the address at once and mark it confirmed on the administrator's word. */
  mailVerified?: boolean;
  enabled?: boolean;
  /**
   * Create a service account: a non-interactive identity used by integrations
   * (via runAs). When true, no password is required. Defaults to false.
   */
  service?: boolean;
  roles?: string[];
  memberOf?: string[];
}

export interface CreateUserPayload {
  user: IdpUser | null;
  errors: IdpMutationError[] | null;
}

export interface UpdateUserInput {
  username: string;
  sn?: string;
  givenName?: string;
  displayName?: string;
  /**
   * The address wanted on the account. While the server can send mail, a
   * different address waits as pendingMail until the user confirms it;
   * the current address withdraws a pending one; '' clears the address.
   */
  mail?: string;
  /** Save the address at once and mark it confirmed on the administrator's word. */
  mailVerified?: boolean;
  enabled?: boolean;
}

export interface UpdateUserPayload {
  user: IdpUser | null;
  errors: IdpMutationError[] | null;
}

export interface DeleteUserInput {
  username: string;
}

export interface DeleteUserPayload {
  username: string;
  errors: IdpMutationError[] | null;
}

export interface ChangePasswordInput {
  username: string;
  currentPassword?: string;
  newPassword: string;
}

export interface ChangePasswordPayload {
  user: Pick<IdpUser, 'username' | 'displayName'> | null;
  errors: IdpMutationError[] | null;
}

export interface ResetPasswordInput {
  username: string;
  newPassword: string;
}

export interface ResetPasswordPayload {
  user: Pick<IdpUser, 'username' | 'displayName'> | null;
  errors: IdpMutationError[] | null;
}

// --- Role assignment inputs & payloads ---

export interface AssignRolesInput {
  username: string;
  roles: string[];
}

export interface AssignRolesPayload {
  user: IdpUser | null;
  errors: IdpMutationError[] | null;
}

export interface RevokeRolesInput {
  username: string;
  roles: string[];
}

export interface RevokeRolesPayload {
  user: IdpUser | null;
  errors: IdpMutationError[] | null;
}

// --- Role mutation inputs & payloads ---

export interface CreateRoleInput {
  name: string;
  parentRoleId?: string;
  displayName?: string;
  description?: string;
}

export interface CreateRolePayload {
  role: IdpRole | null;
  errors: IdpMutationError[] | null;
}

export interface UpdateRoleInput {
  roleId: string;
  displayName?: string;
  description?: string;
}

export interface UpdateRolePayload {
  role: IdpRole | null;
  errors: IdpMutationError[] | null;
}

export interface DeleteRoleInput {
  roleId: string;
  removeFromUsers?: boolean;
  recursive?: boolean;
}

export interface DeleteRolePayload {
  roleId: string;
  errors: IdpMutationError[] | null;
}

// --- Group mutation inputs & payloads ---

export interface CreateGroupInput {
  parentGroupId?: string;
  name: string;
  displayName?: string;
  description?: string;
}

export interface CreateGroupPayload {
  group: IdpGroup | null;
  errors: IdpMutationError[] | null;
}

export interface UpdateGroupInput {
  groupId: string;
  displayName?: string;
  description?: string;
}

export interface UpdateGroupPayload {
  group: IdpGroup | null;
  errors: IdpMutationError[] | null;
}

export interface DeleteGroupInput {
  groupId: string;
  recursive?: boolean;
}

export interface DeleteGroupPayload {
  groupId: string;
  errors: IdpMutationError[] | null;
}

export interface MoveGroupInput {
  groupId: string;
  newParentGroupId?: string;
  newName?: string;
}

export interface MoveGroupPayload {
  group: IdpGroup | null;
  previousGroupId: string | null;
  errors: IdpMutationError[] | null;
}

export interface AddGroupMembersInput {
  groupId: string;
  usernames: string[];
}

export interface AddGroupMembersPayload {
  group: IdpGroup | null;
  errors: IdpMutationError[] | null;
}

export interface RemoveGroupMembersInput {
  groupId: string;
  usernames: string[];
}

export interface RemoveGroupMembersPayload {
  group: IdpGroup | null;
  errors: IdpMutationError[] | null;
}

// --- Preference mutation inputs & payloads ---

export interface UpdatePreferencesInput {
  username: string;
  category: string;
  data: Record<string, unknown>;
}

export interface UpdatePreferencesPayload {
  category: string | null;
  data: Record<string, unknown> | null;
  errors: IdpMutationError[] | null;
}

// =============================================================================
// EIP Stats / History (EIP Console)
// =============================================================================

/**
 * Bucket interval returned by `routeStats`. The server auto-resolves the
 * interval from the requested time range when none is supplied:
 *
 *   range  → interval
 *   1h    → 5min
 *   24h   → 1h
 *   7d    → 1d
 *   30d   → 1d
 */
export type StatInterval = '5min' | '1h' | '1d';

/**
 * Status filter for `routeStats` / `historyExchanges`.
 *
 * `all` and the empty string both mean "no filter".
 */
export type StatusFilter = 'all' | 'completed' | 'failed';

/**
 * One bucket of the three-band exchange-count time series.
 *
 *   under1s — elapsed < 1000ms
 *   under5s — 1000ms ≤ elapsed < 5000ms
 *   over5s  — elapsed ≥ 5000ms
 */
export interface StatPoint {
  bucket: string;
  /**
   * Per-band exchange counts, aligned with RouteStats.boundaries:
   * bands[0] = elapsed < boundaries[0]; bands[i] = [boundaries[i-1],
   * boundaries[i]); bands[last] = elapsed >= boundaries[last].
   */
  bands: number[];
}

export interface RouteStats {
  /**
   * Anchor instant the window is right-aligned to (anchor mode). The right-edge
   * bucket is the fixed wall-clock bucket that contains this instant.
   */
  anchor?: string;
  from: string;
  to: string;
  interval: StatInterval;
  /** Ascending elapsed-band boundaries in ms (N boundaries => N+1 bands). */
  boundaries: number[];
  points: StatPoint[];
}

export interface HistoryExchangeSummary {
  /**
   * JCR node path — the stable, globally-unique identity of a history record.
   * A single exchange that completes in multiple routes yields one record per
   * route (same exchangeId AND createdAt), so use this, not exchangeId, to key
   * list rows and to open the inspector.
   */
  path: string;
  exchangeId: string;
  routeId: string | null;
  status: string | null;
  elapsed: number | null;
  createdAt: string | null;
  businessKey: string | null;
}

export interface HistoryExchangeEdge {
  node: HistoryExchangeSummary;
  cursor: string;
}

export interface HistoryExchangeConnection {
  edges: HistoryExchangeEdge[];
  pageInfo: PageInfo;
  totalCount: number;
}

export interface HistoryStep {
  /** DSL-assigned step id (preferred for labels). */
  id: string | null;
  /** Endpoint URI; only set for to/toD/from steps. */
  endpointUri: string | null;
  timeTaken: number | null;
  offsetFromStart: number | null;
  order: number | null;
}

export interface HistoryExchange {
  /** JCR node path — stable unique identity (see HistoryExchangeSummary). */
  path: string;
  exchangeId: string;
  routeId: string | null;
  status: string | null;
  elapsed: number | null;
  createdAt: string | null;
  completedAt: string | null;
  exceptionType: string | null;
  exceptionMessage: string | null;
  businessKey: string | null;
  bodyType: string | null;
  bodySize: number | null;
  headers: Record<string, unknown> | null;
  steps: HistoryStep[];
}

// ============================================================================
// Account security (second factors) — security-schema.graphqls
// ============================================================================

/** A registered passkey (WebAuthn credential); `id` is opaque. */
export interface Passkey {
  id: string;
  displayName: string;
  created: string | null;
  lastUsed: string | null;
  transports: string[];
  backedUp: boolean;
}

/** A user's enrolled second factors. */
export interface UserSecurity {
  username: string;
  totpEnabled: boolean;
  backupCodesRemaining: number;
  passkeysAvailable: boolean;
  passkeys: Passkey[];
}

/** The state of one sign-in method on this server. */
export type SignInMethodState = 'AVAILABLE' | 'DISABLED' | 'UNAVAILABLE';

/** Which ways of signing in the server offers right now. */
export interface SignInPolicy {
  password: SignInMethodState;
  emailCode: SignInMethodState;
  passkey: SignInMethodState;
  /** Whether a changed email address is confirmed by a code before it is saved. */
  mailVerification: boolean;
}

export interface BeginMailChangeInput {
  mail: string;
  /** ja or en for the message; English when omitted. */
  lang?: string;
}

export interface ConfirmMailChangeInput {
  code: string;
}

export interface MailChangePayload {
  /** True when a code was sent and confirmMailChange has to follow. */
  verificationRequired: boolean;
  /** Whether this call sent a message (false within the resend interval). */
  sent: boolean;
  expiresInSeconds: number | null;
  resendAfterSeconds: number | null;
  user: IdpUser | null;
  errors: IdpMutationError[] | null;
}

export interface BeginTotpEnrollmentInput {
  username: string;
  currentPassword: string;
}

export interface TotpEnrollmentPayload {
  secret: string | null;
  otpauthUri: string | null;
  issuer: string | null;
  accountName: string | null;
  errors: IdpMutationError[] | null;
}

export interface ConfirmTotpEnrollmentInput {
  username: string;
  code: string;
}

export interface BackupCodesPayload {
  backupCodes: string[] | null;
  security: UserSecurity | null;
  errors: IdpMutationError[] | null;
}

export interface DisableTotpInput {
  username: string;
  currentPassword?: string;
}

export interface RegenerateBackupCodesInput {
  username: string;
  currentPassword: string;
}

export interface UserSecurityPayload {
  security: UserSecurity | null;
  errors: IdpMutationError[] | null;
}

export interface BeginPasskeyRegistrationInput {
  username: string;
  currentPassword: string;
}

export interface PasskeyRegistrationPayload {
  /** PublicKeyCredentialCreationOptions with base64url-encoded binary members. */
  options: Record<string, unknown> | null;
  errors: IdpMutationError[] | null;
}

export interface FinishPasskeyRegistrationInput {
  username: string;
  /** The PublicKeyCredential as JSON with base64url-encoded binary members. */
  credential: Record<string, unknown>;
  displayName?: string;
}

export interface PasskeyPayload {
  passkey: Passkey | null;
  security: UserSecurity | null;
  errors: IdpMutationError[] | null;
}

export interface RenamePasskeyInput {
  username: string;
  id: string;
  displayName: string;
}

export interface DeletePasskeyInput {
  username: string;
  id: string;
  currentPassword?: string;
}

// ============================================================================
// MCP connection — mcp-schema.graphqls
// ============================================================================

/** A client the user authorized. */
export interface McpClient {
  /** The name the client registered under; the client's own claim. */
  name: string;
  /** Where the authorization was delivered: the origin of the client's redirect URI. */
  redirectTarget: string;
  authorizedAt: string;
}

/** The signed-in user's MCP connection to a workspace. */
export interface McpConnection {
  /** False when the MCP server is disabled on this server. */
  available: boolean;
  enabled: boolean;
  /** Whether the user lets clients change content. */
  write: boolean;
  /** False when this server keeps every connection read-only. */
  writeAllowed: boolean;
  enabledAt: string | null;
  /** The configured label of this server, or null to go by the host name. */
  serverName: string | null;
  /** Path of the workspace's MCP endpoint, e.g. /bin/mcp.cgi/web. */
  endpointPath: string;
  clients: McpClient[];
}

export interface SetMcpConnectionInput {
  enabled: boolean;
  write?: boolean;
}

// =============================================================================
// Linked accounts (Google / Microsoft)
// =============================================================================

/** A provider an administrator configured in /etc/oauth/clients.yml. */
export interface LinkedAccountProvider {
  /** google or microsoft. */
  id: string;
  name: string;
}

/** An account the user linked; at most one per provider. Never carries tokens. */
export interface LinkedAccount {
  provider: string;
  /** The provider's stable identifier of the account. */
  subject: string;
  /** The account's email as the provider reported it when linked; a label. */
  email: string | null;
  displayName: string | null;
  /** The permission bundles granted so far: mail, files, contacts, calendar. */
  bundles: string[];
  linkedAt: string;
  lastUsed: string | null;
  /** The provider stopped accepting the grant; the account has to be linked again. */
  needsReauth: boolean;
  /** Granted bundles whose scopes grew since: they have to be allowed again before an app can use them. */
  bundlesNeedingGrant: string[];
}

export interface LinkedAccounts {
  providers: LinkedAccountProvider[];
  accounts: LinkedAccount[];
  /** Every bundle, in display order. */
  bundles: string[];
  /** Path of the page that starts a link or a grant. */
  authorizePath: string;
  configurationError: string | null;
}

/** What the grant page posts on the `webtop-connections` BroadcastChannel when it is done. */
export interface ConnectionEvent {
  type: 'connection';
  ok: boolean;
  provider: string | null;
  bundle: string | null;
  error?: string;
}

// ---- Cloud files (the files bundle of a linked account) ----------------------

/** The drive id of the user's own drive (My Drive, OneDrive). */
export const CLOUD_MY_DRIVE = 'me';

/** A file or folder of a drive the user reaches through a linked account. */
export interface CloudEntry {
  /** google or microsoft. */
  provider: string;
  /** The drive the entry is in: "me", or a shared drive / library id. */
  driveId: string;
  /** The provider's id of the file; what every other operation takes. */
  id: string;
  name: string;
  /** The content type; a Google native document has an application/vnd.google-apps.* type, a folder has none. */
  mimeType: string | null;
  /** Bytes; null for a folder and for a Google native document. */
  size: number | null;
  folder: boolean;
  /** Where the file opens in the provider's own editor or viewer: what to hand to someone else. */
  webUrl: string | null;
  modified: string | null;
  created: string | null;
  /** For a Google native document, its kind: document, spreadsheet, presentation, ... */
  nativeType: string | null;
  /** The folder the entry is in; null at the root, or when the provider does not say. */
  parentId: string | null;
  /** Changes whenever the content does; what a PUT to contentUrl is conditioned on (If-Match). */
  etag: string | null;
  owner: string | null;
  shared: boolean;
  /** Whether `contentUrl?thumbnail=` answers. */
  hasThumbnail: boolean;
  /** A display path within the drive, when the provider gives one (Microsoft). */
  path: string | null;
  /** The same-origin URL of the bytes: /bin/cloud.cgi/<provider>/<driveId>/<id>/<name>. */
  contentUrl: string;
}

export type CloudDriveKind = 'MINE' | 'SHARED';

/** A drive the user can open: their own ("me"), or a shared drive / library. */
export interface CloudDrive {
  provider: string;
  id: string;
  name: string;
  kind: CloudDriveKind;
  webUrl: string | null;
}

/** One page of entries. */
export interface CloudEntries {
  entries: CloudEntry[];
  /** Pass as `after` for the next page; null on the last. */
  nextCursor: string | null;
}

/** Where a folder sits: its drive, the folder itself (null for the root) and the folders above it. */
export interface CloudFolder {
  drive: CloudDrive;
  entry: CloudEntry | null;
  ancestors: CloudEntry[];
}

export type CloudSearchScope = 'FOLDER' | 'DRIVE';
export type CloudFacet = 'KIND' | 'MODIFIED' | 'OWNER';
export type CloudKind = 'IMAGE' | 'VIDEO' | 'AUDIO' | 'DOCUMENT' | 'FOLDER';
export type CloudOrder = 'NAME' | 'MODIFIED_DESC';

/** A provider an administrator configured, and what it can do for the user. */
export interface CloudStorage {
  provider: string;
  name: string;
  /** Whether the user's linked account has the files bundle with every scope it takes today. */
  granted: boolean;
  searchScope: CloudSearchScope;
  facets: CloudFacet[];
  canPreview: boolean;
}

/** What a search asks for; every condition is optional. */
export interface CloudQuery {
  text?: string | null;
  kinds?: CloudKind[] | null;
  modifiedAfter?: string | null;
  modifiedBefore?: string | null;
  ownedByMe?: boolean | null;
}

/** A file or folder written into the workspace from a cloud entry. */
export interface CloudImport {
  path: string;
  name: string;
  /** Null for a folder. */
  mimeType: string | null;
  /** Null for a folder. */
  size: number | null;
  entry: CloudEntry;
}

export type CloudConflict = 'FAIL' | 'REPLACE' | 'RENAME';

/** The type of a reference to a cloud file kept in the workspace. */
export const CLOUD_LINK_MIME_TYPE = 'application/vnd.mintjams.webtop.cloud-link+json';

/** What a cloud-link file holds. */
export interface CloudLink {
  provider: string;
  /** Absent in links written before drives were told apart: the user's own drive then. */
  driveId?: string | null;
  id: string;
  name: string;
  mimeType: string | null;
  folder: boolean;
  webUrl: string | null;
}
