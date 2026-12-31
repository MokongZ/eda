<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { Link2, Play, Plus, RefreshCw, Trash2 } from 'lucide-vue-next';
import { isAbortError, type SessionClient } from '../api/client';
import type {
  AssociationFieldPair,
  AssociationRuleView,
  BindingView,
  BusinessModelView,
  Cardinality,
  PolicyMode,
  Role,
} from '../types';

const props = defineProps<{
  client: SessionClient;
  roles: Role[];
}>();

const emit = defineEmits<{
  (e: 'notify', payload: { kind: 'ok' | 'error'; text: string }): void;
}>();

const loading = ref(false);
const busy = ref(false);
const bindings = ref<BindingView[]>([]);
const models = ref<BusinessModelView[]>([]);
const rules = ref<AssociationRuleView[]>([]);

const showForm = ref(false);
const ruleId = ref('');
const ruleTitle = ref('');
const ruleDesc = ref('');
const leftBindingId = ref('');
const rightBindingId = ref('');
const cardinality = ref<Cardinality>('ONE_TO_MANY');
const missingPolicy = ref<PolicyMode>('ALLOW_UNMATCHED');
const unmatchedPolicy = ref<PolicyMode>('ALLOW_UNMATCHED');
const pairs = ref<AssociationFieldPair[]>([{ leftField: '', rightField: '' }]);

const canAdmin = computed(() => props.roles.includes('SOURCE_ADMIN'));
const canEvaluate = computed(() => props.roles.includes('OPERATOR') || props.roles.includes('SOURCE_ADMIN'));

const leftFields = computed(() => {
  const b = bindings.value.find((x) => x.id === leftBindingId.value);
  const m = models.value.find((x) => x.id === b?.modelId);
  return m?.fields ?? [];
});

const rightFields = computed(() => {
  const b = bindings.value.find((x) => x.id === rightBindingId.value);
  const m = models.value.find((x) => x.id === b?.modelId);
  return m?.fields ?? [];
});

watch(leftFields, (nextFields) => {
  const names = new Set(nextFields.map((f) => f.name));
  const fallback = nextFields[0]?.name ?? '';
  for (const p of pairs.value) {
    if (!names.has(p.leftField)) {
      p.leftField = fallback;
    }
  }
});

watch(rightFields, (nextFields) => {
  const names = new Set(nextFields.map((f) => f.name));
  const fallback = nextFields[0]?.name ?? '';
  for (const p of pairs.value) {
    if (!names.has(p.rightField)) {
      p.rightField = fallback;
    }
  }
});

async function load() {
  loading.value = true;
  try {
    const [bList, mList, rList] = await Promise.all([
      props.client.listMappings(),
      props.client.listModels(),
      props.client.listAssociations(),
    ]);
    bindings.value = bList;
    models.value = mList;
    rules.value = rList;
    if (!leftBindingId.value && bList.length > 0) leftBindingId.value = bList[0].id;
    if (!rightBindingId.value && bList.length > 1) rightBindingId.value = bList[1].id;
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '加载跨系统关联规则失败' });
  } finally {
    loading.value = false;
  }
}

onMounted(load);

function openCreate() {
  ruleId.value = '';
  ruleTitle.value = '';
  ruleDesc.value = '';
  if (bindings.value.length > 0) leftBindingId.value = bindings.value[0].id;
  if (bindings.value.length > 1) rightBindingId.value = bindings.value[1].id;
  cardinality.value = 'ONE_TO_MANY';
  missingPolicy.value = 'ALLOW_UNMATCHED';
  unmatchedPolicy.value = 'ALLOW_UNMATCHED';
  pairs.value = [
    {
      leftField: leftFields.value[0]?.name ?? '',
      rightField: rightFields.value[0]?.name ?? '',
    },
  ];
  showForm.value = true;
}

function addPair() {
  pairs.value.push({ leftField: '', rightField: '' });
}

function removePair(idx: number) {
  if (pairs.value.length <= 1) return;
  pairs.value.splice(idx, 1);
}

