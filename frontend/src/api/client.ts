import {
  ApiError,
  type AssembleResult,
  type AssociationDraft,
  type AssociationRuleView,
  type BindingView,
  type BusinessModelDraft,
  type BusinessModelView,
  type CanonicalRecordDetail,
  type CanonicalRecordSummary,
  type CapacityUsage,
  type ConnectionTestReport,
  type DataSourceCatalog,
  type DataSourceDraft,
  type DataSourceView,
  type DiscoveryReport,
  type LaunchRequest,
  type LineageView,
  type MappingPreviewReport,
  type ModelCatalogEntry,
  type Pipeline,
  type PipelineDraft,
  type PipelineRun,
  type PlatformV2RunView,
  type RecoveryAction,
  type Revision,
  type Route,
  type ScheduleEnvelope,
  type ScheduleView,
  type SourceFieldHint,
  type VisualMappingRule,
  type Workspace,
} from '../types';

export interface SessionClient {
  setToken(token: string): void;
  clear(): void;
  hasToken(): boolean;
  getWorkspace(): Promise<Workspace>;
  createPipeline(draft: PipelineDraft): Promise<Pipeline>;
  updatePipeline(id: string, draft: PipelineDraft): Promise<Pipeline>;
  publishPipeline(id: string, expected: number): Promise<Pipeline>;
  disablePipeline(id: string, expected: number): Promise<Pipeline>;
  getHistory(id: string): Promise<Revision[]>;
  startRun(id: string, launch: LaunchRequest): Promise<PipelineRun>;
  recoverRun(id: string, requestId: string, action: RecoveryAction): Promise<PipelineRun>;
  getRuns(id: string): Promise<PipelineRun[]>;
  getCapacity(route: Route): Promise<CapacityUsage>;
  getPendingRequests(route: Route): Promise<PlatformV2RunView[]>;
  getLineage(route: Route, runId: string, sequence: number): Promise<LineageView>;

  /* Stage 2 MVP Studio & Data Service */
  listDataSources(): Promise<DataSourceCatalog>;
  createDataSource(draft: DataSourceDraft): Promise<DataSourceView>;
  updateDataSource(id: string, draft: DataSourceDraft): Promise<DataSourceView>;
  testAdhocDataSource(draft: DataSourceDraft): Promise<ConnectionTestReport>;
  testSavedDataSource(id: string): Promise<ConnectionTestReport>;
  publishDataSource(id: string, expected: number): Promise<DataSourceView>;
  disableDataSource(id: string, expected: number): Promise<DataSourceView>;
  discoverDataSource(id: string): Promise<DiscoveryReport>;

  listModels(): Promise<BusinessModelView[]>;
  createModel(draft: BusinessModelDraft): Promise<BusinessModelView>;
  updateModel(id: string, draft: BusinessModelDraft): Promise<BusinessModelView>;
  publishModel(id: string, expected: number): Promise<BusinessModelView>;
  disableModel(id: string, expected: number): Promise<BusinessModelView>;

  listMappings(): Promise<BindingView[]>;
  previewMapping(payload: {
    datasourceId: string;
    modelId: string;
    sourceFields: SourceFieldHint[];
    rules: VisualMappingRule[];
  }): Promise<MappingPreviewReport>;
  assembleMapping(payload: {
    datasourceId: string;
    modelId: string;
    sourceFields: SourceFieldHint[];
    rules: VisualMappingRule[];
    pipelineTitle: string;
    pipelineDescription: string;
    autoPublishPipeline: boolean;
  }): Promise<AssembleResult>;

  listAssociations(): Promise<AssociationRuleView[]>;
  saveAssociation(draft: AssociationDraft): Promise<AssociationRuleView>;
  evaluateAssociation(id: string): Promise<AssociationRuleView>;

  getSchedule(pipelineId: string): Promise<ScheduleEnvelope>;
  configureSchedule(
    pipelineId: string,
    payload: { enabled: boolean; intervalSeconds: number; maxLatenessSeconds: number },
  ): Promise<ScheduleView>;

  listDataModels(): Promise<ModelCatalogEntry[]>;
  queryRecords(
    modelId: string,
    q?: string,
    after?: string,
    limit?: number,
    afterSourceId?: string,
    afterScopeKey?: string,
  ): Promise<CanonicalRecordSummary[]>;
  getRecordDetail(
    modelId: string,
    recordId: string,
    sourceId?: string,
    scopeKey?: string,
  ): Promise<CanonicalRecordDetail>;
}

