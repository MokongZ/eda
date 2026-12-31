<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { ArrowRightLeft, Edit3, Eye, Plus, RefreshCw, Rocket, Sparkles, Trash2 } from 'lucide-vue-next';
import { isAbortError, type SessionClient } from '../api/client';
import type {
  AbsentPolicy,
  BindingView,
  BusinessModelView,
  DataSourceView,
  MappingOp,
  MappingPreviewReport,
  Pipeline,
  Role,
  SourceFieldHint,
  VisualMappingRule,
} from '../types';

interface EditableRule {
  targetField: string;
  targetType: string;
  required: boolean;
  nullable: boolean;
  sourceField: string;
  operation: MappingOp;
  onMissing: AbsentPolicy;
  onNull: AbsentPolicy;
  defaultValue: string;
  constantValue: string;
  dictPairs: Array<{ key: string; value: string }>;
}

const props = defineProps<{
  client: SessionClient;
  roles: Role[];
}>();

const emit = defineEmits<{
  (e: 'notify', payload: { kind: 'ok' | 'error'; text: string }): void;
  (e: 'assembled', pipeline: Pipeline): void;
}>();

const loading = ref(false);
const busy = ref(false);
const datasources = ref<DataSourceView[]>([]);
const models = ref<BusinessModelView[]>([]);
const bindings = ref<BindingView[]>([]);

const selectedDsId = ref('');
const selectedModelId = ref('');
const pipelineTitle = ref('');
const autoPublish = ref(true);

const sourceFields = ref<SourceFieldHint[]>([]);
const editableRules = ref<EditableRule[]>([]);
const previewReport = ref<MappingPreviewReport | null>(null);
let suppressSelectionReset = false;

const canAdmin = computed(() => props.roles.includes('SOURCE_ADMIN'));
const publishedDatasources = computed(() => datasources.value.filter((d) => d.activeRevision != null));
const publishedModels = computed(() => models.value.filter((m) => m.activeRevision != null));
const activeModel = computed(() => publishedModels.value.find((m) => m.id === selectedModelId.value) ?? null);

watch([selectedDsId, selectedModelId], () => {
  if (suppressSelectionReset) return;
  editableRules.value = [];
  sourceFields.value = [];
  previewReport.value = null;
});

const opOptions: Array<{ value: MappingOp; label: string }> = [
  { value: 'COPY', label: '直接映射 / 重命名 (COPY)' },
  { value: 'TRIM_ASCII', label: '去除首尾空白 (TRIM_ASCII)' },
  { value: 'STRING_TO_INTEGER', label: '文本 → 整数 (STRING_TO_INTEGER)' },
  { value: 'STRING_TO_DECIMAL', label: '文本 → 小数 (STRING_TO_DECIMAL)' },
  { value: 'STRING_TO_BOOLEAN', label: '文本 → 布尔 (STRING_TO_BOOLEAN)' },
  { value: 'INTEGER_TO_DECIMAL', label: '整数 → 小数 (INTEGER_TO_DECIMAL)' },
  { value: 'DECIMAL_TO_INTEGER', label: '小数 → 整数 (DECIMAL_TO_INTEGER)' },
  { value: 'INTEGER_TO_STRING', label: '整数 → 文本 (INTEGER_TO_STRING)' },
  { value: 'DECIMAL_TO_STRING', label: '小数 → 文本 (DECIMAL_TO_STRING)' },
  { value: 'BOOLEAN_TO_STRING', label: '布尔 → 文本 (BOOLEAN_TO_STRING)' },
  { value: 'DICTIONARY', label: '字典枚举映射 (DICTIONARY)' },
  { value: 'CONSTANT', label: '固定常量填充 (CONSTANT)' },
];

