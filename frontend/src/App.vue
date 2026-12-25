<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { getPing, type PingResult } from './api/ping'

const loading = ref(false)
const online = ref(false)
const result = ref<PingResult | null>(null)
const errorMsg = ref('')

async function check() {
  loading.value = true
  errorMsg.value = ''
  try {
    result.value = await getPing()
    online.value = true
  } catch (e) {
    online.value = false
    result.value = null
    errorMsg.value = '后端未响应，请确认 backend 已在 8080 端口启动'
  } finally {
    loading.value = false
  }
}

onMounted(check)
</script>

<template>
  <div class="page">
    <el-card class="card" shadow="never">
      <h1>高校实验室设备故障诊断与工单系统</h1>
      <p class="subtitle">基于 RAG 的设备故障诊断 · 工单闭环管理</p>

      <el-divider />

      <div class="row">
        <span class="label">后端连通性</span>
        <el-tag v-if="online" type="success">已连接</el-tag>
        <el-tag v-else-if="loading" type="info">检测中…</el-tag>
        <el-tag v-else type="danger">未连接</el-tag>
        <el-button size="small" :loading="loading" @click="check">重新检测</el-button>
      </div>

      <el-descriptions v-if="result" :column="1" border class="desc">
        <el-descriptions-item label="服务名">{{ result.service }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ result.status }}</el-descriptions-item>
        <el-descriptions-item label="服务器时间">{{ result.time }}</el-descriptions-item>
      </el-descriptions>

      <el-alert v-if="errorMsg" :title="errorMsg" type="warning" :closable="false" show-icon />

      <el-divider />

      <p class="hint">
        当前为工程骨架：前端 Vue 3 + Vite + TypeScript + Element Plus，后端 Spring Boot 4.1 + Java 21。
        后续在此结构上添加故障诊断、RAG 检索与工单模块。
      </p>
    </el-card>
  </div>
</template>

<style scoped>
.page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}

.card {
  width: 100%;
  max-width: 720px;
  border-radius: 12px;
}

h1 {
  margin: 0 0 8px;
  font-size: 22px;
}

.subtitle {
  margin: 0;
  color: #646a73;
  font-size: 14px;
}

.row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 16px;
}

.label {
  font-size: 14px;
  color: #646a73;
}

.desc {
  margin-bottom: 16px;
}

.hint {
  margin: 0;
  color: #8f959e;
  font-size: 13px;
  line-height: 1.7;
}
</style>