async function saveRule() {
  busy.value = true;
  try {
    const saved = await props.client.saveAssociation({
      id: ruleId.value.trim(),
      title: ruleTitle.value.trim(),
      description: ruleDesc.value.trim(),
      leftBindingId: leftBindingId.value,
      rightBindingId: rightBindingId.value,
      fieldPairs: pairs.value.map((p) => ({
        leftField: p.leftField.trim(),
        rightField: p.rightField.trim(),
      })),
      cardinality: cardinality.value,
      missingPolicy: missingPolicy.value,
      unmatchedPolicy: unmatchedPolicy.value,
    });
    showForm.value = false;
    await load();
    const matched = saved.latestSnapshot?.matchedCount ?? 0;
    emit('notify', {
      kind: 'ok',
      text: `已发布并计算关联规则「${saved.title}」（当前匹配 ${matched} 条关联边）。`,
    });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '保存关联规则失败' });
  } finally {
    busy.value = false;
  }
}

async function runEvaluate(rule: AssociationRuleView) {
  busy.value = true;
  try {
    const updated = await props.client.evaluateAssociation(rule.id);
    await load();
    emit('notify', {
      kind: 'ok',
      text: `关联重算完成：状态 ${updated.latestSnapshot?.status ?? 'UNKNOWN'}，匹配 ${updated.latestSnapshot?.matchedCount ?? 0} 条。`,
    });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '关联重算失败' });
  } finally {
    busy.value = false;
  }
}

function snapBadge(status?: string): string {
  if (status === 'ACTIVE') return 'badge-ok';
  if (status === 'QUARANTINED') return 'badge-danger';
  return 'badge-warn';
}
</script>

