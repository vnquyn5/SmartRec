import { api as httpClient } from '../lib/http/client.js';
import { assertModelAllowedForActiveStage } from './loraPocGateEvaluator.js';

export const MODEL_RUNTIMES = ['local', 'external_api'];
export const MODEL_DEVICES = ['cpu', 'cuda', 'auto'];
export const MODEL_STATUSES = ['enabled', 'disabled'];
export const MODEL_STAGES = ['STT', 'Diarization', 'LLM Summary', 'OCR'];
export const CORE_REQUIRED_STAGES = new Set(['STT', 'LLM Summary']);
export const GEMINI_FALLBACK_MODELS = [
  'gemini-2.5-flash',
  'gemini-2.0-flash',
  'gemini-1.5-flash',
  'gemini-2.5-pro',
];

export function getModelKey(modelName, version) {
  return `${modelName}@${version}`;
}

export function normalizeModelEntry(raw) {
  const runtime = MODEL_RUNTIMES.includes(String(raw?.runtime || '').trim().toLowerCase())
    ? String(raw.runtime).trim().toLowerCase()
    : 'local';
  const device = MODEL_DEVICES.includes(String(raw?.device || '').trim().toLowerCase())
    ? String(raw.device).trim().toLowerCase()
    : 'auto';
  const status = String(raw?.status || '').trim().toLowerCase() === 'disabled'
    ? 'disabled'
    : 'enabled';
  const stage = MODEL_STAGES.includes(raw?.stage) ? raw.stage : 'LLM Summary';
  const cost = Number(raw?.costPer1kTokens);
  const concurrency = Number(raw?.maxConcurrency);

  return {
    model_name: String(raw?.model_name || '').trim(),
    version: String(raw?.version || '').trim(),
    runtime,
    device,
    status,
    stage,
    costPer1kTokens: Number.isFinite(cost) && cost >= 0 ? cost : 0,
    maxConcurrency: Number.isFinite(concurrency) && concurrency >= 1 ? Math.floor(concurrency) : 2,
    isCore: Boolean(raw?.isCore),
    isPocOnly: Boolean(raw?.isPocOnly),
    adapterType: raw?.adapterType ? String(raw.adapterType).trim() : null,
    description: String(raw?.description || '').trim(),
  };
}

export function validateModelEntry(entry) {
  const errors = {};
  if (!String(entry?.model_name || '').trim()) {
    errors.model_name = 'Tên model không được để trống.';
  }
  if (!String(entry?.version || '').trim()) {
    errors.version = 'Phiên bản model không được để trống.';
  }
  if (!MODEL_RUNTIMES.includes(String(entry?.runtime || '').trim().toLowerCase())) {
    errors.runtime = 'Runtime phải là local hoặc external_api.';
  }
  if (!MODEL_DEVICES.includes(String(entry?.device || '').trim().toLowerCase())) {
    errors.device = 'Device phải là cpu, cuda hoặc auto.';
  }
  if (!MODEL_STATUSES.includes(String(entry?.status || '').trim().toLowerCase())) {
    errors.status = 'Status phải là enabled hoặc disabled.';
  }
  const cost = Number(entry?.costPer1kTokens ?? 0);
  if (!Number.isFinite(cost) || cost < 0) {
    errors.costPer1kTokens = 'Chi phí phải là số >= 0.';
  }
  return errors;
}

export function getGovernanceSnapshotSync() {
  return { models: [], policy: null };
}

export async function getModelRegistry() {
  try {
    const response = await httpClient.get('/admin/models');
    const list = Array.isArray(response) ? response : response?.models;
    if (Array.isArray(list)) {
      const normalized = list.map(normalizeModelEntry);
      return { models: normalized, source: 'api' };
    }
  } catch (error) {
    return {
      models: [],
      source: 'unavailable',
      error: {
        status: error?.response?.status ?? error?.status ?? null,
        message: error?.response?.data?.message || error?.message || 'Model Governance API unavailable.',
      },
    };
  }
  return { models: [], source: 'unavailable', error: { status: null, message: 'Model registry response is missing.' } };
}

