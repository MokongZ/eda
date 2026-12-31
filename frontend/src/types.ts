export type Role = 'OBSERVER' | 'INGESTOR' | 'OPERATOR' | 'SOURCE_ADMIN' | 'MAINTAINER';

export type AccessMode = 'PULL' | 'PUSH' | 'DROP' | 'BATCH' | 'STREAM' | 'FILE';

export type RecoveryAction = 'RESUME' | 'RECONCILE' | 'CANCEL' | 'ABORT';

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
