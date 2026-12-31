import {
  ApiError,
  type CapacityUsage,
  type LaunchRequest,
  type LineageView,
  type Pipeline,
  type PipelineDraft,
  type PipelineRun,
  type PlatformV2RunView,
  type RecoveryAction,
  type Revision,
  type Route,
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
}

function queryString(params: Record<string, string | number>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    sp.set(k, String(v));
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
  if (status === 404) return '未找到目标资源，或当前账号无权访问该路由范围。';
  if (status === 409) return '版本或底层路由绑定发生冲突（409），请刷新工作区后保存新草稿或使用原请求确认状态。';
  if (status === 400) return '请求参数校验未通过，请检查填写内容和授权范围。';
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
  };
}
