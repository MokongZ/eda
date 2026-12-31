<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { Ban, CheckCircle2, Database, PlugZap, Plus, RefreshCw, Search } from 'lucide-vue-next';
import { isAbortError, type SessionClient } from '../api/client';
import type {
  ConnectionTestReport,
  DataSourceDraft,
  DataSourceKind,
  DataSourceView,
  DiscoveryReport,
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
const allowedEndpoints = ref<string[]>([]);
const credentialRefs = ref<string[]>([]);
const datasources = ref<DataSourceView[]>([]);
const discovery = ref<DiscoveryReport | null>(null);
const testReport = ref<ConnectionTestReport | null>(null);

const showForm = ref(false);
const editingDs = ref<DataSourceView | null>(null);

const formId = ref('');
const formScope = ref('');
const formKind = ref<DataSourceKind>('POSTGRES_JDBC');
const formTitle = ref('');
const formDesc = ref('');
const formResourceType = ref('JdbcRecord');

// PG fields
const pgHost = ref('127.0.0.1');
const pgPort = ref(5432);
const pgDb = ref('');
const pgSchema = ref('public');
const pgTable = ref('');
const pgPks = ref('');
const pgUser = ref('');
const pgCred = ref('');

// REST fields
const restScheme = ref<'http' | 'https'>('http');
const restHost = ref('127.0.0.1');
const restPort = ref(8080);
const restPath = ref('/');
const restPointer = ref('');
const restIds = ref('');
const restAuth = ref<'NONE' | 'BEARER'>('NONE');
const restCred = ref('');

const canAdmin = computed(() => props.roles.includes('SOURCE_ADMIN'));
const isObserver = computed(() => props.roles.includes('OBSERVER'));

function canDiscover(ds: DataSourceView): boolean {
  return isObserver.value && (ds.activeRevision != null || (canAdmin.value && ds.action === 'DRAFT'));
}

function dsStatusBadge(ds: DataSourceView): { text: string; cls: string } {
  if (ds.activeRevision != null && ds.action === 'DRAFT') {
    return { text: `已发布 v${ds.activeRevision} · 草稿 v${ds.revision}`, cls: 'badge-warn' };
  }
  if (ds.activeRevision != null) {
    return { text: `已发布 v${ds.activeRevision}`, cls: 'badge-ok' };
  }
  if (ds.action === 'DISABLED') {
    return { text: `已停用 v${ds.revision}`, cls: 'badge-neutral' };
  }
  return { text: `草稿 v${ds.revision}`, cls: 'badge-warn' };
}

async function load() {
  loading.value = true;
  try {
    const cat = await props.client.listDataSources();
    allowedEndpoints.value = cat.allowedEndpoints;
    credentialRefs.value = cat.credentialRefs;
    datasources.value = cat.datasources;
    if (!pgCred.value && cat.credentialRefs.length > 0) {
      pgCred.value = cat.credentialRefs[0];
    }
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '读取数据源目录失败' });
  } finally {
    loading.value = false;
  }
}

onMounted(load);

function openCreate(kind: DataSourceKind) {
  editingDs.value = null;
  testReport.value = null;
  formKind.value = kind;
  formId.value = '';
  formScope.value = '';
  formTitle.value = '';
  formDesc.value = '';
  formResourceType.value = kind === 'POSTGRES_JDBC' ? 'JdbcRecord' : 'RestRecord';
  pgHost.value = '127.0.0.1';
  pgPort.value = 5432;
  pgDb.value = '';
  pgSchema.value = 'public';
  pgTable.value = '';
  pgPks.value = '';
  pgUser.value = '';
  pgCred.value = credentialRefs.value[0] ?? '';
  restScheme.value = 'http';
  restHost.value = '127.0.0.1';
  restPort.value = 8080;
  restPath.value = '/api/items';
  restPointer.value = '';
  restIds.value = 'id';
  restAuth.value = 'NONE';
  restCred.value = '';
  showForm.value = true;
}

