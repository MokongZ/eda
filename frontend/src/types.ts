export type Role = 'OBSERVER' | 'INGESTOR' | 'OPERATOR' | 'SOURCE_ADMIN' | 'MAINTAINER';

export type AccessMode = 'API' | 'BATCH' | 'DROP' | 'CUSTOM' | 'PULL' | 'PUSH' | 'STREAM' | 'FILE';

export type RecoveryAction = 'RESUME' | 'RECONCILE' | 'CANCEL' | 'ABORT';

export type ScalarType = 'STRING' | 'INTEGER' | 'DECIMAL' | 'BOOLEAN';

export interface Route {
  engine: string;
  source: string;
  scope: string;
  mode: AccessMode;
  target: string;
}

export interface RouteChoice {
  engine: string;
  source: string;
  scope: string;
  mode: AccessMode;
  target: string;
}

export interface Revision {
  version: number;
  title: string;
  description: string;
  binding: string;
  action: 'DRAFT' | 'PUBLISHED' | 'DISABLED';
  actor: string;
  createdAt: string;
}

export interface Pipeline {
  id: string;
  route: Route;
  active?: number | null;
  latest: Revision;
}

export interface Workspace {
  roles: Role[];
  routes: RouteChoice[];
  pipelines: Pipeline[];
}

export interface PipelineDraft {
  route: Route;
  title: string;
  description: string;
  expected: number;
}

export interface LaunchRequest {
  requestId: string;
  version: number;
}

export interface ExecutionResult {
  nativeId?: string | null;
  sequence?: number | null;
  state: string;
}

export interface PipelineRun {
  id: string;
  version: number;
  actor: string;
  createdAt: string;
  result: ExecutionResult;
}

export interface RetentionLimits {
  recentPlans: number;
  maxRequests: number;
  maxPlans: number;
  maxProjections: number;
  maxBytes: number;
  archiveRows: number;
  archiveBytes: number;
}

export interface CapacityUsage {
  requests: number;
  plans: number;
  projections: number;
  bytes: number;
  archivedRows: number;
  archivedBytes: number;
  limits: RetentionLimits;
  warning: boolean;
}

export interface PlatformV2RunView {
  runId: string;
  sequence: number;
  state: string;
  terminalKind?: string | null;
  receiptId?: string | null;
}

export interface LineageView {
  evidenceState: string;
  qualityState: string;
  laneId: string;
  runId: string;
  sequence: number;
  sourceRegistrationVersion: string;
  sourceOrdinal: number;
  sourceRevision: string;
  sourceProjectionDigest: string;
  targetRegistrationVersion: string;
  mappingVersion: string;
  manifestDigest: string;
  priorTargetProjectionDigest?: string | null;
  nextTargetProjectionDigest: string;
  batches: number;
  events: number;
  terminalKind?: string | null;
  receiptId?: string | null;
  committedSuccessSequence?: number | null;
  committedProjectionDigest?: string | null;
}

/* Stage 2 MVP Studio & Data Service Types */

export type DataSourceKind = 'POSTGRES_JDBC' | 'REST_JSON';

export interface PostgresSourceConfig {
  host: string;
  port: number;
  database: string;
  schema: string;
  table: string;
  primaryKeyColumns: string[];
  username: string;
  credentialRef: string;
}

export interface RestSourceConfig {
  scheme: 'http' | 'https';
  host: string;
  port: number;
  path: string;
  itemsPointer: string;
  idFields: string[];
  authMode: 'NONE' | 'BEARER';
  credentialRef?: string | null;
}

export interface DataSourceDraft {
  id: string;
  scopeKey: string;
  kind: DataSourceKind;
  title: string;
  description: string;
  resourceType: string;
  postgres?: PostgresSourceConfig | null;
  rest?: RestSourceConfig | null;
  expected: number;
}

export interface DataSourceView {
  id: string;
  scopeKey: string;
  kind: DataSourceKind;
  title: string;
  description: string;
  resourceType: string;
  postgres?: PostgresSourceConfig | null;
  rest?: RestSourceConfig | null;
  revision: number;
  activeRevision?: number | null;
  registrationVersion?: string | null;
  action: 'DRAFT' | 'PUBLISHED' | 'DISABLED';
  updatedBy: string;
  updatedAt: string;
}

export interface DataSourceCatalog {
  allowedEndpoints: string[];
  credentialRefs: string[];
  datasources: DataSourceView[];
}

export interface ConnectionTestReport {
  ok: boolean;
  kind: DataSourceKind;
  endpointOrContainer: string;
  observedRows: number;
  fields: string[];
}

export interface DiscoveredField {
  name: string;
  present: number;
  missing: number;
  explicitNull: number;
  observedTypes: string[];
}

export interface DiscoveredShape {
  shape: {
    subject: string;
    container: string;
    resourceType: string;
  };
  records: number;
  fields: DiscoveredField[];
}

export interface DiscoveryReport {
  sourceId: string;
  scopeKey: string;
  registrationVersion: string;
  ordinal: number;
  revision: string;
  projectionDigest: string;
  shapes: DiscoveredShape[];
}

export interface ModelFieldDef {
  name: string;
  type: ScalarType;
  required: boolean;
  nullable: boolean;
}

export interface BusinessModelDraft {
  id: string;
  title: string;
  description: string;
  resourceType: string;
  fields: ModelFieldDef[];
  expected: number;
}

