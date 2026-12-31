<script setup lang="ts">
import { computed } from 'vue';
import { Cable, Plus } from 'lucide-vue-next';
import type { Role, RouteChoice } from '../types';

const props = defineProps<{
  routes: RouteChoice[];
  roles: Role[];
}>();

const emit = defineEmits<{
  (e: 'create-from-route', index: number): void;
}>();

const canCreate = computed(() => props.roles.includes('SOURCE_ADMIN'));

const engines = computed(() => {
  const counts = new Map<string, number>();
  for (const r of props.routes) {
    counts.set(r.engine, (counts.get(r.engine) ?? 0) + 1);
  }
  return Array.from(counts.entries()).map(([id, count]) => ({ id, count }));
});
</script>

<template>
  <div class="stack-md">
    <div class="kpi-grid">
      <div class="kpi-card">
        <div class="kpi-label">已激活执行扩展（ExecutionPort）</div>
        <div class="kpi-value">{{ engines.length }}</div>
        <div class="kpi-sub">由统一配置中心动态发现并隔离校验</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">当前账号授权路由</div>
        <div class="kpi-value">{{ routes.length }}</div>
        <div class="kpi-sub">仅展示具备有效范围授权的逻辑路由</div>
      </div>
    </div>

    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <Cable :size="16" />
          <span>已授权路由目录</span>
        </h2>
      </div>
      <div class="panel-body">
        <div v-if="routes.length === 0" class="empty-state">
          <h3>暂无可用路由</h3>
          <p>
            当前服务端尚未向此账号开放可用连接器或托管路由。可在启用 <code>platform-v2</code> 时通过受控注册接口登记路由，或启用离线受控测试通道。
          </p>
        </div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>扩展引擎</th>
                <th>逻辑数据源</th>
                <th>授权范围（Scope）</th>
                <th>接入模式</th>
                <th>目标标识</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(route, idx) in routes" :key="`${route.engine}-${route.source}-${route.scope}-${route.target}-${idx}`">
                <td>
                  <span class="badge" :class="route.engine === 'platform-v2' ? 'badge-brand' : 'badge-neutral'">
                    {{ route.engine }}
                  </span>
                </td>
                <td class="mono">{{ route.source }}</td>
                <td class="mono">{{ route.scope }}</td>
                <td>{{ route.mode }}</td>
                <td class="mono">{{ route.target }}</td>
                <td>
                  <button
                    v-if="canCreate"
                    class="btn btn-sm"
                    type="button"
                    @click="emit('create-from-route', idx)"
                  >
                    <Plus :size="13" />
                    <span>以此新建管道</span>
                  </button>
                  <span v-else class="field-hint">需 SOURCE_ADMIN</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>
  </div>
</template>