function openEdit(ds: DataSourceView) {
  editingDs.value = ds;
  testReport.value = null;
  formId.value = ds.id;
  formScope.value = ds.scopeKey;
  formKind.value = ds.kind;
  formTitle.value = ds.title;
  formDesc.value = ds.description;
  formResourceType.value = ds.resourceType;
  if (ds.postgres) {
    pgHost.value = ds.postgres.host;
    pgPort.value = ds.postgres.port;
    pgDb.value = ds.postgres.database;
    pgSchema.value = ds.postgres.schema;
    pgTable.value = ds.postgres.table;
    pgPks.value = ds.postgres.primaryKeyColumns.join(',');
    pgUser.value = ds.postgres.username;
    pgCred.value = ds.postgres.credentialRef;
  }
  if (ds.rest) {
    restScheme.value = ds.rest.scheme;
    restHost.value = ds.rest.host;
    restPort.value = ds.rest.port;
    restPath.value = ds.rest.path;
    restPointer.value = ds.rest.itemsPointer;
    restIds.value = ds.rest.idFields.join(',');
    restAuth.value = ds.rest.authMode;
    restCred.value = ds.rest.credentialRef ?? '';
  }
  showForm.value = true;
}

function buildDraft(): DataSourceDraft {
  const splitList = (raw: string) =>
    raw
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);

  return {
    id: formId.value.trim(),
    scopeKey: formScope.value.trim(),
    kind: formKind.value,
    title: formTitle.value.trim(),
    description: formDesc.value.trim(),
    resourceType: formResourceType.value.trim(),
    postgres:
      formKind.value === 'POSTGRES_JDBC'
        ? {
            host: pgHost.value.trim(),
            port: Number(pgPort.value),
            database: pgDb.value.trim(),
            schema: pgSchema.value.trim() || 'public',
            table: pgTable.value.trim(),
            primaryKeyColumns: splitList(pgPks.value),
            username: pgUser.value.trim(),
            credentialRef: pgCred.value.trim(),
          }
        : null,
    rest:
      formKind.value === 'REST_JSON'
        ? {
            scheme: restScheme.value,
            host: restHost.value.trim(),
            port: Number(restPort.value),
            path: restPath.value.trim(),
            itemsPointer: restPointer.value.trim(),
            idFields: splitList(restIds.value),
            authMode: restAuth.value,
            credentialRef: restAuth.value === 'BEARER' ? restCred.value.trim() : null,
          }
        : null,
    expected: editingDs.value ? editingDs.value.revision : 0,
  };
}

async function testFormConnection() {
  busy.value = true;
  testReport.value = null;
  try {
    testReport.value = await props.client.testAdhocDataSource(buildDraft());
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '连接测试未通过' });
  } finally {
    busy.value = false;
  }
}

async function saveForm() {
  busy.value = true;
  try {
    const draft = buildDraft();
    const saved = editingDs.value
      ? await props.client.updateDataSource(draft.id, draft)
      : await props.client.createDataSource(draft);
    showForm.value = false;
    await load();
    emit('notify', { kind: 'ok', text: `已保存数据源「${saved.title}」草稿 v${saved.revision}。` });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '保存数据源失败' });
  } finally {
    busy.value = false;
  }
}

async function testSaved(ds: DataSourceView) {
  busy.value = true;
  try {
    const rep = await props.client.testSavedDataSource(ds.id);
    testReport.value = rep;
    emit('notify', {
      kind: 'ok',
      text: `连接正常（${rep.endpointOrContainer}，检测到 ${rep.observedRows} 条记录，${rep.fields.length} 个字段）。`,
    });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '连接测试失败' });
  } finally {
    busy.value = false;
  }
}

async function publishDs(ds: DataSourceView) {
  busy.value = true;
  try {
    const pub = await props.client.publishDataSource(ds.id, ds.revision);
    await load();
    emit('notify', { kind: 'ok', text: `数据源「${pub.title}」已发布（生效版本 v${pub.activeRevision}）。` });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '发布数据源失败' });
  } finally {
    busy.value = false;
  }
}

async function disableDs(ds: DataSourceView) {
  busy.value = true;
  try {
    const dis = await props.client.disableDataSource(ds.id, ds.revision);
    await load();
    emit('notify', { kind: 'ok', text: `数据源「${dis.title}」已停用（可编辑新草稿后重新发布）。` });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '停用数据源失败' });
  } finally {
    busy.value = false;
  }
}

