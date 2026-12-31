<script setup lang="ts">
import { ref } from 'vue';
import { Layers, ShieldCheck } from 'lucide-vue-next';

const props = defineProps<{
  busy: boolean;
  error: string;
}>();

const emit = defineEmits<{
  (e: 'login', token: string): void;
}>();

const tokenInput = ref('');

function submit() {
  const cleaned = tokenInput.value.trim();
  if (!cleaned || props.busy) return;
  tokenInput.value = '';
  emit('login', cleaned);
}
</script>

<template>
  <div class="auth-screen">
    <div class="auth-card">
      <div class="auth-brand">
        <div class="auth-logo" aria-hidden="true">
          <Layers :size="20" />
        </div>
        <div>
          <h1 class="auth-title">EDA 控制平台</h1>
          <p class="auth-subtitle">工程数据集成与跨系统业务关联 · 统一控制台</p>
        </div>
      </div>

      <div v-if="error" class="alert alert-error" role="alert">
        <span>{{ error }}</span>
      </div>

      <form class="stack-sm" @submit.prevent="submit">
        <div class="field">
          <label class="field-label" for="eda-bearer-token">授权访问令牌（Bearer Token）</label>
          <input
            id="eda-bearer-token"
            v-model="tokenInput"
            class="input"
            type="password"
            autocomplete="off"
            placeholder="请输入由服务端配置的访问令牌"
            :disabled="busy"
            required
          />
          <span class="field-hint">支持受控角色权限校验（OBSERVER / SOURCE_ADMIN / INGESTOR / OPERATOR）</span>
        </div>

        <button class="btn btn-primary btn-full" type="submit" :disabled="busy || !tokenInput.trim()">
          <ShieldCheck :size="16" />
          <span>{{ busy ? '正在校验会话...' : '连接控制台' }}</span>
        </button>
      </form>

      <p class="auth-note">
        安全说明：访问令牌仅驻留于当前页面内存，不写入 LocalStorage、SessionStorage 或 Cookie；退出会话时将立即中止在途请求并清空全部视图数据。
      </p>
    </div>
  </div>
</template>
