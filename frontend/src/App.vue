<script setup lang="ts">
import { computed, ref } from 'vue';
import {
  ArrowRightLeft,
  Boxes,
  Cable,
  Compass,
  Database,
  ExternalLink,
  FolderSearch,
  Layers,
  Link2,
  LogOut,
  Plus,
  RefreshCw,
  Workflow,
} from 'lucide-vue-next';
import { createSessionClient } from './api/client';
import AssociationsView from './components/AssociationsView.vue';
import DataBrowserView from './components/DataBrowserView.vue';
import DataSourcesView from './components/DataSourcesView.vue';
import LoginPanel from './components/LoginPanel.vue';
import MappingsView from './components/MappingsView.vue';
import ModelsView from './components/ModelsView.vue';
import PipelineDetail from './components/PipelineDetail.vue';
import PipelineModal from './components/PipelineModal.vue';
import RoutesView from './components/RoutesView.vue';
import RoadmapView from './components/RoadmapView.vue';
import {
  ApiError,
  type CapacityUsage,
  type LineageView,
  type Pipeline,
  type PipelineDraft,
  type PipelineRun,
  type PlatformV2RunView,
  type RecoveryAction,
  type Revision,
  type ScheduleView,
  type Workspace,
} from './types';

const client = createSessionClient();

const authenticated = ref(false);
const authBusy = ref(false);
const authError = ref('');

type NavSection =
  | 'pipelines'
  | 'datasources'
  | 'models'
  | 'mappings'
  | 'associations'
  | 'browser'
  | 'routes'
  | 'roadmap';

const workspace = ref<Workspace | null>(null);
const navSection = ref<NavSection>('pipelines');
const searchQuery = ref('');
const selectedId = ref<string | null>(null);

const history = ref<Revision[]>([]);
const runs = ref<PipelineRun[]>([]);
const loadingWorkspace = ref(false);
const loadingDetail = ref(false);
const actionBusy = ref(false);

const banner = ref<{ kind: 'ok' | 'error'; text: string } | null>(null);
const pendingLaunchByPipeline = ref<Record<string, string>>({});

const capacity = ref<CapacityUsage | null>(null);
const pendingV2Runs = ref<PlatformV2RunView[] | null>(null);
const selectedLineage = ref<LineageView | null>(null);
const diagnosticsBusy = ref(false);
const diagnosticsError = ref('');

const currentSchedule = ref<ScheduleView | null>(null);
const scheduleBusy = ref(false);

const modalOpen = ref(false);
const editingPipeline = ref<Pipeline | null>(null);
const modalInitialChoice = ref<number>(0);
const modalError = ref('');

let sessionEpoch = 0;
let detailSeq = 0;

function isAbort(err: unknown): boolean {
  return err instanceof DOMException && err.name === 'AbortError';
}

function errorText(err: unknown): string {
  if (err instanceof ApiError) return err.message;
  if (err instanceof Error) return err.message;
  return '发生未知错误，请稍后重试。';
}

function generateUuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

const roles = computed(() => workspace.value?.roles ?? []);
const routes = computed(() => workspace.value?.routes ?? []);
const pipelines = computed(() => workspace.value?.pipelines ?? []);

const canCreate = computed(() => roles.value.includes('SOURCE_ADMIN'));
const hasV2Route = computed(() => routes.value.some((r) => r.engine === 'platform-v2'));

const filteredPipelines = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  if (!q) return pipelines.value;
  return pipelines.value.filter((p) => {
    const hay = `${p.latest.title} ${p.route.engine} ${p.route.source} ${p.route.scope} ${p.route.target}`.toLowerCase();
    return hay.includes(q);
  });
});

const selectedPipeline = computed<Pipeline | null>(() => {
  if (!selectedId.value) return null;
  return pipelines.value.find((p) => p.id === selectedId.value) ?? null;
});

const activePipelineCount = computed(() => pipelines.value.filter((p) => p.active != null).length);
const engineCount = computed(() => new Set(routes.value.map((r) => r.engine)).size);

function clearDiagnostics() {
  capacity.value = null;
  pendingV2Runs.value = null;
  selectedLineage.value = null;
  diagnosticsError.value = '';
  currentSchedule.value = null;
}