export async function saveModelEntry(draft, previousIdentity = null) {
  const normalized = normalizeModelEntry(draft);
  const errors = validateModelEntry(normalized);
  if (Object.keys(errors).length > 0) {
    const firstMsg = Object.values(errors)[0];
    throw new Error(firstMsg);
  }

  const registry = await getModelRegistry();
  if (registry.source !== 'api') {
    throw new Error(registry.error?.message || 'Governance API unavailable; no model changes were saved.');
  }
  const current = registry.models;
  const targetName = previousIdentity?.model_name || normalized.model_name;
  const targetVersion = previousIdentity?.version || normalized.version;

  const duplicate = current.find(
    (m) =>
      m.model_name === normalized.model_name &&
      m.version === normalized.version &&
      !(previousIdentity && m.model_name === targetName && m.version === targetVersion)
  );
  if (duplicate) {
    throw new Error(`Model "${normalized.model_name}" phiên bản "${normalized.version}" đã tồn tại.`);
  }

  // Guard: do not allow disabling the last active model of a core stage
  if (normalized.status === 'disabled' && CORE_REQUIRED_STAGES.has(normalized.stage)) {
    const otherEnabledInStage = current.some(
      (m) =>
        m.stage === normalized.stage &&
        m.status === 'enabled' &&
        !(m.model_name === targetName && m.version === targetVersion)
    );
    if (!otherEnabledInStage) {
      throw new Error(`Phải giữ ít nhất 1 model đang bật cho stage ${normalized.stage}.`);
    }
  }

  if (previousIdentity) {
    await httpClient.put('/admin/models', { previousIdentity, model: normalized });
  } else {
    await httpClient.post('/admin/models', normalized);
  }
  const updated = await getModelRegistry();
  if (updated.source !== 'api') throw new Error('Model write was not confirmed by the backend.');
  return updated.models;
}

export async function toggleModelStatus(modelName, version) {
  const registry = await getModelRegistry();
  if (registry.source !== 'api') {
    throw new Error(registry.error?.message || 'Governance API unavailable; no model changes were saved.');
  }
  const current = registry.models;
  const target = current.find(
    (m) => m.model_name === modelName && m.version === version
  );
  if (!target) {
    throw new Error('Không tìm thấy model cần cập nhật.');
  }

  const nextStatus = target.status === 'enabled' ? 'disabled' : 'enabled';
  const policyResult = await getGovernancePolicy();
  if (policyResult.source !== 'api') throw new Error('Governance policy could not be confirmed.');
  const currentPolicy = policyResult.policy;
  const activeKeyForStage = currentPolicy.activeModels?.[target.stage];
  if (nextStatus === 'disabled' && activeKeyForStage === getModelKey(modelName, version)) {
    throw new Error(
      `Không thể tắt "${target.model_name}" vì đang được đặt làm Active Model cho stage ${target.stage}.`
    );
  }
  if (nextStatus === 'disabled' && CORE_REQUIRED_STAGES.has(target.stage)) {
    const hasAnotherEnabled = current.some(
      (m) =>
        m.stage === target.stage &&
        m.status === 'enabled' &&
        !(m.model_name === modelName && m.version === version)
    );
    if (!hasAnotherEnabled) {
      throw new Error(
        `Không thể tắt "${target.model_name}" vì đây là model duy nhất đang hoạt động ở stage ${target.stage}.`
      );
    }
  }

  await httpClient.patch('/admin/models/status', {
    model_name: modelName,
    version,
    status: nextStatus,
  });
  const updated = await getModelRegistry();
  if (updated.source !== 'api') throw new Error('Model status change was not confirmed by the backend.');
  return updated.models;
}

export async function deleteCustomModel(modelName, version) {
  const registry = await getModelRegistry();
  if (registry.source !== 'api') {
    throw new Error(registry.error?.message || 'Governance API unavailable; no model changes were saved.');
  }
  const current = registry.models;
  const target = current.find(
    (m) => m.model_name === modelName && m.version === version
  );
  if (!target) return current;
  if (target.isCore) {
    throw new Error('Không thể xóa model cốt lõi mặc định của hệ thống.');
  }
  const policyResult = await getGovernancePolicy();
  if (policyResult.source !== 'api') throw new Error('Governance policy could not be confirmed.');
  const currentPolicy = policyResult.policy;
  if (currentPolicy.activeModels?.[target.stage] === getModelKey(modelName, version)) {
    throw new Error(`Không thể xóa "${target.model_name}" khi đang là Active Model.`);
  }

  await httpClient.delete('/admin/models', { data: { model_name: modelName, version } });
  const updated = await getModelRegistry();
  if (updated.source !== 'api') throw new Error('Model deletion was not confirmed by the backend.');
  return updated.models;
}