async function discoverDs(ds: DataSourceView) {
  busy.value = true;
  try {
    discovery.value = await props.client.discoverDataSource(ds.id);
    emit('notify', {
      kind: 'ok',
      text: `已完成「${ds.title}」自动元数据发现（共 ${discovery.value.shapes.length} 类结构）。`,
    });
  } catch (err) {
    if (isAbortError(err)) return;
    emit('notify', { kind: 'error', text: err instanceof Error ? err.message : '元数据发现失败' });
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <div class="stack-md">
    <div class="kpi-grid">
      <div class="kpi-card">
        <div class="kpi-label">已登记数据源</div>
        <div class="kpi-value">{{ datasources.length }}</div>
        <div class="kpi-sub">支持 PostgreSQL JDBC 与 REST JSON</div>
      </div>
      <div v-if="canAdmin" class="kpi-card">
        <div class="kpi-label">受控端点白名单</div>
        <div class="kpi-value">{{ allowedEndpoints.length }}</div>
        <div class="kpi-sub mono">{{ allowedEndpoints.join(', ') || '默认全拒（未配置）' }}</div>
      </div>
      <div v-if="canAdmin" class="kpi-card">
        <div class="kpi-label">服务端命名凭据槽</div>
        <div class="kpi-value">{{ credentialRefs.length }}</div>
        <div class="kpi-sub mono">{{ credentialRefs.join(', ') || '可使用环境变量引用' }}</div>
      </div>
    </div>

    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <Database :size="16" />
          <span>外部数据源目录</span>
        </h2>
        <div class="action-row">
          <button class="btn btn-sm" type="button" :disabled="loading || busy" @click="load">
            <RefreshCw :size="14" />
            <span>刷新</span>
          </button>
          <template v-if="canAdmin">
            <button id="btn-new-pg-ds" class="btn btn-primary btn-sm" type="button" :disabled="busy" @click="openCreate('POSTGRES_JDBC')">
              <Plus :size="14" />
              <span>新建 PostgreSQL 数据源</span>
            </button>
            <button id="btn-new-rest-ds" class="btn btn-primary btn-sm" type="button" :disabled="busy" @click="openCreate('REST_JSON')">
              <Plus :size="14" />
              <span>新建 REST API 数据源</span>
            </button>
          </template>
        </div>
      </div>

      <div class="panel-body">
        <div v-if="datasources.length === 0" class="empty-state">
          <h3>尚未配置数据源</h3>
          <p>点击右上角新建 PostgreSQL 数据库表或 REST JSON 接口数据源，测试连接并发布后即可自动发现元数据。</p>
        </div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>数据源 ID / 名称</th>
                <th>类型</th>
                <th>授权范围（Scope）</th>
                <th>目标位置</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="ds in datasources" :key="ds.id">
                <td>
                  <div><strong>{{ ds.title }}</strong></div>
                  <div class="field-hint mono">{{ ds.id }} · {{ ds.resourceType }}</div>
                </td>
                <td>
                  <span class="badge" :class="ds.kind === 'POSTGRES_JDBC' ? 'badge-brand' : 'badge-neutral'">
                    {{ ds.kind }}
                  </span>
                </td>
                <td class="mono">{{ ds.scopeKey }}</td>
                <td class="mono">
                  <span v-if="ds.postgres">
                    {{ ds.postgres.host }}:{{ ds.postgres.port }}/{{ ds.postgres.database }} ({{ ds.postgres.schema }}.{{ ds.postgres.table }})
                  </span>
                  <span v-else-if="ds.rest">
                    {{ ds.rest.scheme }}://{{ ds.rest.host }}:{{ ds.rest.port }}{{ ds.rest.path }}
                  </span>
                </td>
                <td>
                  <span class="badge" :class="dsStatusBadge(ds).cls">
                    {{ dsStatusBadge(ds).text }}
                  </span>
                </td>
                <td>
                  <div class="action-row">
                    <button v-if="canAdmin" class="btn btn-sm" type="button" :disabled="busy" @click="testSaved(ds)">
                      <PlugZap :size="13" />
                      <span>测试连接</span>
                    </button>
                    <button v-if="canDiscover(ds)" class="btn btn-sm" type="button" :disabled="busy" @click="discoverDs(ds)">
                      <Search :size="13" />
                      <span>发现元数据</span>
                    </button>
                    <button
                      v-if="canAdmin && ds.action === 'DRAFT'"
                      class="btn btn-primary btn-sm"
                      type="button"
                      :disabled="busy"
                      @click="publishDs(ds)"
                    >
                      <CheckCircle2 :size="13" />
                      <span>发布</span>
                    </button>
                    <button
                      v-if="canAdmin && ds.activeRevision != null"
                      class="btn btn-danger btn-sm"
                      type="button"
                      :disabled="busy"
                      @click="disableDs(ds)"
                    >
                      <Ban :size="13" />
                      <span>停用</span>
                    </button>
                    <button v-if="canAdmin" class="btn btn-sm" type="button" :disabled="busy" @click="openEdit(ds)">
                      编辑
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <div v-if="discovery" class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <Search :size="16" />
          <span>自动元数据发现结果：{{ discovery.sourceId }}（{{ discovery.scopeKey }}）</span>
        </h2>
      </div>
      <div class="panel-body stack-md">
        <div v-for="s in discovery.shapes" :key="`${s.shape.container}-${s.shape.resourceType}`" class="stack-sm">
          <div class="field-label">
            容器：<code class="mono">{{ s.shape.container }}</code> · 资源类型：<code class="mono">{{ s.shape.resourceType }}</code> ·
            采样记录数：<strong>{{ s.records }}</strong>
          </div>
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>字段名</th>
                  <th>观测标量类型</th>
                  <th>存在记录数</th>
                  <th>显式 NULL 数</th>
                  <th>缺失记录数</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="f in s.fields" :key="f.name">
                  <td class="mono">{{ f.name }}</td>
                  <td>
                    <span v-for="t in f.observedTypes" :key="t" class="badge badge-brand">{{ t }}</span>
                  </td>
                  <td>{{ f.present }}</td>
                  <td>{{ f.explicitNull }}</td>
                  <td>{{ f.missing }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>

    <!-- Create / Edit Modal -->
    <div v-if="showForm" class="modal-backdrop" role="dialog" aria-modal="true">
      <div class="modal-card">
        <div class="modal-header">
          <h2>{{ editingDs ? `编辑数据源：${editingDs.title}` : `新建 ${formKind} 数据源` }}</h2>
          <button class="btn btn-ghost btn-sm" type="button" :disabled="busy" @click="showForm = false">关闭</button>
        </div>
        <form @submit.prevent="saveForm">
          <div class="modal-body">
            <div v-if="testReport" class="alert alert-ok" role="status">
              <span>
                连接测试成功：{{ testReport.endpointOrContainer }}（共 {{ testReport.observedRows }} 行，字段：{{ testReport.fields.join(', ') }}）
              </span>
            </div>

            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="ds-id">逻辑数据源 ID</label>
                <input id="ds-id" v-model="formId" class="input" :disabled="!!editingDs || busy" placeholder="如 pg-primary" required />
              </div>
              <div class="field">
                <label class="field-label" for="ds-scope">授权范围（Scope）</label>
                <input id="ds-scope" v-model="formScope" class="input" :disabled="!!editingDs || busy" placeholder="如 domain_a" required />
              </div>
            </div>

            <div class="meta-grid">
              <div class="field">
                <label class="field-label" for="ds-title">显示名称</label>
                <input id="ds-title" v-model="formTitle" class="input" :disabled="busy" placeholder="如 主数据关系库" required />
              </div>
              <div class="field">
                <label class="field-label" for="ds-rtype">源对象标识（ResourceType）</label>
                <input id="ds-rtype" v-model="formResourceType" class="input" :disabled="busy" required />
              </div>
            </div>

            <template v-if="formKind === 'POSTGRES_JDBC'">
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="pg-host">主机（Host）</label>
                  <input id="pg-host" v-model="pgHost" class="input" :disabled="busy" required />
                </div>
                <div class="field">
                  <label class="field-label" for="pg-port">端口（Port）</label>
                  <input id="pg-port" v-model.number="pgPort" class="input" type="number" :disabled="busy" required />
                </div>
              </div>
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="pg-db">数据库名（Database）</label>
                  <input id="pg-db" v-model="pgDb" class="input" :disabled="busy" required />
                </div>
                <div class="field">
                  <label class="field-label" for="pg-schema">Schema</label>
                  <input id="pg-schema" v-model="pgSchema" class="input" :disabled="busy" required />
                </div>
              </div>
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="pg-table">表名（Table）</label>
                  <input id="pg-table" v-model="pgTable" class="input" :disabled="busy" placeholder="如 catalog_items" required />
                </div>
                <div class="field">
                  <label class="field-label" for="pg-pks">主键列（逗号分隔）</label>
                  <input id="pg-pks" v-model="pgPks" class="input" :disabled="busy" placeholder="如 item_code" required />
                </div>
              </div>
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="pg-user">只读账号（Username）</label>
                  <input id="pg-user" v-model="pgUser" class="input" :disabled="busy" required />
                </div>
                <div class="field">
                  <label class="field-label" for="pg-cred">服务端凭据引用（CredentialRef）</label>
                  <input
                    id="pg-cred"
                    v-model="pgCred"
                    class="input"
                    list="cred-ref-list"
                    :disabled="busy"
                    placeholder="如 PRIMARY_DB_PASSWORD"
                    required
                  />
                </div>
              </div>
            </template>

            <template v-else>
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="rest-scheme">协议</label>
                  <select id="rest-scheme" v-model="restScheme" class="select" :disabled="busy">
                    <option value="http">http（仅限受控本地回环）</option>
                    <option value="https">https</option>
                  </select>
                </div>
                <div class="field">
                  <label class="field-label" for="rest-host">主机（Host）</label>
                  <input id="rest-host" v-model="restHost" class="input" :disabled="busy" required />
                </div>
                <div class="field">
                  <label class="field-label" for="rest-port">端口（Port）</label>
                  <input id="rest-port" v-model.number="restPort" class="input" type="number" :disabled="busy" required />
                </div>
              </div>
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="rest-path">接口路径（Path）</label>
                  <input id="rest-path" v-model="restPath" class="input" :disabled="busy" placeholder="/api/v1/components" required />
                </div>
                <div class="field">
                  <label class="field-label" for="rest-ptr">列表 JSON Pointer（根数组留空）</label>
                  <input id="rest-ptr" v-model="restPointer" class="input" :disabled="busy" placeholder="如 /items" />
                </div>
              </div>
              <div class="meta-grid">
                <div class="field">
                  <label class="field-label" for="rest-ids">唯一标识字段（逗号分隔）</label>
                  <input id="rest-ids" v-model="restIds" class="input" :disabled="busy" placeholder="如 component_no" required />
                </div>
                <div class="field">
                  <label class="field-label" for="rest-auth">认证模式</label>
                  <select id="rest-auth" v-model="restAuth" class="select" :disabled="busy">
                    <option value="NONE">无认证（NONE）</option>
                    <option value="BEARER">Bearer Token 引用</option>
                  </select>
                </div>
              </div>
              <div v-if="restAuth === 'BEARER'" class="field">
                <label class="field-label" for="rest-cred">服务端凭据引用（CredentialRef）</label>
                <input id="rest-cred" v-model="restCred" class="input" list="cred-ref-list" :disabled="busy" placeholder="如 EXT_API_TOKEN" required />
              </div>
            </template>

            <datalist id="cred-ref-list">
              <option v-for="c in credentialRefs" :key="c" :value="c" />
            </datalist>

            <div class="field">
              <label class="field-label" for="ds-desc">备注说明</label>
              <input id="ds-desc" v-model="formDesc" class="input" :disabled="busy" />
            </div>
          </div>

          <div class="modal-footer">
            <button id="btn-test-ds-form" class="btn" type="button" :disabled="busy" @click="testFormConnection">
              <PlugZap :size="14" />
              <span>测试连接</span>
            </button>
            <button id="btn-save-ds-form" class="btn btn-primary" type="submit" :disabled="busy">
              {{ busy ? '处理中...' : '保存数据源草稿' }}
            </button>
          </div>
        </form>
      </div>
    </div>
  </div>
</template>
