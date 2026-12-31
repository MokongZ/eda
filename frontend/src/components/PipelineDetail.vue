<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  Activity,
  Ban,
  CheckCircle2,
  Clock,
  Edit3,
  GitBranch,
  Play,
  RefreshCw,
  RotateCcw,
  ShieldAlert,
} from 'lucide-vue-next';
import type {
  CapacityUsage,
  LineageView,
  Pipeline,
  PipelineRun,
  PlatformV2RunView,
  RecoveryAction,
  Revision,
  Role,
  ScheduleView,
} from '../types';

const props = defineProps<{
  pipeline: Pipeline;
  roles: Role[];
  history: Revision[];
  runs: PipelineRun[];
  loadingDetail: boolean;
  actionBusy: boolean;
  pendingLaunchId: string | null;
  capacity: CapacityUsage | null;
  pendingV2Runs: PlatformV2RunView[] | null;
  selectedLineage: LineageView | null;
  diagnosticsBusy: boolean;
  diagnosticsError: string;
  schedule?: ScheduleView | null;
  scheduleBusy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'edit', pipeline: Pipeline): void;
  (e: 'publish', pipeline: Pipeline): void;
  (e: 'disable', pipeline: Pipeline): void;
  (e: 'launch', payload: { pipeline: Pipeline; reusePending: boolean }): void;
  (e: 'recover', payload: { pipeline: Pipeline; requestId: string; action: RecoveryAction }): void;
  (e: 'clear-pending-launch'): void;
  (e: 'refresh'): void;
  (e: 'load-diagnostics', pipeline: Pipeline): void;
  (e: 'load-lineage', payload: { pipeline: Pipeline; runId: string; sequence: number }): void;
  (e: 'load-schedule', pipeline: Pipeline): void;
  (
    e: 'save-schedule',
    payload: { pipeline: Pipeline; enabled: boolean; intervalSeconds: number; maxLatenessSeconds: number },
  ): void;
}>();

const activeTab = ref<'runs' | 'history' | 'schedule' | 'diagnostics'>('runs');
const schedEnabled = ref(true);
const schedInterval = ref(300);
const schedLateness = ref(300);
const confirmDisable = ref(false);
const confirmAbortRunId = ref<string | null>(null);

watch(
  () => [props.pipeline.id, props.pipeline.active] as const,
  ([nextId], [prevId]) => {
    if (nextId !== prevId) {
      activeTab.value = 'runs';
      confirmAbortRunId.value = null;
    }
    confirmDisable.value = false;
  },
);

watch(
  () => props.runs,
  (nextRuns) => {
    if (!confirmAbortRunId.value) return;
    const match = nextRuns.find((r) => r.id === confirmAbortRunId.value);
    if (!match || isTerminalState(match.result.state)) {
      confirmAbortRunId.value = null;
    }
  },
);

const isSourceAdmin = computed(() => props.roles.includes('SOURCE_ADMIN'));
const isOperator = computed(() => props.roles.includes('OPERATOR'));
const isObserver = computed(() => props.roles.includes('OBSERVER'));
const canRun = computed(() => props.roles.includes('INGESTOR') && isOperator.value);
const isV2 = computed(() => props.pipeline.route.engine === 'platform-v2');
const isMvp = computed(() => props.pipeline.route.engine === 'mvp-v1');
const canViewDiagnostics = computed(() => isV2.value && isObserver.value);
const canConfigureSchedule = computed(() => isSourceAdmin.value && canRun.value);

watch(
  () => props.schedule,
  (s) => {
    if (s) {
      schedEnabled.value = s.enabled;
      schedInterval.value = s.intervalSeconds;
      schedLateness.value = s.maxLatenessSeconds;
    } else {
      schedEnabled.value = true;
      schedInterval.value = 300;
      schedLateness.value = 300;
    }
  },
  { immediate: true },
);

function openScheduleTab() {
  activeTab.value = 'schedule';
  emit('load-schedule', props.pipeline);
}