export async function getGovernancePolicy() {
  try {
    const response = await httpClient.get('/admin/models/policy');
    if (response && typeof response === 'object') {
      const policy = response.policy && typeof response.policy === 'object' ? response.policy : response;
      return { policy, source: 'api' };
    }
  } catch (error) {
    return {
      policy: null,
      source: 'unavailable',
      error: {
        status: error?.response?.status ?? error?.status ?? null,
        message: error?.response?.data?.message || error?.message || 'Governance policy API unavailable.',
      },
    };
  }
  return { policy: null, source: 'unavailable', error: { status: null, message: 'Governance policy response is missing.' } };
}

export async function saveGovernancePolicy(policy) {
  await httpClient.put('/admin/models/policy', policy);
  const updated = await getGovernancePolicy();
  if (updated.source !== 'api') throw new Error('Governance policy change was not confirmed by the backend.');
  return updated.policy;
}

export async function setActiveModel(stage, modelName, version) {
  const registry = await getModelRegistry();
  if (registry.source !== 'api') throw new Error(registry.error?.message || 'Model Governance API unavailable.');
  const models = registry.models;
  const target = models.find(
    (m) => m.model_name === modelName && m.version === version && m.stage === stage
  );
  if (!target) {
    throw new Error(`Không tìm thấy model "${modelName}" trong stage ${stage}.`);
  }
  assertModelAllowedForActiveStage(target, stage);

  // Ensure the selected active model is enabled
  await httpClient.put('/admin/models/active', { stage, model_name: modelName, version });
  const [updatedModels, updatedPolicy] = await Promise.all([getModelRegistry(), getGovernancePolicy()]);
  if (updatedModels.source !== 'api' || updatedPolicy.source !== 'api') {
    throw new Error('Active model change was not confirmed by the backend.');
  }
  return { models: updatedModels.models, policy: updatedPolicy.policy };
}

export async function toggleGeminiFallback(enabled, geminiModel) {
  await httpClient.put('/admin/models/fallback', {
    fallback_enabled: Boolean(enabled),
    gemini_model: String(geminiModel || '').trim(),
  });
  const updated = await getGovernancePolicy();
  if (updated.source !== 'api') throw new Error('Fallback policy change was not confirmed by the backend.');
  return updated.policy;
}

export async function resetGovernanceDefaults() {
  await httpClient.post('/admin/models/reset');
  const [models, policy] = await Promise.all([getModelRegistry(), getGovernancePolicy()]);
  if (models.source !== 'api' || policy.source !== 'api') {
    throw new Error('Governance reset was not confirmed by the backend.');
  }
  return { models: models.models, policy: policy.policy };
}

/**
 * Exports clean registry JSON strictly matching ai-engine/model_registry.json schema.
 */
export function buildRegistryExportPayload(models = []) {
  return {
    models: models.map((m) => ({
      model_name: m.model_name,
      version: m.version,
      runtime: m.runtime,
      device: m.device,
      status: m.status,
    })),
  };
}

function getDateCutoffMs(range, referenceNowMs) {
  const dayMs = 24 * 60 * 60 * 1000;
  if (range === 'today') {
    const d = new Date(referenceNowMs);
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }
  if (range === '7d') return referenceNowMs - 7 * dayMs;
  if (range === '30d') return referenceNowMs - 30 * dayMs;
  return 0;
}