function resetState() {
  workspace.value = null;
  selectedId.value = null;
  history.value = [];
  runs.value = [];
  banner.value = null;
  pendingLaunchByPipeline.value = {};
  modalOpen.value = false;
  editingPipeline.value = null;
  modalError.value = '';
  loadingWorkspace.value = false;
  loadingDetail.value = false;
  actionBusy.value = false;
  diagnosticsBusy.value = false;
  clearDiagnostics();
}

async function handleLogin(token: string) {
  const epoch = ++sessionEpoch;
  authBusy.value = true;
  authError.value = '';
  resetState();
  client.setToken(token);
  try {
    const data = await client.getWorkspace();
    if (epoch !== sessionEpoch) return;
    workspace.value = data;
    authenticated.value = true;
    navSection.value = 'pipelines';
    if (data.pipelines.length > 0) {
      await selectPipeline(data.pipelines[0].id);
    }
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    client.clear();
    authenticated.value = false;
    authError.value = errorText(err);
  } finally {
    if (epoch === sessionEpoch) {
      authBusy.value = false;
    }
  }
}

function handleLogout() {
  sessionEpoch += 1;
  client.clear();
  authenticated.value = false;
  authBusy.value = false;
  authError.value = '';
  resetState();
}

async function refreshWorkspace(preferredId?: string) {
  const epoch = sessionEpoch;
  loadingWorkspace.value = true;
  banner.value = null;
  try {
    const data = await client.getWorkspace();
    if (epoch !== sessionEpoch) return;
    workspace.value = data;
    const targetId = preferredId ?? selectedId.value;
    if (targetId && data.pipelines.some((p) => p.id === targetId)) {
      await selectPipeline(targetId);
    } else if (data.pipelines.length > 0) {
      await selectPipeline(data.pipelines[0].id);
    } else {
      selectedId.value = null;
      history.value = [];
      runs.value = [];
      clearDiagnostics();
    }
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      loadingWorkspace.value = false;
    }
  }
}

async function selectPipeline(id: string) {
  const epoch = sessionEpoch;
  const seq = ++detailSeq;
  selectedId.value = id;
  clearDiagnostics();
  loadingDetail.value = true;
  try {
    const [hist, runList] = await Promise.all([client.getHistory(id), client.getRuns(id)]);
    if (epoch !== sessionEpoch || seq !== detailSeq) return;
    history.value = hist;
    runs.value = runList;
  } catch (err) {
    if (epoch !== sessionEpoch || seq !== detailSeq || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch && seq === detailSeq) {
      loadingDetail.value = false;
    }
  }
}

function openCreateModal(choiceIdx = 0) {
  editingPipeline.value = null;
  modalInitialChoice.value = choiceIdx;
  modalError.value = '';
  modalOpen.value = true;
}

function openEditModal(pipeline: Pipeline) {
  editingPipeline.value = pipeline;
  modalError.value = '';
  modalOpen.value = true;
}

async function handleSaveDraft(payload: { id: string | null; draft: PipelineDraft }) {
  const epoch = sessionEpoch;
  actionBusy.value = true;
  modalError.value = '';
  banner.value = null;
  try {
    const saved = payload.id
      ? await client.updatePipeline(payload.id, payload.draft)
      : await client.createPipeline(payload.draft);
    if (epoch !== sessionEpoch) return;
    modalOpen.value = false;
    navSection.value = 'pipelines';
    await refreshWorkspace(saved.id);
    if (epoch !== sessionEpoch) return;
    banner.value = {
      kind: 'ok',
      text: payload.id
        ? `已保存新草稿版本 v${saved.latest.version}（已发布版本不受影响）。`
        : `已创建管道「${saved.latest.title}」草稿 v${saved.latest.version}。`,
    };
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    modalError.value = errorText(err);
  } finally {
    if (epoch === sessionEpoch) {
      actionBusy.value = false;
    }
  }
}

async function handlePublish(pipeline: Pipeline) {
  const epoch = sessionEpoch;
  actionBusy.value = true;
  banner.value = null;
  try {
    const updated = await client.publishPipeline(pipeline.id, pipeline.latest.version);
    if (epoch !== sessionEpoch) return;
    clearPendingLaunch(pipeline.id);
    await refreshWorkspace(updated.id);
    if (epoch !== sessionEpoch) return;
    banner.value = { kind: 'ok', text: `已发布生效版本 v${updated.active}。` };
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      actionBusy.value = false;
    }
  }
}

