<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { X } from 'lucide-vue-next';
import type { Pipeline, PipelineDraft, RouteChoice } from '../types';

const props = defineProps<{
  open: boolean;
  busy: boolean;
  routes: RouteChoice[];
  editing: Pipeline | null;
  initialChoiceIndex?: number;
  error: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'submit', payload: { id: string | null; draft: PipelineDraft }): void;
}>();

const selectedChoice = ref<number>(0);
const customScope = ref('');
const title = ref('');
const description = ref('');
const localError = ref('');

const activeChoice = computed<RouteChoice | null>(() => {
  if (props.editing) return null;
  return props.routes[selectedChoice.value] ?? null;
});

const needsScopeInput = computed(() => !props.editing && activeChoice.value?.scope === '*');

watch(
  () => [props.open, props.editing, props.initialChoiceIndex] as const,
  ([isOpen, editingPipeline, idx]) => {
    if (!isOpen) return;
    localError.value = '';
    if (editingPipeline) {
      title.value = editingPipeline.latest.title;
      description.value = editingPipeline.latest.description;
      customScope.value = editingPipeline.route.scope;
    } else {
      const safeIdx = typeof idx === 'number' && idx >= 0 && idx < props.routes.length ? idx : 0;
      selectedChoice.value = safeIdx;
      const choice = props.routes[safeIdx];
      customScope.value = choice && choice.scope !== '*' ? choice.scope : '';
      title.value = '';
      description.value = '';
    }
  },
  { immediate: true },
);

watch(selectedChoice, () => {
  if (!props.editing && activeChoice.value) {
    customScope.value = activeChoice.value.scope === '*' ? '' : activeChoice.value.scope;
  }
});

function formatChoice(c: RouteChoice): string {
  const scopeLabel = c.scope === '*' ? '任意授权范围 (*)' : c.scope;
  return `[${c.engine}] ${c.source} / ${scopeLabel} (${c.mode}) → ${c.target}`;
}

function onSubmit() {
  localError.value = '';
  const trimmedTitle = title.value.trim();
  const trimmedDesc = description.value.trim();
  if (!trimmedTitle || trimmedTitle.length > 120) {
    localError.value = '管道名称不能为空，且长度不能超过 120 个字符。';
    return;
  }
  if (trimmedDesc.length > 1000) {
    localError.value = '管道说明长度不能超过 1000 个字符。';
    return;
  }

  if (props.editing) {
    emit('submit', {
      id: props.editing.id,
      draft: {
        route: props.editing.route,
        title: trimmedTitle,
        description: trimmedDesc,
        expected: props.editing.latest.version,
      },
    });
    return;
  }

  const choice = activeChoice.value;
  if (!choice) {
    localError.value = '当前账号没有可用的已授权路由，请联系管理员先完成连接器或路由授权。';
    return;
  }
  const resolvedScope = choice.scope === '*' ? customScope.value.trim() : choice.scope;
  if (!resolvedScope || resolvedScope === '*' || resolvedScope.length > 256) {
    localError.value = '请填写具体的数据范围（Scope），不能留空或填写通配符 *。';
    return;
  }

  emit('submit', {
    id: null,
    draft: {
      route: {
        engine: choice.engine,
        source: choice.source,
        scope: resolvedScope,
        mode: choice.mode,
        target: choice.target,
      },
      title: trimmedTitle,
      description: trimmedDesc,
      expected: 0,
    },
  });
}
</script>

<template>
  <div v-if="open" class="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="pipeline-modal-title">
    <div class="modal-card">
      <div class="modal-header">
        <h2 id="pipeline-modal-title">
          {{ editing ? `编辑管道草稿（当前版本 v${editing.latest.version}）` : '新建数据集成管道' }}
        </h2>
        <button class="btn btn-ghost btn-sm" type="button" aria-label="关闭窗口" :disabled="busy" @click="emit('close')">
          <X :size="16" />
        </button>
      </div>

      <form @submit.prevent="onSubmit">
        <div class="modal-body">
          <div v-if="localError || error" class="alert alert-error" role="alert">
            <span>{{ localError || error }}</span>
          </div>

          <template v-if="!editing">
            <div class="field">
              <label class="field-label" for="route-select">选择已授权路由</label>
              <select
                id="route-select"
                v-model.number="selectedChoice"
                class="select"
                :disabled="busy || routes.length === 0"
              >
                <option v-if="routes.length === 0" :value="-1">暂无可用路由</option>
                <option v-for="(c, idx) in routes" :key="`${c.engine}-${c.source}-${c.scope}-${c.target}-${idx}`" :value="idx">
                  {{ formatChoice(c) }}
                </option>
              </select>
              <span class="field-hint">仅显示经服务端安全配置与当前账号授权的逻辑路由，前端不接受任意连接地址。</span>
            </div>

            <div v-if="needsScopeInput" class="field">
              <label class="field-label" for="scope-input">数据范围（Scope）</label>
              <input
                id="scope-input"
                v-model="customScope"
                class="input"
                type="text"
                autocomplete="off"
                placeholder="例如：inventory 或 DEMO"
                :disabled="busy"
                required
              />
              <span class="field-hint">该授权允许按范围创建具体管道，请输入规范化的业务范围标识。</span>
            </div>
          </template>

          <div v-else class="meta-grid">
            <div>
              <div class="meta-item-label">执行引擎</div>
              <div class="meta-item-value">{{ editing.route.engine }}</div>
            </div>
            <div>
              <div class="meta-item-label">绑定路由（不可变更）</div>
              <div class="meta-item-value mono">
                {{ editing.route.source }} / {{ editing.route.scope }} ({{ editing.route.mode }}) → {{ editing.route.target }}
              </div>
            </div>
          </div>

          <div class="field">
            <label class="field-label" for="pipeline-title">管道名称</label>
            <input
              id="pipeline-title"
              v-model="title"
              class="input"
              type="text"
              maxlength="120"
              autocomplete="off"
              placeholder="例如：库存主数据同步管道"
              :disabled="busy"
              required
            />
          </div>

          <div class="field">
            <label class="field-label" for="pipeline-desc">业务说明</label>
            <textarea
              id="pipeline-desc"
              v-model="description"
              class="textarea"
              maxlength="1000"
              placeholder="描述该管道的业务用途、上下游系统与变更备注（可选）"
              :disabled="busy"
            />
          </div>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" :disabled="busy" @click="emit('close')">取消</button>
          <button class="btn btn-primary" type="submit" :disabled="busy || (!editing && routes.length === 0)">
            {{ busy ? '正在保存...' : editing ? '保存为新草稿版本' : '创建草稿' }}
          </button>
        </div>
      </form>
    </div>
  </div>
</template>