export function aggregateAiUsage(
  rawLogs = [],
  {
    range = '30d',
    modelName = 'ALL',
    runtime = 'ALL',
    fallbackOnly = false,
    search = '',
    referenceNowMs = Date.now(),
  } = {}
) {
  const cutoffMs = getDateCutoffMs(range, referenceNowMs);
  const keyword = String(search || '').trim().toLowerCase();

  const filteredLogs = rawLogs
    .filter((log) => {
      const createdMs = new Date(log.createdAt).getTime();
      if (cutoffMs > 0 && Number.isFinite(createdMs) && createdMs < cutoffMs) {
        return false;
      }
      if (modelName !== 'ALL' && log.modelName !== modelName) return false;
      if (runtime !== 'ALL' && log.runtime !== runtime) return false;
      if (fallbackOnly && !log.fallbackUsed) return false;
      if (keyword) {
        const hay = `${log.jobId || ''} ${log.meetingTitle || ''} ${log.modelName || ''} ${log.stage || ''}`.toLowerCase();
        if (!hay.includes(keyword)) return false;
      }
      return true;
    })
    .sort((a, b) => new Date(b.createdAt).getTime() - new Date(a.createdAt).getTime());

  const sumComplete = (logs, selector) => {
    if (!logs.length) return null;
    const values = logs.map(selector);
    if (values.some((value) => value == null || !Number.isFinite(Number(value)))) return null;
    return values.reduce((sum, value) => sum + Number(value), 0);
  };
  const tokensFor = (log) => {
    if (log.totalTokens != null && Number.isFinite(Number(log.totalTokens))) return Number(log.totalTokens);
    if (log.inputTokens != null && log.outputTokens != null
      && Number.isFinite(Number(log.inputTokens)) && Number.isFinite(Number(log.outputTokens))) {
      return Number(log.inputTokens) + Number(log.outputTokens);
    }
    return null;
  };
  const totalJobs = filteredLogs.length;
  const successJobs = filteredLogs.filter((log) => log.status === 'success').length;
  const failedJobs = filteredLogs.filter((log) => log.status === 'failed').length;
  const statusCount = successJobs + failedJobs;
  const inputTokens = sumComplete(filteredLogs, (log) => log.inputTokens);
  const outputTokens = sumComplete(filteredLogs, (log) => log.outputTokens);
  const totalTokens = sumComplete(filteredLogs, tokensFor);
  const totalCost = sumComplete(filteredLogs, (log) => log.estimatedCost);
  const fallbackCount = filteredLogs.filter((log) => Boolean(log.fallbackUsed)).length;
  const localJobs = filteredLogs.filter((log) => log.runtime === 'local').length;
  const cloudJobs = filteredLogs.filter((log) => log.runtime === 'external_api').length;
  const unknownRuntimeJobs = totalJobs - localJobs - cloudJobs;
  const totalProcessingTime = sumComplete(filteredLogs, (log) => log.processingTime);
  const avgProcessingTime = totalProcessingTime == null ? null : totalProcessingTime / totalJobs;
  const averageMeasured = (field) => {
    const measured = filteredLogs
      .map((log) => log[field])
      .filter((value) => value != null && Number.isFinite(Number(value)));
    return measured.length ? measured.reduce((sum, value) => sum + Number(value), 0) / measured.length : null;
  };
  const avgCpuUsage = averageMeasured('cpuUsage');
  const avgRamUsage = averageMeasured('ramUsage');
  const avgVramUsage = averageMeasured('vramUsage');

  const dailyMap = new Map();
  filteredLogs.forEach((log) => {
    const dt = new Date(log.createdAt);
    if (Number.isNaN(dt.getTime())) return;
    const dateKey = dt.toISOString().slice(0, 10);
    const label = `${String(dt.getDate()).padStart(2, '0')}/${String(dt.getMonth() + 1).padStart(2, '0')}`;
    if (!dailyMap.has(dateKey)) {
      dailyMap.set(dateKey, {
        date: dateKey, label, jobCount: 0, fallbackCount: 0,
        localCount: 0, cloudCount: 0, unknownRuntimeCount: 0,
        _tokens: [], _costs: [], _latencies: [],
        _cpuSum: 0, _cpuCount: 0, _ramSum: 0, _ramCount: 0, _vramSum: 0, _vramCount: 0,
      });
    }
    const bucket = dailyMap.get(dateKey);
    bucket.jobCount += 1;
    const tokens = tokensFor(log);
    if (tokens != null) bucket._tokens.push(tokens);
    if (log.estimatedCost != null && Number.isFinite(Number(log.estimatedCost))) bucket._costs.push(Number(log.estimatedCost));
    if (log.processingTime != null && Number.isFinite(Number(log.processingTime))) bucket._latencies.push(Number(log.processingTime));
    if (log.fallbackUsed) bucket.fallbackCount += 1;
    if (log.runtime === 'local') bucket.localCount += 1;
    else if (log.runtime === 'external_api') bucket.cloudCount += 1;
    else bucket.unknownRuntimeCount += 1;
    if (log.cpuUsage != null && Number.isFinite(Number(log.cpuUsage))) { bucket._cpuSum += Number(log.cpuUsage); bucket._cpuCount += 1; }
    if (log.ramUsage != null && Number.isFinite(Number(log.ramUsage))) { bucket._ramSum += Number(log.ramUsage); bucket._ramCount += 1; }
    if (log.vramUsage != null && Number.isFinite(Number(log.vramUsage))) { bucket._vramSum += Number(log.vramUsage); bucket._vramCount += 1; }
  });

  const dailySeries = Array.from(dailyMap.values()).sort((a, b) => a.date.localeCompare(b.date)).map((bucket) => ({
    date: bucket.date,
    label: bucket.label,
    jobCount: bucket.jobCount,
    fallbackCount: bucket.fallbackCount,
    localCount: bucket.localCount,
    cloudCount: bucket.cloudCount,
    unknownRuntimeCount: bucket.unknownRuntimeCount,
    totalTokens: bucket._tokens.length === bucket.jobCount ? bucket._tokens.reduce((sum, value) => sum + value, 0) : null,
    estimatedCost: bucket._costs.length === bucket.jobCount ? bucket._costs.reduce((sum, value) => sum + value, 0) : null,
    avgLatency: bucket._latencies.length === bucket.jobCount && bucket.jobCount
      ? bucket._latencies.reduce((sum, value) => sum + value, 0) / bucket.jobCount : null,
    avgCpuUsage: bucket._cpuCount ? Number((bucket._cpuSum / bucket._cpuCount).toFixed(1)) : null,
    avgRamGb: bucket._ramCount ? Number((bucket._ramSum / bucket._ramCount / 1024).toFixed(2)) : null,
    avgVramGb: bucket._vramCount ? Number((bucket._vramSum / bucket._vramCount / 1024).toFixed(2)) : null,
  }));

  const modelMap = new Map();
  filteredLogs.forEach((log) => {
    const key = log.modelName || 'Unknown';
    if (!modelMap.has(key)) modelMap.set(key, { modelName: key, runtime: log.runtime || 'unknown', stage: log.stage || 'AI', jobCount: 0, logs: [] });
    const model = modelMap.get(key);
    model.jobCount += 1;
    model.logs.push(log);
    if (model.runtime === 'unknown' && log.runtime) model.runtime = log.runtime;
  });
  const modelBreakdown = Array.from(modelMap.values()).map((model) => {
    const tokens = sumComplete(model.logs, tokensFor);
    const cost = sumComplete(model.logs, (log) => log.estimatedCost);
    const time = sumComplete(model.logs, (log) => log.processingTime);
    return {
      modelName: model.modelName,
      runtime: model.runtime,
      stage: model.stage,
      jobCount: model.jobCount,
      totalTokens: tokens,
      estimatedCost: cost,
      avgProcessingTime: time == null ? null : time / model.jobCount,
      fallbackCount: model.logs.filter((log) => log.fallbackUsed).length,
    };
  }).sort((a, b) => (b.totalTokens ?? -1) - (a.totalTokens ?? -1) || b.jobCount - a.jobCount);

  return {
    summary: {
      totalJobs,
      successJobs,
      failedJobs,
      successRate: totalJobs && statusCount === totalJobs ? (successJobs / totalJobs) * 100 : null,
      inputTokens,
      outputTokens,
      totalTokens,
      totalCost,
      fallbackCount,
      fallbackRate: totalJobs ? (fallbackCount / totalJobs) * 100 : null,
      localJobs,
      cloudJobs,
      unknownRuntimeJobs,
      avgProcessingTime,
      avgCpuUsage,
      avgRamUsage,
      avgVramUsage,
      estimatedLocalSavingsUsd: null,
    },
    dailySeries,
    modelBreakdown,
    logs: filteredLogs,
  };
}