async function load() {
  loading.value = true;
  try {
    const [dsCat, modelList, bindingList] = await Promise.all([
      props.client.listDataSources(),
      props.client.listModels(),
      props.client.listMappings(),
    ]);
    datasources.value = dsCat.datasources;
    models.value = modelList;
    bindings.value = bindingList;
    if (!selectedDsId.value && publishedDatasources.value.length > 0) {
      selectedDsId.value = publishedDatasources.value[0].id;
    }
    if (!selectedModelId.value && publishedModels.value.length > 0) {
      selectedModelId.value = publishedModels.value[0].id;
    }
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '加载映射配置失败' });
  } finally {
    loading.value = false;
  }
}

onMounted(load);

function loadExistingBinding(b: BindingView) {
  const targetModel = publishedModels.value.find((m) => m.id === b.modelId)
    ?? models.value.find((m) => m.id === b.modelId);
  if (!targetModel) {
    emit('notify', { kind: 'error', text: '目标业务模型不存在或未授权。' });
    return;
  }
  suppressSelectionReset = true;
  selectedDsId.value = b.datasourceId;
  selectedModelId.value = b.modelId;
  sourceFields.value = b.sourceFields.map((sf) => ({ ...sf }));
  previewReport.value = null;

  const ruleMap = new Map(b.rules.map((r) => [r.targetField, r]));
  editableRules.value = targetModel.fields.map((tf) => {
    const existing = ruleMap.get(tf.name);
    const dictEntries = existing ? Object.entries(existing.dictionary ?? {}) : [];
    return {
      targetField: tf.name,
      targetType: tf.type,
      required: tf.required,
      nullable: tf.nullable,
      sourceField: existing?.sourceField ?? b.sourceFields[0]?.name ?? '',
      operation: existing?.operation ?? 'COPY',
      onMissing: existing?.onMissing ?? (tf.required ? 'ERROR' : 'OMIT'),
      onNull: existing?.onNull ?? (tf.nullable ? 'NULL' : 'ERROR'),
      defaultValue: existing?.defaultValue ?? '',
      constantValue: existing?.constantValue ?? '',
      dictPairs:
        dictEntries.length > 0
          ? dictEntries.map(([key, value]) => ({ key, value }))
          : [{ key: '', value: '' }],
    };
  });
  setTimeout(() => {
    suppressSelectionReset = false;
  }, 0);
}

function inferOperation(srcType: string | undefined, tgtType: string): MappingOp {
  if (!srcType || srcType === tgtType) return 'COPY';
  if (srcType === 'STRING' && tgtType === 'INTEGER') return 'STRING_TO_INTEGER';
  if (srcType === 'STRING' && tgtType === 'DECIMAL') return 'STRING_TO_DECIMAL';
  if (srcType === 'STRING' && tgtType === 'BOOLEAN') return 'STRING_TO_BOOLEAN';
  if (srcType === 'INTEGER' && tgtType === 'DECIMAL') return 'INTEGER_TO_DECIMAL';
  if (srcType === 'DECIMAL' && tgtType === 'INTEGER') return 'DECIMAL_TO_INTEGER';
  if (srcType === 'INTEGER' && tgtType === 'STRING') return 'INTEGER_TO_STRING';
  if (srcType === 'DECIMAL' && tgtType === 'STRING') return 'DECIMAL_TO_STRING';
  if (srcType === 'BOOLEAN' && tgtType === 'STRING') return 'BOOLEAN_TO_STRING';
  return 'COPY';
}

