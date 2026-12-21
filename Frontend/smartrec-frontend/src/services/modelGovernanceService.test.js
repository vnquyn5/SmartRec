import test from 'node:test';
import assert from 'node:assert/strict';
import { aggregateAiUsage, getAiUsageDashboard, getGovernanceSnapshotSync } from './modelGovernanceService.js';
import { api } from '../lib/http/client.js';

const referenceNowMs = Date.parse('2026-12-10T12:00:00Z');

test('model governance starts empty until a backend registry responds', () => {
  assert.deepEqual(getGovernanceSnapshotSync(), { models: [], policy: null });
});

test('AI usage aggregation leaves unmeasured token, cost, runtime, and latency fields unavailable', () => {
  const report = aggregateAiUsage([{
    jobId: 'job-1',
    meetingTitle: 'Planning',
    modelName: 'Model A',
    stage: 'LLM Summary',
    runtime: null,
    createdAt: '2026-12-10T10:00:00Z',
    status: 'success',
    fallbackUsed: false,
    inputTokens: null,
    outputTokens: null,
    totalTokens: null,
    processingTime: null,
    estimatedCost: null,
    cpuUsage: null,
    ramUsage: null,
    vramUsage: null,
  }], { range: 'all', referenceNowMs });

  assert.equal(report.summary.totalJobs, 1);
  assert.equal(report.summary.totalTokens, null);
  assert.equal(report.summary.totalCost, null);
  assert.equal(report.summary.avgProcessingTime, null);
  assert.equal(report.summary.unknownRuntimeJobs, 1);
  assert.equal(report.summary.estimatedLocalSavingsUsd, null);
  assert.equal(report.dailySeries[0].estimatedCost, null);
  assert.equal(report.dailySeries[0].totalTokens, null);
  assert.equal(report.modelBreakdown[0].estimatedCost, null);
});

test('AI usage aggregation sums only telemetry values actually present', () => {
  const report = aggregateAiUsage([{
    jobId: 'job-2',
    meetingTitle: 'Planning',
    modelName: 'Model B',
    stage: 'LLM Summary',
    runtime: 'external_api',
    createdAt: '2026-12-10T10:00:00Z',
    status: 'success',
    fallbackUsed: true,
    inputTokens: 3,
    outputTokens: 4,
    totalTokens: 7,
    processingTime: 2.5,
    estimatedCost: 0.12,
    cpuUsage: null,
    ramUsage: null,
    vramUsage: null,
  }], { range: 'all', referenceNowMs });

  assert.equal(report.summary.totalTokens, 7);
  assert.equal(report.summary.totalCost, 0.12);
  assert.equal(report.summary.avgProcessingTime, 2.5);
  assert.equal(report.summary.cloudJobs, 1);
  assert.equal(report.summary.unknownRuntimeJobs, 0);
  assert.equal(report.dailySeries[0].estimatedCost, 0.12);
  assert.equal(report.dailySeries[0].totalTokens, 7);
});

test('AI Usage fetches the authenticated user-scoped endpoint once without filter query bursts', async () => {
  const originalGet = api.get;
  const calls = [];
  api.get = async (...args) => {
    calls.push(args);
    return [{
      id: 'usage-1', meetingId: 'meeting-1', meetingTitle: 'Planning', taskType: 'SUMMARY',
      status: 'SUCCESS', createdAt: '2026-12-10T10:00:00Z',
    }];
  };
  try {
    const report = await getAiUsageDashboard();
    assert.deepEqual(calls, [['/admin/ai-usage']]);
    assert.equal(report.logs.length, 1);
    assert.equal(report.logs[0].status, 'success');
    assert.equal(report.logs[0].stage, 'SUMMARY');
  } finally {
    api.get = originalGet;
  }
});