<template>
  <div class="stack-md">
    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <Link2 :size="16" />
          <span>跨系统业务关联中心</span>
        </h2>
        <div class="action-row">
          <button class="btn btn-sm" type="button" :disabled="loading || busy" @click="load">
            <RefreshCw :size="14" />
            <span>刷新</span>
          </button>
          <button
            v-if="canAdmin"
            id="btn-new-assoc"
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="busy || bindings.length < 2"
            @click="openCreate"
          >
            <Plus :size="14" />
            <span>新建跨系统关联规则</span>
          </button>
        </div>
      </div>

      <div class="panel-body">
        <div v-if="rules.length === 0" class="empty-state">
          <h3>尚未配置跨系统关联规则</h3>
          <p>
            {{
              bindings.length < 2
                ? '请先在“字段映射与装配”中发布至少 2 条异构数据源映射通道。'
                : '点击右上角新建关联规则，配置跨系统实体匹配条件与基数约束。'
            }}
          </p>
        </div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>规则名称 / ID</th>
                <th>左侧业务源 → 右侧业务源</th>
                <th>匹配字段与基数</th>
                <th>最新物化状态</th>
                <th>匹配统计</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in rules" :key="r.id">
                <td>
                  <div><strong>{{ r.title }}</strong></div>
                  <div class="field-hint mono">{{ r.id }} · v{{ r.revision }}</div>
                </td>
                <td class="mono">
                  {{ r.leftDatasourceId }} ({{ r.leftModelId }}) ↔ {{ r.rightDatasourceId }} ({{ r.rightModelId }})
                </td>
                <td>
                  <div class="mono">
                    <span v-for="(p, i) in r.fieldPairs" :key="i">
                      {{ i > 0 ? ' AND ' : '' }}{{ p.leftField }} = {{ p.rightField }}
                    </span>
                  </div>
                  <div class="field-hint">{{ r.cardinality }}</div>
                </td>
                <td>
                  <span class="badge" :class="snapBadge(r.latestSnapshot?.status)">
                    {{ r.latestSnapshot?.status ?? 'PENDING' }}
                  </span>
                  <div v-if="r.latestSnapshot?.reason" class="field-hint mono">{{ r.latestSnapshot.reason }}</div>
                </td>
                <td>
                  <template v-if="r.latestSnapshot">
                    <strong>匹配 {{ r.latestSnapshot.matchedCount }} 条</strong>
                    <div class="field-hint">
                      左未匹配 {{ r.latestSnapshot.unmatchedLeft }} · 右未匹配 {{ r.latestSnapshot.unmatchedRight }}
                    </div>
                  </template>
                  <span v-else>—</span>
                </td>
                <td>
                  <button
                    v-if="canEvaluate"
                    class="btn btn-sm"
                    type="button"
                    :disabled="busy"
                    @click="runEvaluate(r)"
                  >
                    <Play :size="13" />
                    <span>重算关联</span>
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <div v-if="showForm" class="modal-backdrop" role="dialog" aria-modal="true">
      <div class="modal-card">
        <div class="modal-header">
          <h2>配置跨系统业务关联规则</h2>
          <button class="btn btn-ghost btn-sm" type="button" :disabled="busy" @click="showForm = false">关闭</button>
        </div>
        <form @submit.prevent="saveRule">
          <div class="modal-body stack-sm">
            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="assoc-id">规则 ID</label>
                <input id="assoc-id" v-model="ruleId" class="input" placeholder="如 cross-system-item-link" :disabled="busy" required />
              </div>
              <div class="field">
                <label class="field-label" for="assoc-title">关联业务名称</label>
                <input id="assoc-title" v-model="ruleTitle" class="input" placeholder="如 主数据对象关联外部组件" :disabled="busy" required />
              </div>
            </div>

            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="assoc-left">左侧业务通道</label>
                <select id="assoc-left" v-model="leftBindingId" class="select" :disabled="busy">
                  <option v-for="b in bindings" :key="b.id" :value="b.id">
                    {{ b.datasourceId }} → {{ b.modelId }} ({{ b.scopeKey }})
                  </option>
                </select>
              </div>
              <div class="field">
                <label class="field-label" for="assoc-right">右侧业务通道</label>
                <select id="assoc-right" v-model="rightBindingId" class="select" :disabled="busy">
                  <option v-for="b in bindings" :key="b.id" :value="b.id">
                    {{ b.datasourceId }} → {{ b.modelId }} ({{ b.scopeKey }})
                  </option>
                </select>
              </div>
            </div>

            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="assoc-card">关系基数（Cardinality）</label>
                <select id="assoc-card" v-model="cardinality" class="select" :disabled="busy">
                  <option value="ONE_TO_MANY">一对多（1 : N）</option>
                  <option value="ONE_TO_ONE">一对一（1 : 1）</option>
                  <option value="MANY_TO_ONE">多对一（N : 1）</option>
                </select>
              </div>
              <div class="field">
                <label class="field-label" for="assoc-missing">关联键缺失策略</label>
                <select id="assoc-missing" v-model="missingPolicy" class="select" :disabled="busy">
                  <option value="ALLOW_UNMATCHED">允许空键跳过</option>
                  <option value="QUARANTINE">存在空键时整批隔离</option>
                </select>
              </div>
              <div class="field">
                <label class="field-label" for="assoc-unmatched">未匹配策略</label>
                <select id="assoc-unmatched" v-model="unmatchedPolicy" class="select" :disabled="busy">
                  <option value="ALLOW_UNMATCHED">允许部分未匹配</option>
                  <option value="QUARANTINE">存在未匹配时整批隔离</option>
                </select>
              </div>
            </div>

            <div class="pipeline-item-top">
              <span class="field-label">强类型复合匹配条件（AND）</span>
              <button class="btn btn-sm" type="button" :disabled="busy" @click="addPair">
                <Plus :size="12" />
                <span>添加匹配字段对</span>
              </button>
            </div>

            <div v-for="(pair, idx) in pairs" :key="idx" class="action-row">
              <select v-model="pair.leftField" class="select assoc-left-field" :disabled="busy" required>
                <option value="">选择左侧字段</option>
                <option v-for="lf in leftFields" :key="lf.name" :value="lf.name">
                  {{ lf.name }} ({{ lf.type }})
                </option>
              </select>
              <span>=</span>
              <select v-model="pair.rightField" class="select assoc-right-field" :disabled="busy" required>
                <option value="">选择右侧字段</option>
                <option v-for="rf in rightFields" :key="rf.name" :value="rf.name">
                  {{ rf.name }} ({{ rf.type }})
                </option>
              </select>
              <button class="btn btn-ghost btn-sm" type="button" :disabled="busy || pairs.length <= 1" @click="removePair(idx)">
                <Trash2 :size="13" />
              </button>
            </div>
          </div>

          <div class="modal-footer">
            <button class="btn" type="button" :disabled="busy" @click="showForm = false">取消</button>
            <button id="btn-save-assoc-form" class="btn btn-primary" type="submit" :disabled="busy">
              {{ busy ? '计算中...' : '保存并立即计算关联' }}
            </button>
          </div>
        </form>
      </div>
    </div>
  </div>
</template>