async function handleDisable(pipeline: Pipeline) {
  const epoch = sessionEpoch;
  actionBusy.value = true;
  banner.value = null;
  try {
    const updated = await client.disablePipeline(pipeline.id, pipeline.latest.version);
    if (epoch !== sessionEpoch) return;
    clearPendingLaunch(pipeline.id);
    await refreshWorkspace(updated.id);
    if (epoch !== sessionEpoch) return;
    banner.value = { kind: 'ok', text: `管道「${updated.latest.title}」已停用（历史版本与运行记录已保留）。` };
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      actionBusy.value = false;
    }
  }
}

async function handleLaunch(payload: { pipeline: Pipeline; reusePending: boolean }) {
  const { pipeline, reusePending } = payload;
  if (pipeline.active == null) return;
  const epoch = sessionEpoch;
  const requestId =
    reusePending && pendingLaunchByPipeline.value[pipeline.id]
      ? pendingLaunchByPipeline.value[pipeline.id]
      : generateUuid();

  pendingLaunchByPipeline.value = { ...pendingLaunchByPipeline.value, [pipeline.id]: requestId };
  actionBusy.value = true;
  banner.value = null;
  try {
    const run = await client.startRun(pipeline.id, {
      requestId,
      version: pipeline.active,
    });
    if (epoch !== sessionEpoch) return;
    const nextPending = { ...pendingLaunchByPipeline.value };
    delete nextPending[pipeline.id];
    pendingLaunchByPipeline.value = nextPending;
    await selectPipeline(pipeline.id);
    if (epoch !== sessionEpoch) return;
    banner.value = {
      kind: 'ok',
      text: `已提交运行（版本 v${run.version}，当前状态：${run.result.state}）。`,
    };
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      actionBusy.value = false;
    }
  }
}

function clearPendingLaunch(pipelineId: string) {
  const next = { ...pendingLaunchByPipeline.value };
  delete next[pipelineId];
  pendingLaunchByPipeline.value = next;
}

async function handleRecover(payload: { pipeline: Pipeline; requestId: string; action: RecoveryAction }) {
  const epoch = sessionEpoch;
  actionBusy.value = true;
  banner.value = null;
  try {
    const run = await client.recoverRun(payload.pipeline.id, payload.requestId, payload.action);
    if (epoch !== sessionEpoch) return;
    if (pendingLaunchByPipeline.value[payload.pipeline.id] === payload.requestId) {
      clearPendingLaunch(payload.pipeline.id);
    }
    await selectPipeline(payload.pipeline.id);
    if (epoch !== sessionEpoch) return;
    banner.value = {
      kind: 'ok',
      text: `已执行恢复操作（${payload.action}），当前状态：${run.result.state}。`,
    };
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      actionBusy.value = false;
    }
  }
}

async function handleLoadDiagnostics(pipeline: Pipeline) {
  const epoch = sessionEpoch;
  diagnosticsBusy.value = true;
  diagnosticsError.value = '';
  try {
    const [cap, pending] = await Promise.all([
      client.getCapacity(pipeline.route),
      client.getPendingRequests(pipeline.route),
    ]);
    if (epoch !== sessionEpoch || selectedId.value !== pipeline.id) return;
    capacity.value = cap;
    pendingV2Runs.value = pending;
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    diagnosticsError.value = errorText(err);
  } finally {
    if (epoch === sessionEpoch) {
      diagnosticsBusy.value = false;
    }
  }
}

async function handleLoadLineage(payload: { pipeline: Pipeline; runId: string; sequence: number }) {
  const epoch = sessionEpoch;
  diagnosticsBusy.value = true;
  diagnosticsError.value = '';
  try {
    const data = await client.getLineage(payload.pipeline.route, payload.runId, payload.sequence);
    if (epoch !== sessionEpoch || selectedId.value !== payload.pipeline.id) return;
    selectedLineage.value = data;
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    diagnosticsError.value = errorText(err);
  } finally {
    if (epoch === sessionEpoch) {
      diagnosticsBusy.value = false;
    }
  }
}