export interface BusinessModelView {
  id: string;
  title: string;
  description: string;
  containerKey: string;
  resourceType: string;
  fields: ModelFieldDef[];
  revision: number;
  activeRevision?: number | null;
  modelDigest?: string | null;
  action: 'DRAFT' | 'PUBLISHED' | 'DISABLED';
  updatedBy: string;
  updatedAt: string;
}

export type MappingOp =
  | 'COPY'
  | 'TRIM_ASCII'
  | 'STRING_TO_INTEGER'
  | 'STRING_TO_DECIMAL'
  | 'STRING_TO_BOOLEAN'
  | 'INTEGER_TO_DECIMAL'
  | 'DECIMAL_TO_INTEGER'
  | 'INTEGER_TO_STRING'
  | 'DECIMAL_TO_STRING'
  | 'BOOLEAN_TO_STRING'
  | 'DICTIONARY'
  | 'CONSTANT';

export type AbsentPolicy = 'ERROR' | 'OMIT' | 'NULL' | 'DEFAULT';

export interface SourceFieldHint {
  name: string;
  type: string;
  required: boolean;
  nullable: boolean;
}

export interface VisualMappingRule {
  targetField: string;
  sourceField?: string | null;
  operation: MappingOp;
  onMissing: AbsentPolicy;
  onNull: AbsentPolicy;
  defaultValue?: string | null;
  constantValue?: string | null;
  dictionary?: Record<string, string>;
}

export interface MappingPreviewReport {
  datasourceId: string;
  modelId: string;
  sourceRows: number;
  mappedRows: number;
  sourceProjectionDigest: string;
  mappingDigest: string;
  targetProjectionDigest: string;
  sampleRows: Array<{ recordId: string; fields: Record<string, unknown> }>;
}

export interface BindingView {
  id: string;
  datasourceId: string;
  scopeKey: string;
  accessMode: AccessMode;
  targetId: string;
  modelId: string;
  sourceVersion: string;
  modelDigest: string;
  mappingDigest: string;
  bindingDigest: string;
  revision: number;
  sourceFields: SourceFieldHint[];
  rules: VisualMappingRule[];
  updatedBy: string;
  updatedAt: string;
}

export interface AssembleResult {
  binding: BindingView;
  pipeline: Pipeline;
}

export type Cardinality = 'ONE_TO_ONE' | 'ONE_TO_MANY' | 'MANY_TO_ONE';
export type PolicyMode = 'ALLOW_UNMATCHED' | 'QUARANTINE';

export interface AssociationFieldPair {
  leftField: string;
  rightField: string;
}

export interface AssociationDraft {
  id: string;
  title: string;
  description: string;
  leftBindingId: string;
  rightBindingId: string;
  fieldPairs: AssociationFieldPair[];
  cardinality: Cardinality;
  missingPolicy: PolicyMode;
  unmatchedPolicy: PolicyMode;
}

export interface AssociationSnapshotSummary {
  ruleVersion: string;
  vectorDigest: string;
  leftSequence: number;
  rightSequence: number;
  leftDigest: string;
  rightDigest: string;
  status: string;
  reason?: string | null;
  matchedCount: number;
  unmatchedLeft: number;
  unmatchedRight: number;
  evaluatedAt: string;
}

export interface AssociationRuleView {
  id: string;
  title: string;
  description: string;
  leftBindingId: string;
  leftDatasourceId: string;
  leftScopeKey: string;
  leftModelId: string;
  rightBindingId: string;
  rightDatasourceId: string;
  rightScopeKey: string;
  rightModelId: string;
  fieldPairs: AssociationFieldPair[];
  cardinality: Cardinality;
  missingPolicy: PolicyMode;
  unmatchedPolicy: PolicyMode;
  ruleVersion: string;
  revision: number;
  active: boolean;
  updatedBy: string;
  updatedAt: string;
  latestSnapshot?: AssociationSnapshotSummary | null;
}

export interface ScheduleView {
  pipelineId: string;
  enabled: boolean;
  anchorEpoch: number;
  intervalSeconds: number;
  maxLatenessSeconds: number;
  serviceActor: string;
  lastOccurrenceEpoch?: number | null;
  lastRunId?: string | null;
  lastStatus?: string | null;
  updatedBy: string;
  updatedAt: string;
}

export interface ScheduleEnvelope {
  configured: boolean;
  schedule?: ScheduleView;
}

export interface TypedCell {
  type: string;
  value: unknown;
}

export interface ModelCatalogEntry {
  modelId: string;
  title: string;
  resourceType: string;
  fields: ModelFieldDef[];
  authorizedRecordCount: number;
}

export interface CanonicalRecordSummary {
  modelId: string;
  sourceId: string;
  scopeKey: string;
  recordId: string;
  fields: Record<string, TypedCell>;
  sequenceNo: number;
  updatedAt: string;
  linkedCount: number;
}

export interface LinkedRecordView {
  ruleId: string;
  ruleTitle: string;
  direction: 'OUTBOUND' | 'INBOUND';
  linkedModelId: string;
  linkedSourceId: string;
  linkedScopeKey: string;
  linkedRecordId: string;
  fields: Record<string, TypedCell>;
  evaluatedAt: string;
}

export interface CanonicalRecordDetail {
  modelId: string;
  modelTitle: string;
  sourceId: string;
  scopeKey: string;
  containerKey: string;
  resourceType: string;
  recordId: string;
  fields: Record<string, TypedCell>;
  sourceVersion: string;
  mappingDigest: string;
  sequenceNo: number;
  updatedAt: string;
  associations: LinkedRecordView[];
}

export class ApiError extends Error {
  readonly status: number;
  readonly code?: string;

  constructor(status: number, message: string, code?: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
  }
}