export function isAbortError(err: unknown): boolean {
  return (
    (err instanceof DOMException && err.name === 'AbortError') ||
    (typeof err === 'object' && err !== null && (err as { name?: string }).name === 'AbortError')
  );
}

function queryString(params: Record<string, string | number | undefined>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== '') {
      sp.set(k, String(v));
    }
  }
  return sp.toString();
}

function routeParams(route: Route): Record<string, string> {
  return {
    source: route.source,
    scope: route.scope,
    mode: route.mode,
    target: route.target,
  };
}

function friendlyMessage(status: number, serverCode?: string): string {
  if (status === 401) return '认证失败或令牌无效，请检查授权令牌后重试。';
  if (status === 403) return '当前账号缺少执行此操作所需的角色或传输安全条件。';
  if (status === 404) return '未找到目标资源，或当前账号无权访问该范围（若使用低代码工作台请确认已启用 eda.mvp.enabled=true）。';
  if (status === 409) return '版本或底层路由绑定发生冲突（409），请刷新工作区后保存新草稿或使用原请求确认状态。';
  if (status === 400) return '请求参数或连接校验未通过，请检查填写格式、白名单地址、凭据引用或类型转换规则。';
  if (status === 503) return '服务暂时繁忙，请稍后重试。';
  return `请求失败（HTTP ${status}${serverCode ? ` / ${serverCode}` : ''}），请核对状态后再操作。`;
}