function submitSchedule() {
  emit('save-schedule', {
    pipeline: props.pipeline,
    enabled: schedEnabled.value,
    intervalSeconds: Number(schedInterval.value),
    maxLatenessSeconds: Number(schedLateness.value),
  });
}

const canPublish = computed(() => isSourceAdmin.value && props.pipeline.latest.action === 'DRAFT');
const canDisable = computed(() => isSourceAdmin.value && props.pipeline.active != null);
const hasActiveVersion = computed(() => props.pipeline.active != null);
const isDisabled = computed(() => props.pipeline.active == null && props.pipeline.latest.action === 'DISABLED');

function isTerminalState(state: string): boolean {
  return (
    state === 'FINISHED' ||
    state === 'ABORTED' ||
    state === 'COMPLETED' ||
    state === 'CANCELLED' ||
    state === 'HISTORICAL'
  );
}

function canResumeState(state: string): boolean {
  return state === 'UNCONFIRMED' || state === 'RESERVED' || state === 'FROZEN' || state === 'FAILED';
}

function statusLabel(p: Pipeline): { text: string; cls: string } {
  if (p.active != null && p.latest.action === 'DRAFT') {
    return { text: `运行中 v${p.active} · 有待发布草稿 v${p.latest.version}`, cls: 'badge-warn' };
  }
  if (p.active != null) {
    return { text: `已发布 v${p.active}`, cls: 'badge-ok' };
  }
  if (p.latest.action === 'DISABLED') {
    return { text: '已停用', cls: 'badge-neutral' };
  }
  return { text: `草稿 v${p.latest.version}`, cls: 'badge-brand' };
}

function actionBadge(action: Revision['action']): { text: string; cls: string } {
  if (action === 'PUBLISHED') return { text: '已发布', cls: 'badge-ok' };
  if (action === 'DISABLED') return { text: '已停用', cls: 'badge-neutral' };
  return { text: '草稿', cls: 'badge-brand' };
}

function runStateBadge(state: string): string {
  if (state === 'FINISHED' || state === 'COMPLETED' || state === 'SUCCEEDED') return 'badge-ok';
  if (state === 'FAILED' || state === 'ABORTED') return 'badge-danger';
  if (state === 'UNCONFIRMED' || state === 'FROZEN' || state === 'RESERVED') return 'badge-warn';
  if (state === 'HISTORICAL') return 'badge-neutral';
  return 'badge-brand';
}

function shortDigest(value: string): string {
  return value.length > 16 ? `${value.slice(0, 16)}…` : value;
}

