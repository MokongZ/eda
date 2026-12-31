<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { Ban, Boxes, CheckCircle2, Plus, RefreshCw, Trash2 } from 'lucide-vue-next';
import { isAbortError, type SessionClient } from '../api/client';
import type { BusinessModelView, ModelFieldDef, Role, ScalarType } from '../types';

const props = defineProps<{
  client: SessionClient;
  roles: Role[];
}>();

const emit = defineEmits<{
  (e: 'notify', payload: { kind: 'ok' | 'error'; text: string }): void;
}>();

const models = ref<BusinessModelView[]>([]);
const loading = ref(false);
const busy = ref(false);

const showForm = ref(false);
const editingModel = ref<BusinessModelView | null>(null);
const modelId = ref('');
const modelTitle = ref('');
const modelDesc = ref('');
const resourceType = ref('');
const fields = ref<ModelFieldDef[]>([]);

const canAdmin = computed(() => props.roles.includes('SOURCE_ADMIN'));
const scalarTypes: ScalarType[] = ['STRING', 'INTEGER', 'DECIMAL', 'BOOLEAN'];

function modelStatusBadge(m: BusinessModelView): { text: string; cls: string } {
  if (m.activeRevision != null && m.action === 'DRAFT') {
    return { text: `已发布 v${m.activeRevision} · 草稿 v${m.revision}`, cls: 'badge-warn' };
  }
  if (m.activeRevision != null) {
    return { text: `已发布 v${m.activeRevision}`, cls: 'badge-ok' };
  }
  if (m.action === 'DISABLED') {
    return { text: `已停用 v${m.revision}`, cls: 'badge-neutral' };
  }
  return { text: `草稿 v${m.revision}`, cls: 'badge-warn' };
}

async function load() {
  loading.value = true;
  try {
    models.value = await props.client.listModels();
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '读取业务模型失败' });
  } finally {
    loading.value = false;
  }
}

onMounted(load);

function openCreate() {
  editingModel.value = null;
  modelId.value = '';
  modelTitle.value = '';
  modelDesc.value = '';
  resourceType.value = '';
  fields.value = [{ name: 'code', type: 'STRING', required: true, nullable: false }];
  showForm.value = true;
}

function openEdit(m: BusinessModelView) {
  editingModel.value = m;
  modelId.value = m.id;
  modelTitle.value = m.title;
  modelDesc.value = m.description;
  resourceType.value = m.resourceType;
  fields.value = m.fields.map((f) => ({ ...f }));
  showForm.value = true;
}

function addField() {
  fields.value.push({ name: '', type: 'STRING', required: false, nullable: true });
}

function removeField(idx: number) {
  if (fields.value.length <= 1) return;
  fields.value.splice(idx, 1);
}

async function saveModel() {
  busy.value = true;
  try {
    const draft = {
      id: modelId.value.trim(),
      title: modelTitle.value.trim(),
      description: modelDesc.value.trim(),
      resourceType: resourceType.value.trim(),
      fields: fields.value.map((f) => ({
        name: f.name.trim(),
        type: f.type,
        required: f.required,
        nullable: f.nullable,
      })),
      expected: editingModel.value ? editingModel.value.revision : 0,
    };
    const saved = editingModel.value
      ? await props.client.updateModel(draft.id, draft)
      : await props.client.createModel(draft);
    showForm.value = false;
    await load();
    emit('notify', { kind: 'ok', text: `已保存业务模型「${saved.title}」草稿 v${saved.revision}。` });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '保存业务模型失败' });
  } finally {
    busy.value = false;
  }
}

async function publishModel(m: BusinessModelView) {
  busy.value = true;
  try {
    const pub = await props.client.publishModel(m.id, m.revision);
    await load();
    emit('notify', { kind: 'ok', text: `业务模型「${pub.title}」已发布（生效版本 v${pub.activeRevision}）。` });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '发布业务模型失败' });
  } finally {
    busy.value = false;
  }
}