async function discoverAndAutoMatch() {
  if (!selectedDsId.value || !activeModel.value) {
    emit('notify', { kind: 'error', text: '请先选择一个已发布的数据源和目标业务模型。' });
    return;
  }
  busy.value = true;
  previewReport.value = null;
  try {
    const disc = await props.client.discoverDataSource(selectedDsId.value);
    const firstShape = disc.shapes[0];
    if (!firstShape) {
      throw new Error('当前数据源观测为空，请确认源表或接口包含样本记录。');
    }
    const hints: SourceFieldHint[] = firstShape.fields.map((f) => {
      const nonNull = f.observedTypes.filter((t) => t !== 'NULL');
      const resolvedType = nonNull[0] ?? 'STRING';
      return {
        name: f.name,
        type: resolvedType,
        required: f.missing === 0,
        nullable: f.explicitNull > 0 || nonNull.length === 0,
      };
    });
    sourceFields.value = hints;

    const hintMap = new Map(hints.map((h) => [h.name.toLowerCase(), h]));
    editableRules.value = activeModel.value.fields.map((tf) => {
      const exact = hintMap.get(tf.name.toLowerCase()) ?? hints[0];
      return {
        targetField: tf.name,
        targetType: tf.type,
        required: tf.required,
        nullable: tf.nullable,
        sourceField: exact ? exact.name : '',
        operation: inferOperation(exact?.type, tf.type),
        onMissing: tf.required ? 'ERROR' : 'OMIT',
        onNull: tf.nullable ? 'NULL' : 'ERROR',
        defaultValue: '',
        constantValue: '',
        dictPairs: [{ key: '', value: '' }],
      };
    });

    const ds = publishedDatasources.value.find((d) => d.id === selectedDsId.value);
    if (ds && !pipelineTitle.value) {
      pipelineTitle.value = `${ds.title} → ${activeModel.value.title}`;
    }
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '读取源字段失败' });
  } finally {
    busy.value = false;
  }
}

function addDictPair(rule: EditableRule) {
  rule.dictPairs.push({ key: '', value: '' });
}

function removeDictPair(rule: EditableRule, idx: number) {
  if (rule.dictPairs.length <= 1) return;
  rule.dictPairs.splice(idx, 1);
}

function buildRulesPayload(): VisualMappingRule[] {
  return editableRules.value.map((r) => {
    const dict: Record<string, string> = {};
    if (r.operation === 'DICTIONARY') {
      for (const pair of r.dictPairs) {
        const k = pair.key.trim();
        if (k) dict[k] = pair.value.trim();
      }
    }
    const usesDefault = r.onMissing === 'DEFAULT' || r.onNull === 'DEFAULT';
    return {
      targetField: r.targetField,
      sourceField: r.operation === 'CONSTANT' ? null : r.sourceField,
      operation: r.operation,
      onMissing: r.operation === 'CONSTANT' ? 'ERROR' : r.onMissing,
      onNull: r.operation === 'CONSTANT' ? 'ERROR' : r.onNull,
      defaultValue: usesDefault ? r.defaultValue : null,
      constantValue: r.operation === 'CONSTANT' ? r.constantValue : null,
      dictionary: r.operation === 'DICTIONARY' ? dict : {},
    };
  });
}

async function runPreview() {
  if (!selectedDsId.value || !selectedModelId.value || editableRules.value.length === 0) return;
  busy.value = true;
  previewReport.value = null;
  try {
    previewReport.value = await props.client.previewMapping({
      datasourceId: selectedDsId.value,
      modelId: selectedModelId.value,
      sourceFields: sourceFields.value,
      rules: buildRulesPayload(),
    });
    emit('notify', {
      kind: 'ok',
      text: `在线预览通过：成功验证并转换 ${previewReport.value.mappedRows} 条记录。`,
    });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '映射预览校验未通过' });
  } finally {
    busy.value = false;
  }
}

