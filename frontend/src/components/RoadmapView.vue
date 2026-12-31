<script setup lang="ts">
import { Compass } from 'lucide-vue-next';

const stages = [
  {
    phase: '第一阶段',
    title: '平台产品架构重整',
    status: '已完成',
    badge: 'badge-ok',
    summary:
      '建立统一配置中心（PipelineCenter）、新旧执行引擎统一入口（ExecutionPort）、插件扩展契约、数据分层架构规范与正式 Vue 3 + TypeScript 控制台工程。',
  },
  {
    phase: '第二阶段（当前）',
    title: '异构数据源无代码闭环 MVP',
    status: '核心落地',
    badge: 'badge-ok',
    summary:
      '页面无代码配置 PostgreSQL / REST 数据源与连接测试、自动元数据发现、可视化业务模型与字段映射（含字典/类型转换）、跨系统业务关联物化、定时调度与开放数据查询 API (/api/data/**)。',
  },
  {
    phase: '第三阶段',
    title: 'Push / Pull 统一管控与编排',
    status: '规划中',
    badge: 'badge-brand',
    summary:
      '统一 Webhook / 文件 / 数据库 CDC / 消息队列接入、原生增量采集、日历 Cron 调度、一源多目标与多源一目标编排。',
  },
  {
    phase: '第四～五阶段',
    title: '数据治理、数据服务与企业级生产能力',
    status: '规划中',
    badge: 'badge-neutral',
    summary:
      '质量门持久拦截、全链路字段血缘、数据订阅服务、高可用、分布式调度、多租户、容量冷热归档与监控告警。',
  },
];
</script>

<template>
  <div class="stack-md">
    <div class="alert alert-info">
      <span>
        本视图说明产品架构分期边界，不包含演示数据。第二阶段能力在服务端显式开启 <code>eda.mvp.enabled=true</code> 后激活。
      </span>
    </div>

    <div class="panel">
      <div class="panel-header">
        <h2 class="panel-title">
          <Compass :size="16" />
          <span>架构分层与演进路线</span>
        </h2>
      </div>
      <div class="panel-body">
        <div class="roadmap-grid">
          <article v-for="item in stages" :key="item.phase" class="roadmap-card">
            <div class="pipeline-item-top">
              <span class="field-hint">{{ item.phase }}</span>
              <span class="badge" :class="item.badge">{{ item.status }}</span>
            </div>
            <h3>{{ item.title }}</h3>
            <p>{{ item.summary }}</p>
          </article>
        </div>
      </div>
    </div>
  </div>
</template>