async function disableModel(m: BusinessModelView) {
  busy.value = true;
  try {
    const dis = await props.client.disableModel(m.id, m.revision);
    await load();
    emit('notify', { kind: 'ok', text: `业务模型「${dis.title}」已停用（可编辑新草稿后重新发布）。` });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '停用业务模型失败' });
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
          <Boxes :size="16" />
          <span>标准业务模型中心</span>
        </h2>
        <div class="action-row">
          <button class="btn btn-sm" type="button" :disabled="loading || busy" @click="load">
            <RefreshCw :size="14" />
            <span>刷新</span>
          </button>
          <button v-if="canAdmin" id="btn-new-model" class="btn btn-primary btn-sm" type="button" :disabled="busy" @click="openCreate">
            <Plus :size="14" />
            <span>新建业务模型</span>
          </button>
        </div>
      </div>

      <div class="panel-body">
        <div v-if="models.length === 0" class="empty-state">
          <h3>尚未定义标准业务模型</h3>
          <p>在页面定义统一的业务实体结构（如物料编码、设计部件或订单对象），即可将异构源数据映射并关联到标准层。</p>
        </div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>模型 ID / 名称</th>
                <th>实体类型</th>
                <th>字段结构</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="m in models" :key="m.id">
                <td>
                  <div><strong>{{ m.title }}</strong></div>
                  <div class="field-hint mono">{{ m.id }} ({{ m.containerKey }})</div>
                </td>
                <td class="mono">{{ m.resourceType }}</td>
                <td>
                  <div class="action-row">
                    <span v-for="f in m.fields" :key="f.name" class="badge badge-neutral mono">
                      {{ f.name }}: {{ f.type }}{{ f.required ? '*' : '' }}
                    </span>
                  </div>
                </td>
                <td>
                  <span class="badge" :class="modelStatusBadge(m).cls">
                    {{ modelStatusBadge(m).text }}
                  </span>
                </td>
                <td>
                  <div class="action-row">
                    <button
                      v-if="canAdmin && m.action === 'DRAFT'"
                      class="btn btn-primary btn-sm"
                      type="button"
                      :disabled="busy"
                      @click="publishModel(m)"
                    >
                      <CheckCircle2 :size="13" />
                      <span>发布</span>
                    </button>
                    <button
                      v-if="canAdmin && m.activeRevision != null"
                      class="btn btn-danger btn-sm"
                      type="button"
                      :disabled="busy"
                      @click="disableModel(m)"
                    >
                      <Ban :size="13" />
                      <span>停用</span>
                    </button>
                    <button v-if="canAdmin" class="btn btn-sm" type="button" :disabled="busy" @click="openEdit(m)">
                      编辑字段
                    </button>
                  </div>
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
          <h2>{{ editingModel ? `编辑业务模型：${editingModel.title}` : '新建标准业务模型' }}</h2>
          <button class="btn btn-ghost btn-sm" type="button" :disabled="busy" @click="showForm = false">关闭</button>
        </div>
        <form @submit.prevent="saveModel">
          <div class="modal-body stack-sm">
            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="model-id">模型标识（ID）</label>
                <input id="model-id" v-model="modelId" class="input" :disabled="!!editingModel || busy" placeholder="如 material" required />
              </div>
              <div class="field">
                <label class="field-label" for="model-rtype">实体类型名（ResourceType）</label>
                <input id="model-rtype" v-model="resourceType" class="input" :disabled="!!editingModel || busy" placeholder="如 Material" required />
              </div>
            </div>
            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="model-title">业务名称</label>
                <input id="model-title" v-model="modelTitle" class="input" :disabled="busy" placeholder="如 标准主数据模型" required />
              </div>
              <div class="field">
                <label class="field-label" for="model-desc">模型说明</label>
                <input id="model-desc" v-model="modelDesc" class="input" :disabled="busy" />
              </div>
            </div>

            <div class="pipeline-item-top">
              <span class="field-label">字段定义列表</span>
              <button id="btn-add-model-field" class="btn btn-sm" type="button" :disabled="busy" @click="addField">
                <Plus :size="13" />
                <span>添加字段</span>
              </button>
            </div>

            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>字段标识</th>
                    <th>标量类型</th>
                    <th>必填</th>
                    <th>允许 NULL</th>
                    <th>删除</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(f, idx) in fields" :key="idx">
                    <td>
                      <input v-model="f.name" class="input model-field-name" placeholder="字段名" :disabled="busy" required />
                    </td>
                    <td>
                      <select v-model="f.type" class="select model-field-type" :disabled="busy">
                        <option v-for="t in scalarTypes" :key="t" :value="t">{{ t }}</option>
                      </select>
                    </td>
                    <td>
                      <input v-model="f.required" type="checkbox" :disabled="busy" />
                    </td>
                    <td>
                      <input v-model="f.nullable" type="checkbox" :disabled="busy" />
                    </td>
                    <td>
                      <button class="btn btn-ghost btn-sm" type="button" :disabled="busy || fields.length <= 1" @click="removeField(idx)">
                        <Trash2 :size="13" />
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <div class="modal-footer">
            <button class="btn" type="button" :disabled="busy" @click="showForm = false">取消</button>
            <button id="btn-save-model-form" class="btn btn-primary" type="submit" :disabled="busy">
              {{ busy ? '保存中...' : '保存模型草稿' }}
            </button>
          </div>
        </form>
      </div>
    </div>
  </div>
</template>