async function runAssemble() {
  if (!selectedDsId.value || !selectedModelId.value || editableRules.value.length === 0) return;
  busy.value = true;
  try {
    const res = await props.client.assembleMapping({
      datasourceId: selectedDsId.value,
      modelId: selectedModelId.value,
      sourceFields: sourceFields.value,
      rules: buildRulesPayload(),
      pipelineTitle: pipelineTitle.value.trim(),
      pipelineDescription: '由可视化映射工作台自动装配',
      autoPublishPipeline: autoPublish.value,
    });
    await load();
    emit('notify', {
      kind: 'ok',
      text: `已发布映射通道「${res.binding.id}」并装配管道「${res.pipeline.latest.title}」。`,
    });
    emit('assembled', res.pipeline);
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '发布映射并生成管道失败' });
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <div class="stack-md">
    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <ArrowRightLeft :size="16" />
          <span>可视化字段映射与管道装配</span>
        </h2>
        <button class="btn btn-sm" type="button" :disabled="loading || busy" @click="load">
          <RefreshCw :size="14" />
          <span>刷新目录</span>
        </button>
      </div>

      <div class="panel-body stack-md">
        <div class="meta-grid">
          <div class="field">
            <label class="field-label" for="map-ds-select">1. 选择已发布数据源</label>
            <select id="map-ds-select" v-model="selectedDsId" class="select" :disabled="busy">
              <option value="">请选择数据源</option>
              <option v-for="ds in publishedDatasources" :key="ds.id" :value="ds.id">
                {{ ds.title }} ({{ ds.id }} · {{ ds.kind }})
              </option>
            </select>
          </div>

          <div class="field">
            <label class="field-label" for="map-model-select">2. 选择已发布目标业务模型</label>
            <select id="map-model-select" v-model="selectedModelId" class="select" :disabled="busy">
              <option value="">请选择业务模型</option>
              <option v-for="m in publishedModels" :key="m.id" :value="m.id">
                {{ m.title }} ({{ m.id }})
              </option>
            </select>
          </div>

          <div class="field">
            <label class="field-label" for="map-pipeline-title">3. 生成管道名称</label>
            <input
              id="map-pipeline-title"
              v-model="pipelineTitle"
              class="input"
              placeholder="默认按数据源 → 模型自动命名"
              :disabled="busy"
            />
          </div>
        </div>

        <div class="action-row">
          <button
            id="btn-load-source-fields"
            class="btn btn-primary btn-sm"
            type="button"
            :disabled="busy || !selectedDsId || !selectedModelId"
            @click="discoverAndAutoMatch"
          >
            <Sparkles :size="14" />
            <span>读取源字段并智能匹配</span>
          </button>
          <span class="field-hint">自动读取真实源结构并按字段名/类型生成可视化映射表单，无需手写 JSON。</span>
        </div>

        <div v-if="editableRules.length > 0" class="stack-md">
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>目标模型字段</th>
                  <th>源字段</th>
                  <th>转换规则</th>
                  <th>转换参数（常量 / 字典）</th>
                  <th>缺失 / NULL 策略</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="rule in editableRules" :key="rule.targetField" :data-target-field="rule.targetField">
                  <td>
                    <div class="mono"><strong>{{ rule.targetField }}</strong></div>
                    <div class="field-hint">
                      {{ rule.targetType }} · {{ rule.required ? '必填' : '可选' }} ·
                      {{ rule.nullable ? '可空' : '非空' }}
                    </div>
                  </td>

                  <td>
                    <select
                      v-if="rule.operation !== 'CONSTANT'"
                      v-model="rule.sourceField"
                      class="select rule-source-select"
                      :disabled="busy"
                    >
                      <option v-for="sf in sourceFields" :key="sf.name" :value="sf.name">
                        {{ sf.name }} ({{ sf.type }})
                      </option>
                    </select>
                    <span v-else class="field-hint">无需源字段</span>
                  </td>

                  <td>
                    <select v-model="rule.operation" class="select rule-op-select" :disabled="busy">
                      <option v-for="op in opOptions" :key="op.value" :value="op.value">{{ op.label }}</option>
                    </select>
                  </td>

                  <td>
                    <div v-if="rule.operation === 'CONSTANT'">
                      <input
                        v-model="rule.constantValue"
                        class="input rule-const-input"
                        placeholder="输入固定常量值"
                        :disabled="busy"
                      />
                    </div>
                    <div v-else-if="rule.operation === 'DICTIONARY'" class="stack-sm">
                      <div v-for="(pair, pIdx) in rule.dictPairs" :key="pIdx" class="action-row">
                        <input
                          v-model="pair.key"
                          class="input dict-key-input"
                          placeholder="源值"
                          :disabled="busy"
                        />
                        <input
                          v-model="pair.value"
                          class="input dict-val-input"
                          placeholder="目标值"
                          :disabled="busy"
                        />
                        <button
                          class="btn btn-ghost btn-sm"
                          type="button"
                          :disabled="busy || rule.dictPairs.length <= 1"
                          @click="removeDictPair(rule, pIdx)"
                        >
                          <Trash2 :size="13" />
                        </button>
                      </div>
                      <button class="btn btn-sm add-dict-btn" type="button" :disabled="busy" @click="addDictPair(rule)">
                        <Plus :size="12" />
                        <span>添加枚举项</span>
                      </button>
                    </div>
                    <span v-else class="field-hint">—</span>
                  </td>

                  <td>
                    <div v-if="rule.operation !== 'CONSTANT'" class="stack-sm">
                      <div class="action-row">
                        <select v-model="rule.onMissing" class="select" :disabled="busy" aria-label="缺失策略">
                          <option value="ERROR">缺失报错</option>
                          <option value="OMIT">缺失省略</option>
                          <option value="NULL">缺失置 NULL</option>
                          <option value="DEFAULT">缺失用默认值</option>
                        </select>
                        <select v-model="rule.onNull" class="select" :disabled="busy" aria-label="空值策略">
                          <option value="ERROR">空值报错</option>
                          <option value="NULL">保留 NULL</option>
                          <option value="OMIT">空值省略</option>
                          <option value="DEFAULT">空值用默认值</option>
                        </select>
                      </div>
                      <input
                        v-if="rule.onMissing === 'DEFAULT' || rule.onNull === 'DEFAULT'"
                        v-model="rule.defaultValue"
                        class="input"
                        placeholder="输入默认值"
                        :disabled="busy"
                      />
                    </div>
                    <span v-else class="field-hint">—</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div class="action-row">
            <button id="btn-preview-mapping" class="btn" type="button" :disabled="busy" @click="runPreview">
              <Eye :size="14" />
              <span>在线预览转换结果</span>
            </button>
            <button
              v-if="canAdmin"
              id="btn-assemble-mapping"
              class="btn btn-primary"
              type="button"
              :disabled="busy"
              @click="runAssemble"
            >
              <Rocket :size="14" />
              <span>发布映射并生成可执行管道</span>
            </button>
          </div>
        </div>
      </div>
    </div>

    <div v-if="previewReport" class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <Eye :size="16" />
          <span>转换预览样本（共转换 {{ previewReport.mappedRows }} / {{ previewReport.sourceRows }} 条）</span>
        </h2>
      </div>
      <div class="panel-body">
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>记录主键</th>
                <th>转换后标准模型字段值</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in previewReport.sampleRows" :key="row.recordId">
                <td class="mono"><strong>{{ row.recordId }}</strong></td>
                <td class="mono">{{ JSON.stringify(row.fields) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">已发布的映射通道（{{ bindings.length }}）</h2>
      </div>
      <div class="panel-body">
        <p v-if="bindings.length === 0" class="field-hint">尚未装配映射通道。</p>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>通道标识</th>
                <th>数据源 / 范围</th>
                <th>目标业务模型</th>
                <th>规则数</th>
                <th>版本</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="b in bindings" :key="b.id">
                <td class="mono">{{ b.id }}</td>
                <td class="mono">{{ b.datasourceId }} / {{ b.scopeKey }} ({{ b.accessMode }})</td>
                <td class="mono">{{ b.modelId }}</td>
                <td>{{ b.rules.length }} 项字段映射</td>
                <td>v{{ b.revision }}</td>
                <td>
                  <button class="btn btn-sm" type="button" :disabled="busy" @click="loadExistingBinding(b)">
                    <Edit3 :size="13" />
                    <span>加载编辑</span>
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>
  </div>
</template>