async function handleLoadSchedule(pipeline: Pipeline) {
  const epoch = sessionEpoch;
  scheduleBusy.value = true;
  try {
    const env = await client.getSchedule(pipeline.id);
    if (epoch !== sessionEpoch || selectedId.value !== pipeline.id) return;
    currentSchedule.value = env.configured && env.schedule ? env.schedule : null;
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      scheduleBusy.value = false;
    }
  }
}

async function handleSaveSchedule(payload: {
  pipeline: Pipeline;
  enabled: boolean;
  intervalSeconds: number;
  maxLatenessSeconds: number;
}) {
  const epoch = sessionEpoch;
  scheduleBusy.value = true;
  banner.value = null;
  try {
    const saved = await client.configureSchedule(payload.pipeline.id, {
      enabled: payload.enabled,
      intervalSeconds: payload.intervalSeconds,
      maxLatenessSeconds: payload.maxLatenessSeconds,
    });
    if (epoch !== sessionEpoch) return;
    currentSchedule.value = saved;
    banner.value = {
      kind: 'ok',
      text: saved.enabled
        ? `已启用定时采集调度（每 ${saved.intervalSeconds} 秒执行一次）。`
        : '已暂停该管道的定时采集调度。',
    };
  } catch (err) {
    if (epoch !== sessionEpoch || isAbort(err)) return;
    banner.value = { kind: 'error', text: errorText(err) };
  } finally {
    if (epoch === sessionEpoch) {
      scheduleBusy.value = false;
    }
  }
}

async function handleAssembledPipeline(pipeline: Pipeline) {
  navSection.value = 'pipelines';
  await refreshWorkspace(pipeline.id);
}

const sectionTitles: Record<NavSection, string> = {
  pipelines: '管道配置中心',
  datasources: '外部数据源中心',
  models: '标准业务模型中心',
  mappings: '可视化字段映射与装配',
  associations: '跨系统业务关联中心',
  browser: '标准数据与关联浏览器',
  routes: '授权路由与执行引擎',
  roadmap: '架构分层与演进路线',
};

function statusPill(p: Pipeline): { label: string; cls: string } {
  if (p.active != null) return { label: `已发布 v${p.active}`, cls: 'badge-ok' };
  if (p.latest.action === 'DISABLED') return { label: '已停用', cls: 'badge-neutral' };
  return { label: `草稿 v${p.latest.version}`, cls: 'badge-brand' };
}
</script>