export async function getAiUsageDashboard() {
  // This user-facing endpoint returns only the authenticated user's workspace records;
  // filters are applied locally so typing or changing ranges does not burst the API.
  const response = await httpClient.get('/admin/ai-usage');
  const entries = Array.isArray(response) ? response : response?.logs;
  if (!Array.isArray(entries)) throw new Error('Backend AI Usage trả về contract không hợp lệ.');
  const runtimeFor = (provider) => {
    const normalized = String(provider || '').toLowerCase();
    if (normalized.includes('ollama') || normalized.includes('local')) return 'local';
    if (normalized.includes('gemini') || normalized.includes('google') || normalized.includes('external')) return 'external_api';
    return null;
  };
  const rawLogs = entries.map((entry) => ({
    ...entry,
    runtime: runtimeFor(entry.provider),
    stage: entry.taskType || null,
    processingTime: entry.processingTimeMs == null ? null : Number(entry.processingTimeMs) / 1000,
    status: String(entry.status || '').toLowerCase(),
    fallbackUsed: Boolean(entry.fallbackUsed),
    estimatedCost: entry.estimatedCost == null ? null : Number(entry.estimatedCost),
  }));
  return {
    ...aggregateAiUsage(rawLogs, { range: 'all' }),
    availableModels: Array.from(new Set(rawLogs.map((l) => l.modelName).filter(Boolean))),
    source: 'api',
  };
}