function formatTime(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return iso;
  return date.toLocaleString('zh-CN', { hour12: false });
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`;
}

function openDiagnostics() {
  activeTab.value = 'diagnostics';
  emit('load-diagnostics', props.pipeline);
}

function confirmAndDisable() {
  confirmDisable.value = false;
  emit('disable', props.pipeline);
}

function triggerRecover(requestId: string, action: RecoveryAction) {
  confirmAbortRunId.value = null;
  emit('recover', { pipeline: props.pipeline, requestId, action });
}
</script>

<template>
  <div class="panel">
    <div class="panel-header">
      <div>
        <h2 class="panel-title">
          <span>{{ pipeline.latest.title }}</span>
          <span class="badge" :class="statusLabel(pipeline).cls">{{ statusLabel(pipeline).text }}</span>
        </h2>
      </div>
      <div class="action-row">
        <button class="btn btn-sm" type="button" :disabled="loadingDetail || actionBusy" @click="emit('refresh')">
          <RefreshCw :size="14" />
          <span>刷新</span>
        </button>
        <button
          v-if="isSourceAdmin"
          class="btn btn-sm"
          type="button"
          :disabled="actionBusy"
          @click="emit('edit', pipeline)"
        >
          <Edit3 :size="14" />
          <span>编辑草稿</span>
        </button>
        <button
          v-if="canPublish"
          class="btn btn-primary btn-sm"
          type="button"
          :disabled="actionBusy"
          @click="emit('publish', pipeline)"
        >
          <CheckCircle2 :size="14" />
          <span>发布 v{{ pipeline.latest.version }}</span>
        </button>
        <button
          v-if="canDisable"
          class="btn btn-danger btn-sm"
          type="button"
          :disabled="actionBusy"
          @click="confirmDisable = true"
        >
          <Ban :size="14" />
          <span>停用</span>
        </button>
        <button
          v-if="canRun"
          class="btn btn-primary btn-sm"
          type="button"
          :disabled="actionBusy || !hasActiveVersion"
          :title="hasActiveVersion ? '基于当前已发布版本启动一次运行' : '请先发布版本后再执行'"
          @click="emit('launch', { pipeline, reusePending: false })"
        >
          <Play :size="14" />
          <span>立即运行</span>
        </button>
      </div>
    </div>

    <div class="panel-body stack-sm">
      <div v-if="confirmDisable" class="alert alert-warn" role="alertdialog" aria-label="确认停用管道">
        <span>确认停用管道「{{ pipeline.latest.title }}」？停用后将阻止新运行提交，历史版本与记录保留。</span>
        <div class="action-row">
          <button class="btn btn-danger btn-sm" type="button" :disabled="actionBusy" @click="confirmAndDisable">
            确认停用
          </button>
          <button class="btn btn-sm" type="button" :disabled="actionBusy" @click="confirmDisable = false">
            取消
          </button>
        </div>
      </div>

      <div class="meta-grid">
        <div>
          <div class="meta-item-label">执行引擎</div>
          <div class="meta-item-value">
            <span class="badge" :class="isV2 || isMvp ? 'badge-brand' : 'badge-neutral'">
              {{
                isV2
                  ? 'platform-v2（可靠账本引擎）'
                  : isMvp
                    ? 'mvp-v1（标准模型集成引擎）'
                    : `${pipeline.route.engine}（本地离线引擎）`
              }}
            </span>
          </div>
        </div>
        <div>
          <div class="meta-item-label">逻辑数据源</div>
          <div class="meta-item-value mono">{{ pipeline.route.source }}</div>
        </div>
        <div>
          <div class="meta-item-label">数据范围（Scope）</div>
          <div class="meta-item-value mono">{{ pipeline.route.scope }}</div>
        </div>
        <div>
          <div class="meta-item-label">接入模式 → 目标</div>
          <div class="meta-item-value mono">{{ pipeline.route.mode }} → {{ pipeline.route.target }}</div>
        </div>
        <div>
          <div class="meta-item-label">底层绑定指纹</div>
          <div class="meta-item-value mono" :title="pipeline.latest.binding">{{ shortDigest(pipeline.latest.binding) }}</div>
        </div>
        <div>
          <div class="meta-item-label">最近更新</div>
          <div class="meta-item-value">{{ pipeline.latest.actor }} · {{ formatTime(pipeline.latest.createdAt) }}</div>
        </div>
      </div>

      <p v-if="pipeline.latest.description" class="field-hint">说明：{{ pipeline.latest.description }}</p>
      <p v-if="isDisabled" class="field-hint">提示：该管道当前已停用；如需重新启用，请点击「编辑草稿」保存新版本后再发布。</p>

      <div v-if="pendingLaunchId" class="alert alert-warn" role="status">
        <div>
          <strong>存在未确认的运行请求</strong>（请求号 <code class="mono">{{ pendingLaunchId }}</code>）。为避免重复写入，建议先使用原请求号核对并继续。
        </div>
        <div class="action-row">
          <button
            class="btn btn-sm"
            type="button"
            :disabled="actionBusy"
            @click="emit('launch', { pipeline, reusePending: true })"
          >
            <RotateCcw :size="13" />
            <span>原请求重试</span>
          </button>
          <button class="btn btn-ghost btn-sm" type="button" :disabled="actionBusy" @click="emit('clear-pending-launch')">
            忽略
          </button>
        </div>
      </div>
    </div>

    <div class="tabs" role="tablist">
      <button
        class="tab-btn"
        :class="{ active: activeTab === 'runs' }"
        type="button"
        role="tab"
        :aria-selected="activeTab === 'runs'"
        @click="activeTab = 'runs'"
      >
        <Activity :size="14" />
        执行记录（{{ runs.length }}）
      </button>
      <button
        class="tab-btn"
        :class="{ active: activeTab === 'history' }"
        type="button"
        role="tab"
        :aria-selected="activeTab === 'history'"
        @click="activeTab = 'history'"
      >
        <GitBranch :size="14" />
        版本历史（{{ history.length }}）
      </button>
      <button
        v-if="isMvp"
        class="tab-btn"
        :class="{ active: activeTab === 'schedule' }"
        type="button"
        role="tab"
        :aria-selected="activeTab === 'schedule'"
        @click="openScheduleTab"
      >
        <Clock :size="14" />
        定时采集调度
      </button>
      <button
        v-if="canViewDiagnostics"
        class="tab-btn"
        :class="{ active: activeTab === 'diagnostics' }"
        type="button"
        role="tab"
        :aria-selected="activeTab === 'diagnostics'"
        @click="openDiagnostics"
      >
        <ShieldAlert :size="14" />
        通道容量与血缘诊断
      </button>
    </div>

    <div class="panel-body">
      <div v-if="activeTab === 'runs'">
        <div v-if="loadingDetail && runs.length === 0" class="empty-state">
          <p>正在加载最近运行记录...</p>
        </div>
        <div v-else-if="runs.length === 0" class="empty-state">
          <Clock :size="28" />
          <h3>暂无执行记录</h3>
          <p>
            {{
              hasActiveVersion
                ? '点击右上角“立即运行”将自动生成幂等请求并调用统一执行引擎。'
                : '当前管道尚无生效版本，请先发布草稿版本后再触发执行。'
            }}
          </p>
        </div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>控制面请求 ID</th>
                <th>发布版本</th>
                <th>状态</th>
                <th>引擎原生标识</th>
                <th>操作人</th>
                <th>触发时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="run in runs" :key="run.id">
                <td class="mono">{{ shortDigest(run.id) }}</td>
                <td>v{{ run.version }}</td>
                <td>
                  <span class="badge" :class="runStateBadge(run.result.state)">{{ run.result.state }}</span>
                </td>
                <td class="mono">
                  <span v-if="run.result.nativeId">
                    {{ shortDigest(run.result.nativeId)
                    }}<template v-if="run.result.sequence != null"> #{{ run.result.sequence }}</template>
                  </span>
                  <span v-else>—</span>
                </td>
                <td>{{ run.actor }}</td>
                <td>{{ formatTime(run.createdAt) }}</td>
                <td>
                  <div class="action-row">
                    <button
                      v-if="canViewDiagnostics && run.result.nativeId && run.result.sequence != null"
                      class="btn btn-sm"
                      type="button"
                      :disabled="diagnosticsBusy"
                      @click="
                        activeTab = 'diagnostics';
                        emit('load-lineage', {
                          pipeline,
                          runId: run.result.nativeId,
                          sequence: run.result.sequence,
                        });
                      "
                    >
                      查血缘
                    </button>
                    <template v-if="!isTerminalState(run.result.state)">
                      <button
                        v-if="canRun && canResumeState(run.result.state)"
                        class="btn btn-primary btn-sm"
                        type="button"
                        :disabled="actionBusy"
                        @click="triggerRecover(run.id, 'RESUME')"
                      >
                        继续执行
                      </button>
                      <button
                        v-if="isOperator"
                        class="btn btn-sm"
                        type="button"
                        :disabled="actionBusy"
                        @click="triggerRecover(run.id, 'RECONCILE')"
                      >
                        核对终态
                      </button>
                      <button
                        v-if="isOperator && run.result.state === 'RESERVED'"
                        class="btn btn-sm"
                        type="button"
                        :disabled="actionBusy"
                        @click="triggerRecover(run.id, 'CANCEL')"
                      >
                        取消预约
                      </button>
                      <template v-if="isOperator && (run.result.state === 'FROZEN' || run.result.state === 'FAILED')">
                        <button
                          v-if="confirmAbortRunId !== run.id"
                          class="btn btn-danger btn-sm"
                          type="button"
                          :disabled="actionBusy"
                          @click="confirmAbortRunId = run.id"
                        >
                          安全中止
                        </button>
                        <template v-else>
                          <button
                            class="btn btn-danger btn-sm"
                            type="button"
                            :disabled="actionBusy"
                            @click="triggerRecover(run.id, 'ABORT')"
                          >
                            确认中止
                          </button>
                          <button
                            class="btn btn-sm"
                            type="button"
                            :disabled="actionBusy"
                            @click="confirmAbortRunId = null"
                          >
                            取消
                          </button>
                        </template>
                      </template>
                    </template>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <div v-else-if="activeTab === 'history'">
        <div v-if="history.length === 0" class="empty-state">
          <p>暂无版本历史记录。</p>
        </div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>版本</th>
                <th>动作</th>
                <th>名称</th>
                <th>绑定指纹</th>
                <th>操作人</th>
                <th>时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="rev in history" :key="rev.version">
                <td class="mono">v{{ rev.version }}</td>
                <td>
                  <span class="badge" :class="actionBadge(rev.action).cls">{{ actionBadge(rev.action).text }}</span>
                </td>
                <td>
                  <div>{{ rev.title }}</div>
                  <div v-if="rev.description" class="field-hint">{{ rev.description }}</div>
                </td>
                <td class="mono" :title="rev.binding">{{ shortDigest(rev.binding) }}</td>
                <td>{{ rev.actor }}</td>
                <td>{{ formatTime(rev.createdAt) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <div v-else-if="activeTab === 'schedule'" class="stack-md">
        <div v-if="schedule" class="meta-grid">
          <div>
            <div class="meta-item-label">当前调度状态</div>
            <div class="meta-item-value">
              <span class="badge" :class="schedule.enabled ? 'badge-ok' : 'badge-neutral'">
                {{ schedule.enabled ? '已启用定时执行' : '已暂停' }}
              </span>
            </div>
          </div>
          <div>
            <div class="meta-item-label">执行周期</div>
            <div class="meta-item-value">每 {{ schedule.intervalSeconds }} 秒</div>
          </div>
          <div>
            <div class="meta-item-label">授权执行主体</div>
            <div class="meta-item-value mono">{{ schedule.serviceActor }}</div>
          </div>
          <div>
            <div class="meta-item-label">最近触发状态</div>
            <div class="meta-item-value">{{ schedule.lastStatus ?? '尚未到触发窗口' }}</div>
          </div>
        </div>
        <p v-else class="field-hint">当前管道尚未配置定时采集策略。</p>

        <form v-if="canConfigureSchedule" class="stack-sm" @submit.prevent="submitSchedule">
          <div class="meta-grid">
            <div class="field">
              <label class="field-label" for="sched-interval">采集执行周期</label>
              <select id="sched-interval" v-model.number="schedInterval" class="select" :disabled="scheduleBusy">
                <option :value="60">每 1 分钟（60 秒）</option>
                <option :value="300">每 5 分钟（300 秒）</option>
                <option :value="900">每 15 分钟（900 秒）</option>
                <option :value="3600">每 1 小时（3600 秒）</option>
                <option :value="86400">每 24 小时（86400 秒）</option>
              </select>
            </div>
            <div class="field">
              <label class="field-label" for="sched-enabled">启用开关</label>
              <select id="sched-enabled" v-model="schedEnabled" class="select" :disabled="scheduleBusy">
                <option :value="true">启用定时触发</option>
                <option :value="false">暂停定时触发</option>
              </select>
            </div>
          </div>
          <div class="action-row">
            <button
              id="btn-save-schedule"
              class="btn btn-primary btn-sm"
              type="submit"
              :disabled="scheduleBusy || (schedEnabled && !hasActiveVersion)"
            >
              {{ scheduleBusy ? '保存中...' : '保存定时调度策略' }}
            </button>
            <span class="field-hint">基于稳定 UTC 发生标识持久化去重，重启或重复轮询不会二次执行同一窗口。</span>
          </div>
        </form>
      </div>

      <div v-else-if="activeTab === 'diagnostics'" class="stack-md">
        <div class="action-row">
          <button class="btn btn-sm" type="button" :disabled="diagnosticsBusy" @click="emit('load-diagnostics', pipeline)">
            <RefreshCw :size="14" />
            <span>{{ diagnosticsBusy ? '正在读取...' : '刷新容量与待处理任务' }}</span>
          </button>
          <span class="field-hint">高级运维视图：直接查询 platform-v2 通道预算、未终结任务与本地账本血缘。</span>
        </div>

        <div v-if="diagnosticsError" class="alert alert-error" role="alert">
          <span>{{ diagnosticsError }}</span>
        </div>

        <div v-if="capacity" class="stack-sm">
          <div v-if="capacity.warning" class="alert alert-warn" role="status">
            <span>通道容量已达 80% 预警线，请核实数据库空间、归档保留策略与备份计划。</span>
          </div>
          <div class="meta-grid">
            <div>
              <div class="meta-item-label">活跃请求</div>
              <div class="meta-item-value">{{ capacity.requests }} / {{ capacity.limits.maxRequests }}</div>
              <progress
                class="meter"
                :class="{ 'meter-warn': capacity.requests >= capacity.limits.maxRequests * 0.8 }"
                :value="capacity.requests"
                :max="Math.max(1, capacity.limits.maxRequests)"
              />
            </div>
            <div>
              <div class="meta-item-label">活跃计划</div>
              <div class="meta-item-value">{{ capacity.plans }} / {{ capacity.limits.maxPlans }}</div>
              <progress
                class="meter"
                :class="{ 'meter-warn': capacity.plans >= capacity.limits.maxPlans * 0.8 }"
                :value="capacity.plans"
                :max="Math.max(1, capacity.limits.maxPlans)"
              />
            </div>
            <div>
              <div class="meta-item-label">活跃载荷</div>
              <div class="meta-item-value">{{ formatBytes(capacity.bytes) }} / {{ formatBytes(capacity.limits.maxBytes) }}</div>
              <progress
                class="meter"
                :class="{ 'meter-warn': capacity.bytes >= capacity.limits.maxBytes * 0.8 }"
                :value="capacity.bytes"
                :max="Math.max(1, capacity.limits.maxBytes)"
              />
            </div>
            <div>
              <div class="meta-item-label">同库逻辑归档</div>
              <div class="meta-item-value">
                {{ capacity.archivedRows }} 行 · {{ formatBytes(capacity.archivedBytes) }}
              </div>
            </div>
          </div>
        </div>

        <div v-if="pendingV2Runs !== null">
          <div class="field-label">未终结任务（RESERVED / FROZEN）</div>
          <p v-if="pendingV2Runs.length === 0" class="field-hint">当前通道无待处理任务。</p>
          <pre v-else class="json-box mono">{{ JSON.stringify(pendingV2Runs, null, 2) }}</pre>
        </div>

        <div v-if="selectedLineage">
          <div class="field-label">
            本地账本血缘证据（{{ selectedLineage.evidenceState }} / 质量门：{{ selectedLineage.qualityState }}）
          </div>
          <pre class="json-box mono">{{ JSON.stringify(selectedLineage, null, 2) }}</pre>
        </div>
      </div>
    </div>
  </div>
</template>
