<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { FolderSearch, Link2, RefreshCw, Search } from 'lucide-vue-next';
import { isAbortError, type SessionClient } from '../api/client';
import type {
  CanonicalRecordDetail,
  CanonicalRecordSummary,
  ModelCatalogEntry,
  TypedCell,
} from '../types';

const PAGE_SIZE = 50;

const props = defineProps<{
  client: SessionClient;
}>();

const emit = defineEmits<{
  (e: 'notify', payload: { kind: 'ok' | 'error'; text: string }): void;
}>();

const catalog = ref<ModelCatalogEntry[]>([]);
const selectedModelId = ref('');
const searchText = ref('');
const records = ref<CanonicalRecordSummary[]>([]);
const hasMore = ref(false);
const loadingMore = ref(false);
const selectedDetail = ref<CanonicalRecordDetail | null>(null);
const loading = ref(false);
const detailLoading = ref(false);

let recordsSeq = 0;
let detailSeq = 0;

async function loadCatalog() {
  loading.value = true;
  try {
    const entries = await props.client.listDataModels();
    catalog.value = entries;
    const stillValid = entries.some((m) => m.modelId === selectedModelId.value);
    if (!stillValid) {
      selectedModelId.value = entries[0]?.modelId ?? '';
    }
    if (selectedModelId.value) {
      await loadRecords();
    } else {
      records.value = [];
      hasMore.value = false;
      selectedDetail.value = null;
    }
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '读取数据服务目录失败' });
  } finally {
    loading.value = false;
  }
}

onMounted(loadCatalog);

async function loadRecords() {
  if (!selectedModelId.value) return;
  const seq = ++recordsSeq;
  loading.value = true;
  selectedDetail.value = null;
  try {
    const batch = await props.client.queryRecords(
      selectedModelId.value,
      searchText.value.trim(),
      undefined,
      PAGE_SIZE,
    );
    if (seq !== recordsSeq) return;
    records.value = batch;
    hasMore.value = batch.length >= PAGE_SIZE;
    if (batch.length > 0) {
      await inspectRecord(batch[0]);
    }
  } catch (err) {
    if (seq !== recordsSeq || isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '查询标准业务数据失败' });
  } finally {
    if (seq === recordsSeq) {
      loading.value = false;
    }
  }
}

async function loadMoreRecords() {
  if (!selectedModelId.value || records.value.length === 0 || loadingMore.value) return;
  const seq = recordsSeq;
  const last = records.value[records.value.length - 1];
  loadingMore.value = true;
  try {
    const nextBatch = await props.client.queryRecords(
      selectedModelId.value,
      searchText.value.trim(),
      last.recordId,
      PAGE_SIZE,
      last.sourceId,
      last.scopeKey,
    );
    if (seq !== recordsSeq) return;
    records.value = [...records.value, ...nextBatch];
    hasMore.value = nextBatch.length >= PAGE_SIZE;
  } catch (err) {
    if (seq !== recordsSeq || isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '加载更多记录失败' });
  } finally {
    if (seq === recordsSeq) {
      loadingMore.value = false;
    }
  }
}

async function inspectRecord(rec: CanonicalRecordSummary) {
  const seq = ++detailSeq;
  detailLoading.value = true;
  try {
    const detail = await props.client.getRecordDetail(
      rec.modelId,
      rec.recordId,
      rec.sourceId,
      rec.scopeKey,
    );
    if (seq !== detailSeq) return;
    selectedDetail.value = detail;
  } catch (err) {
    if (seq !== detailSeq || isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '读取关联业务详情失败' });
  } finally {
    if (seq === detailSeq) {
      detailLoading.value = false;
    }
  }
}

function displayCell(cell?: TypedCell): string {
  if (!cell || cell.value === null || cell.value === undefined) return 'NULL';
  return String(cell.value);
}

function previewInlineFields(fields: Record<string, TypedCell>): string {
  return Object.entries(fields)
    .slice(0, 3)
    .map(([k, v]) => `${k}=${displayCell(v)}`)
    .join(' · ');
}

function formatRecordApiEndpoint(detail: CanonicalRecordDetail): string {
  return `GET /api/data/models/${encodeURIComponent(detail.modelId)}/record?recordId=${encodeURIComponent(detail.recordId)}`;
}
</script>