<template>
  <LoginPanel v-if="!authenticated" :busy="authBusy" :error="authError" @login="handleLogin" />

  <div v-else class="shell">
    <aside class="sidebar">
      <div class="sidebar-brand">
        <div class="sidebar-mark" aria-hidden="true">
          <Layers :size="18" />
        </div>
        <div>
          <div class="sidebar-name">EDA 控制台</div>
          <div class="sidebar-tag">低代码集成与关联平台</div>
        </div>
      </div>

      <div class="nav-section-label">低代码集成工作台</div>
      <button
        id="nav-datasources"
        class="nav-btn"
        :class="{ active: navSection === 'datasources' }"
        type="button"
        @click="navSection = 'datasources'"
      >
        <Database :size="16" />
        <span>数据源中心</span>
      </button>
      <button
        id="nav-models"
        class="nav-btn"
        :class="{ active: navSection === 'models' }"
        type="button"
        @click="navSection = 'models'"
      >
        <Boxes :size="16" />
        <span>业务模型中心</span>
      </button>
      <button
        id="nav-mappings"
        class="nav-btn"
        :class="{ active: navSection === 'mappings' }"
        type="button"
        @click="navSection = 'mappings'"
      >
        <ArrowRightLeft :size="16" />
        <span>字段映射与装配</span>
      </button>
      <button
        id="nav-associations"
        class="nav-btn"
        :class="{ active: navSection === 'associations' }"
        type="button"
        @click="navSection = 'associations'"
      >
        <Link2 :size="16" />
        <span>跨系统业务关联</span>
      </button>
      <button
        id="nav-browser"
        class="nav-btn"
        :class="{ active: navSection === 'browser' }"
        type="button"
        @click="navSection = 'browser'"
      >
        <FolderSearch :size="16" />
        <span>关联数据浏览器</span>
      </button>

      <div class="nav-section-label">核心控制面</div>
      <button
        id="nav-pipelines"
        class="nav-btn"
        :class="{ active: navSection === 'pipelines' }"
        type="button"
        @click="navSection = 'pipelines'"
      >
        <Workflow :size="16" />
        <span>管道配置中心</span>
        <span class="nav-count">{{ pipelines.length }}</span>
      </button>
      <button
        id="nav-routes"
        class="nav-btn"
        :class="{ active: navSection === 'routes' }"
        type="button"
        @click="navSection = 'routes'"
      >
        <Cable :size="16" />
        <span>授权路由与引擎</span>
        <span class="nav-count">{{ routes.length }}</span>
      </button>

      <div class="nav-section-label">平台演进</div>
      <button
        class="nav-btn"
        :class="{ active: navSection === 'roadmap' }"
        type="button"
        @click="navSection = 'roadmap'"
      >
        <Compass :size="16" />
        <span>架构分层与路线</span>
      </button>

      <div class="sidebar-footer">
        <a v-if="hasV2Route" class="legacy-link" href="/platform-ui.html" rel="noopener noreferrer">
          <ExternalLink :size="14" />
          <span>旧版 v2 底层诊断台</span>
        </a>
        <button class="nav-btn" type="button" @click="handleLogout">
          <LogOut :size="16" />
          <span>退出并清除令牌</span>
        </button>
      </div>
    </aside>

    <div class="workspace-area">
      <header class="topbar">
        <div class="topbar-title-group">
          <h1>{{ sectionTitles[navSection] }}</h1>
          <p>统一管理异构系统接入、无代码模型映射、跨系统业务关联、定时调度与标准数据查询服务。</p>
        </div>
        <div class="topbar-actions">
          <div class="role-list" aria-label="当前会话角色">
            <span v-for="role in roles" :key="role" class="badge badge-neutral">{{ role }}</span>
          </div>
          <button class="btn btn-sm" type="button" :disabled="loadingWorkspace" @click="refreshWorkspace()">
            <RefreshCw :size="14" />
            <span>刷新工作区</span>
          </button>
          <button
            v-if="canCreate"
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="routes.length === 0"
            @click="openCreateModal(0)"
          >
            <Plus :size="14" />
            <span>新建管道</span>
          </button>
        </div>
      </header>

      <main class="main-content">
        <div v-if="banner" class="alert" :class="banner.kind === 'ok' ? 'alert-ok' : 'alert-error'" role="status">
          <span>{{ banner.text }}</span>
          <button class="btn btn-ghost btn-sm" type="button" @click="banner = null">关闭</button>
        </div>

        <template v-if="navSection === 'pipelines'">
          <div class="kpi-grid">
            <div class="kpi-card">
              <div class="kpi-label">已配置管道</div>
              <div class="kpi-value">{{ pipelines.length }}</div>
              <div class="kpi-sub">受当前角色与范围授权过滤</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">运行中（已发布）</div>
              <div class="kpi-value">{{ activePipelineCount }}</div>
              <div class="kpi-sub">具备有效发布版本并可执行</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">可用授权路由</div>
              <div class="kpi-value">{{ routes.length }}</div>
              <div class="kpi-sub">覆盖 {{ engineCount }} 类执行扩展</div>
            </div>
          </div>

          <div class="split-grid">
            <section class="panel" aria-label="管道列表">
              <div class="panel-header">
                <h2 class="panel-title">管道清单</h2>
                <span class="field-hint">{{ filteredPipelines.length }} 项</span>
              </div>
              <div class="search-bar">
                <input
                  v-model="searchQuery"
                  class="input"
                  type="search"
                  placeholder="按名称、数据源、范围或目标筛选..."
                  aria-label="筛选管道"
                />
              </div>

              <div v-if="filteredPipelines.length === 0" class="empty-state">
                <h3>{{ pipelines.length === 0 ? '尚未创建管道' : '未找到匹配项' }}</h3>
                <p>
                  {{
                    pipelines.length === 0
                      ? '选择一条已授权路由创建管道草稿，发布后即可通过统一控制面执行。'
                      : '请调整筛选关键字。'
                  }}
                </p>
                <button
                  v-if="pipelines.length === 0 && canCreate && routes.length > 0"
                  class="btn btn-primary btn-sm"
                  type="button"
                  @click="openCreateModal(0)"
                >
                  <Plus :size="14" />
                  <span>创建第一条管道</span>
                </button>
              </div>

              <ul v-else class="pipeline-items">
                <li v-for="p in filteredPipelines" :key="p.id">
                  <button
                    class="pipeline-item-btn"
                    :class="{ selected: p.id === selectedId }"
                    type="button"
                    @click="selectPipeline(p.id)"
                  >
                    <div class="pipeline-item-top">
                      <span class="pipeline-item-title">{{ p.latest.title }}</span>
                      <span class="badge" :class="statusPill(p).cls">{{ statusPill(p).label }}</span>
                    </div>
                    <div class="pipeline-item-route mono">
                      {{ p.route.source }} / {{ p.route.scope }} → {{ p.route.target }}
                    </div>
                    <div class="pipeline-item-meta">
                      <span class="badge badge-neutral">{{ p.route.engine }}</span>
                      <span>最新版本 v{{ p.latest.version }}</span>
                    </div>
                  </button>
                </li>
              </ul>
            </section>

            <section aria-label="管道详情">
              <PipelineDetail
                v-if="selectedPipeline"
                :pipeline="selectedPipeline"
                :roles="roles"
                :history="history"
                :runs="runs"
                :loading-detail="loadingDetail"
                :action-busy="actionBusy"
                :pending-launch-id="pendingLaunchByPipeline[selectedPipeline.id] ?? null"
                :capacity="capacity"
                :pending-v2-runs="pendingV2Runs"
                :selected-lineage="selectedLineage"
                :diagnostics-busy="diagnosticsBusy"
                :diagnostics-error="diagnosticsError"
                :schedule="currentSchedule"
                :schedule-busy="scheduleBusy"
                @edit="openEditModal"
                @publish="handlePublish"
                @disable="handleDisable"
                @launch="handleLaunch"
                @recover="handleRecover"
                @clear-pending-launch="clearPendingLaunch(selectedPipeline.id)"
                @refresh="selectPipeline(selectedPipeline.id)"
                @load-diagnostics="handleLoadDiagnostics"
                @load-lineage="handleLoadLineage"
                @load-schedule="handleLoadSchedule"
                @save-schedule="handleSaveSchedule"
              />
              <div v-else class="panel">
                <div class="empty-state">
                  <Workflow :size="30" />
                  <h3>请选择一条管道查看详情</h3>
                  <p>在左侧选择管道可查看版本历史、触发统一执行并追踪底层引擎状态。</p>
                </div>
              </div>
            </section>
          </div>
        </template>

        <DataSourcesView
          v-else-if="navSection === 'datasources'"
          :client="client"
          :roles="roles"
          @notify="(n) => (banner = n)"
        />

        <ModelsView
          v-else-if="navSection === 'models'"
          :client="client"
          :roles="roles"
          @notify="(n) => (banner = n)"
        />

        <MappingsView
          v-else-if="navSection === 'mappings'"
          :client="client"
          :roles="roles"
          @notify="(n) => (banner = n)"
          @assembled="handleAssembledPipeline"
        />

        <AssociationsView
          v-else-if="navSection === 'associations'"
          :client="client"
          :roles="roles"
          @notify="(n) => (banner = n)"
        />

        <DataBrowserView
          v-else-if="navSection === 'browser'"
          :client="client"
          @notify="(n) => (banner = n)"
        />

        <RoutesView
          v-else-if="navSection === 'routes'"
          :routes="routes"
          :roles="roles"
          @create-from-route="openCreateModal"
        />

        <RoadmapView v-else />
      </main>
    </div>

    <PipelineModal
      :open="modalOpen"
      :busy="actionBusy"
      :routes="routes"
      :editing="editingPipeline"
      :initial-choice-index="modalInitialChoice"
      :error="modalError"
      @close="modalOpen = false"
      @submit="handleSaveDraft"
    />
  </div>
</template>