export function createSessionClient(): SessionClient {
  let token = '';
  let controller = new AbortController();

  async function request<T>(path: string, method: string, body?: unknown): Promise<T> {
    if (!token) {
      throw new ApiError(401, '请先使用授权令牌连接会话。', 'AUTH_REQUIRED');
    }
    const signal = controller.signal;
    const headers: Record<string, string> = {
      Authorization: `Bearer ${token}`,
      Accept: 'application/json',
    };
    const init: RequestInit = {
      method,
      headers,
      signal,
      credentials: 'omit',
      redirect: 'error',
      cache: 'no-store',
    };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }

    const response = await fetch(path, init);
    if (signal.aborted) {
      throw new DOMException('Session aborted', 'AbortError');
    }

    if (!response.ok) {
      let code: string | undefined;
      try {
        const parsed = (await response.json()) as { code?: string };
        code = parsed.code;
      } catch {
        // Ignore non-JSON error body
      }
      throw new ApiError(response.status, friendlyMessage(response.status, code), code);
    }

    const data = (await response.json()) as T;
    if (signal.aborted) {
      throw new DOMException('Session aborted', 'AbortError');
    }
    return data;
  }

  return {
    setToken(next: string) {
      controller.abort();
      controller = new AbortController();
      token = next.trim();
    },
    clear() {
      token = '';
      controller.abort();
      controller = new AbortController();
    },
    hasToken() {
      return token.length > 0;
    },
    getWorkspace() {
      return request<Workspace>('/api/control', 'GET');
    },
    createPipeline(draft) {
      return request<Pipeline>('/api/control/pipelines', 'POST', draft);
    },
    updatePipeline(id, draft) {
      return request<Pipeline>(`/api/control/pipelines/${encodeURIComponent(id)}`, 'PUT', draft);
    },
    publishPipeline(id, expected) {
      return request<Pipeline>(
        `/api/control/pipelines/${encodeURIComponent(id)}/publish?${queryString({ expected })}`,
        'POST',
      );
    },
    disablePipeline(id, expected) {
      return request<Pipeline>(
        `/api/control/pipelines/${encodeURIComponent(id)}/disable?${queryString({ expected })}`,
        'POST',
      );
    },
    getHistory(id) {
      return request<Revision[]>(`/api/control/pipelines/${encodeURIComponent(id)}/history`, 'GET');
    },
    startRun(id, launch) {
      return request<PipelineRun>(`/api/control/pipelines/${encodeURIComponent(id)}/runs`, 'POST', launch);
    },
    recoverRun(id, requestId, action) {
      return request<PipelineRun>(
        `/api/control/pipelines/${encodeURIComponent(id)}/runs/${encodeURIComponent(requestId)}/recover?${queryString({ action })}`,
        'POST',
      );
    },
    getRuns(id) {
      return request<PipelineRun[]>(`/api/control/pipelines/${encodeURIComponent(id)}/runs`, 'GET');
    },
    getCapacity(route) {
      return request<CapacityUsage>(
        `/api/platform/v2/capacity?${queryString(routeParams(route))}`,
        'GET',
      );
    },
    getPendingRequests(route) {
      return request<PlatformV2RunView[]>(
        `/api/platform/v2/requests/pending?${queryString(routeParams(route))}`,
        'GET',
      );
    },
    getLineage(route, runId, sequence) {
      return request<LineageView>(
        `/api/platform/v2/requests/${encodeURIComponent(runId)}/lineage?${queryString({
          ...routeParams(route),
          sequence,
        })}`,
        'GET',
      );
    },

    /* Stage 2 MVP */
    listDataSources() {
      return request<DataSourceCatalog>('/api/mvp/datasources', 'GET');
    },
    createDataSource(draft) {
      return request<DataSourceView>('/api/mvp/datasources', 'POST', draft);
    },
    updateDataSource(id, draft) {
      return request<DataSourceView>(`/api/mvp/datasources/${encodeURIComponent(id)}`, 'PUT', draft);
    },
    testAdhocDataSource(draft) {
      return request<ConnectionTestReport>('/api/mvp/datasources/test', 'POST', draft);
    },
    testSavedDataSource(id) {
      return request<ConnectionTestReport>(`/api/mvp/datasources/${encodeURIComponent(id)}/test`, 'POST');
    },
    publishDataSource(id, expected) {
      return request<DataSourceView>(
        `/api/mvp/datasources/${encodeURIComponent(id)}/publish?${queryString({ expected })}`,
        'POST',
      );
    },
    disableDataSource(id, expected) {
      return request<DataSourceView>(
        `/api/mvp/datasources/${encodeURIComponent(id)}/disable?${queryString({ expected })}`,
        'POST',
      );
    },
    discoverDataSource(id) {
      return request<DiscoveryReport>(`/api/mvp/datasources/${encodeURIComponent(id)}/discover`, 'POST');
    },

    listModels() {
      return request<BusinessModelView[]>('/api/mvp/models', 'GET');
    },
    createModel(draft) {
      return request<BusinessModelView>('/api/mvp/models', 'POST', draft);
    },
    updateModel(id, draft) {
      return request<BusinessModelView>(`/api/mvp/models/${encodeURIComponent(id)}`, 'PUT', draft);
    },
    publishModel(id, expected) {
      return request<BusinessModelView>(
        `/api/mvp/models/${encodeURIComponent(id)}/publish?${queryString({ expected })}`,
        'POST',
      );
    },
    disableModel(id, expected) {
      return request<BusinessModelView>(
        `/api/mvp/models/${encodeURIComponent(id)}/disable?${queryString({ expected })}`,
        'POST',
      );
    },

    listMappings() {
      return request<BindingView[]>('/api/mvp/mappings', 'GET');
    },
    previewMapping(payload) {
      return request<MappingPreviewReport>('/api/mvp/mappings/preview', 'POST', payload);
    },
    assembleMapping(payload) {
      return request<AssembleResult>('/api/mvp/mappings/assemble', 'POST', payload);
    },

    listAssociations() {
      return request<AssociationRuleView[]>('/api/mvp/associations', 'GET');
    },
    saveAssociation(draft) {
      return request<AssociationRuleView>('/api/mvp/associations', 'POST', draft);
    },
    evaluateAssociation(id) {
      return request<AssociationRuleView>(`/api/mvp/associations/${encodeURIComponent(id)}/evaluate`, 'POST');
    },

    getSchedule(pipelineId) {
      return request<ScheduleEnvelope>(`/api/mvp/schedules/${encodeURIComponent(pipelineId)}`, 'GET');
    },
    configureSchedule(pipelineId, payload) {
      return request<ScheduleView>(`/api/mvp/schedules/${encodeURIComponent(pipelineId)}`, 'PUT', payload);
    },

    listDataModels() {
      return request<ModelCatalogEntry[]>('/api/data/models', 'GET');
    },
    queryRecords(modelId, q, after, limit = 50, afterSourceId, afterScopeKey) {
      const qs = queryString({ q, after, afterSourceId, afterScopeKey, limit });
      return request<CanonicalRecordSummary[]>(
        `/api/data/models/${encodeURIComponent(modelId)}/records${qs ? `?${qs}` : ''}`,
        'GET',
      );
    },
    getRecordDetail(modelId, recordId, sourceId, scopeKey) {
      const qs = queryString({ recordId, sourceId, scopeKey });
      return request<CanonicalRecordDetail>(
        `/api/data/models/${encodeURIComponent(modelId)}/record?${qs}`,
        'GET',
      );
    },
  };
}