<template>
  <div class="stack-md">
    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <FolderSearch :size="16" />
          <span>标准业务数据与跨系统关联浏览器</span>
        </h2>
        <button class="btn btn-sm" type="button" :disabled="loading" @click="loadCatalog">
          <RefreshCw :size="14" />
          <span>刷新数据</span>
        </button>
      </div>

      <div class="panel-body stack-sm">
        <div class="meta-grid">
          <div class="field">
            <label class="field-label" for="browser-model-select">选择标准业务模型</label>
            <select
              id="browser-model-select"
              v-model="selectedModelId"
              class="select"
              :disabled="loading"
              @change="loadRecords"
            >
              <option v-if="catalog.length === 0" value="">暂无已发布业务模型</option>
              <option v-for="m in catalog" :key="m.modelId" :value="m.modelId">
                {{ m.title }} ({{ m.modelId }} · {{ m.authorizedRecordCount }} 条记录)
              </option>
            </select>
          </div>

          <div class="field">
            <label class="field-label" for="browser-search-input">关键字检索（主键或字段值）</label>
            <div class="action-row">
              <input
                id="browser-search-input"
                v-model="searchText"
                class="input"
                placeholder="输入记录主键、编码或字段值关键字..."
                @keyup.enter="loadRecords"
              />
              <button id="btn-search-records" class="btn btn-primary btn-sm" type="button" :disabled="loading" @click="loadRecords">
                <Search :size="14" />
                <span>查询</span>
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div class="split-grid">
      <section class="panel" aria-label="标准业务记录列表">
        <div class="panel-header">
          <h2 class="panel-title">标准实体记录（{{ records.length }}）</h2>
        </div>
        <div v-if="records.length === 0" class="empty-state">
          <h3>暂无已同步记录</h3>
          <p>请先运行对应的数据集成管道，采集并转换后的数据会自动出现在此标准数据层。</p>
        </div>
        <template v-else>
          <ul class="pipeline-items">
            <li v-for="rec in records" :key="`${rec.sourceId}-${rec.scopeKey}-${rec.recordId}`">
              <button
                class="pipeline-item-btn"
                :class="{
                  selected:
                    selectedDetail?.recordId === rec.recordId &&
                    selectedDetail?.sourceId === rec.sourceId &&
                    selectedDetail?.scopeKey === rec.scopeKey,
                }"
                type="button"
                @click="inspectRecord(rec)"
              >
                <div class="pipeline-item-top">
                  <span class="pipeline-item-title mono">{{ rec.recordId }}</span>
                  <span class="badge" :class="rec.linkedCount > 0 ? 'badge-ok' : 'badge-neutral'">
                    {{ rec.linkedCount }} 条跨系统关联
                  </span>
                </div>
                <div class="pipeline-item-route">{{ previewInlineFields(rec.fields) }}</div>
                <div class="pipeline-item-meta">
                  <span class="badge badge-neutral mono">{{ rec.sourceId }} / {{ rec.scopeKey }}</span>
                  <span>批次 #{{ rec.sequenceNo }}</span>
                </div>
              </button>
            </li>
          </ul>
          <div v-if="hasMore" class="panel-body">
            <button class="btn btn-sm" type="button" :disabled="loadingMore" @click="loadMoreRecords">
              {{ loadingMore ? '加载中...' : '加载更多记录' }}
            </button>
          </div>
        </template>
      </section>

      <section class="panel" aria-label="单实体跨系统关联与血缘详情">
        <div class="panel-header">
          <h2 class="panel-title">
            <span>{{ selectedDetail ? `${selectedDetail.modelTitle}：${selectedDetail.recordId}` : '业务对象详情' }}</span>
          </h2>
        </div>

        <div class="panel-body stack-md">
          <div v-if="detailLoading" class="empty-state">
            <p>正在加载记录与关联图谱...</p>
          </div>
          <div v-else-if="!selectedDetail" class="empty-state">
            <p>点击左侧任一标准记录查看完整属性、跨系统关联对象与开放 API 地址。</p>
          </div>
          <template v-else>
            <div>
              <div class="field-label">标准模型字段属性</div>
              <div class="table-wrap">
                <table class="data-table">
                  <thead>
                    <tr>
                      <th>字段名</th>
                      <th>强类型</th>
                      <th>当前标准值</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(cell, fname) in selectedDetail.fields" :key="fname">
                      <td class="mono"><strong>{{ fname }}</strong></td>
                      <td><span class="badge badge-neutral mono">{{ cell.type }}</span></td>
                      <td class="mono">{{ displayCell(cell) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <div class="stack-sm">
              <div class="field-label">
                <Link2 :size="14" />
                <span>跨系统关联业务对象（{{ selectedDetail.associations.length }}）</span>
              </div>
              <p v-if="selectedDetail.associations.length === 0" class="field-hint">
                当前记录暂无已授权可见的跨系统关联对象。
              </p>
              <div v-else class="roadmap-grid">
                <article
                  v-for="(link, idx) in selectedDetail.associations"
                  :key="`${link.ruleId}-${link.linkedRecordId}-${idx}`"
                  class="roadmap-card"
                >
                  <div class="pipeline-item-top">
                    <span class="badge badge-brand">{{ link.ruleTitle }}</span>
                    <span class="badge badge-neutral mono">{{ link.linkedSourceId }} / {{ link.linkedModelId }}</span>
                  </div>
                  <h3 class="mono">{{ link.linkedRecordId }}</h3>
                  <div class="stack-sm">
                    <div v-for="(lcell, lkey) in link.fields" :key="lkey" class="field-hint mono">
                      <strong>{{ lkey }}</strong>: {{ displayCell(lcell) }}
                    </div>
                  </div>
                </article>
              </div>
            </div>

            <div class="meta-grid">
              <div>
                <div class="meta-item-label">来源系统 / 范围</div>
                <div class="meta-item-value mono">{{ selectedDetail.sourceId }} / {{ selectedDetail.scopeKey }}</div>
              </div>
              <div>
                <div class="meta-item-label">同步批次序号</div>
                <div class="meta-item-value mono">#{{ selectedDetail.sequenceNo }}</div>
              </div>
              <div>
                <div class="meta-item-label">开放数据服务 REST API</div>
                <div class="meta-item-value mono">
                  {{ formatRecordApiEndpoint(selectedDetail) }}
                </div>
              </div>
            </div>
          </template>
        </div>
      </section>
    </div>
  </div>
</template>
