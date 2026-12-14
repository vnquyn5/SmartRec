import test from 'node:test';
import assert from 'node:assert/strict';
import {
  STORAGE_ALERT_CATEGORY,
  STORAGE_ALERT_SEVERITY,
  evaluateOrphanAndWasteMetrics,
  evaluateStorageGrowthVelocity,
  evaluateStorageHealthAlerts,
} from './storageAlertEvaluator.js';

const MB = 1024 * 1024;

function buildDailyTrend({ previousDailyMb = 20, recentDailyMb = 20 } = {}) {
  return Array.from({ length: 14 }, (_, index) => ({
    date: `2026-11-${String(index + 1).padStart(2, '0')}`,
    fileCount: index < 7 ? 2 : 3,
    sizeBytes: (index < 7 ? previousDailyMb : recentDailyMb) * MB,
  }));
}

function createOverview(overrides = {}) {
  return {
    bucketName: 'smartrec-media',
    minioConnected: true,
    bucketHealthy: true,
    totalFiles: 12,
    totalSizeBytes: 800 * MB,
    minioObjectCount: 12,
    minioTotalSizeBytes: 800 * MB,
    minioInventoryComplete: true,
    minioScanLimit: 5000,
    orphanObjectCount: 0,
    orphanTotalSizeBytes: 0,
    integrityFailedFiles: 0,
    stalePendingUploadsCount: 0,
    recentDailyTrend: buildDailyTrend(),
    ...overrides,
  };
}

test('missing overview stays UNKNOWN and does not invent bucket, quota, or counts', () => {
  const report = evaluateStorageHealthAlerts({ overview: null });
  assert.equal(report.status, STORAGE_ALERT_SEVERITY.UNVERIFIED);
  assert.equal(report.verified, false);
  assert.equal(report.bucketName, null);
  assert.equal(report.capacity.capacityUsagePct, null);
  assert.equal(report.orphanMetrics.observedOrphanObjectCount, null);
  assert.equal(report.autoPurgeAllowed, false);
  assert.equal(report.alerts[0].severity, STORAGE_ALERT_SEVERITY.UNVERIFIED);
});

test('growth telemetry reports measured trend without inventing quota estimates or alert thresholds', () => {
  const growth = evaluateStorageGrowthVelocity(buildDailyTrend({
    previousDailyMb: 20,
    recentDailyMb: 40,
  }));

  assert.equal(growth.verified, true);
  assert.equal(growth.trendDays, 14);
  assert.equal(growth.prev7dBytes, 140 * MB);
  assert.equal(growth.last7dBytes, 280 * MB);
  assert.equal(growth.avgDailyGrowthBytes, 40 * MB);
  assert.equal(growth.baselineComparable, true);
  assert.equal(growth.weekOverWeekGrowthPct, 100);
  assert.equal(growth.estimatedDaysToQuota, null);
  assert.equal(growth.status, STORAGE_ALERT_SEVERITY.UNVERIFIED);
});

test('bounded MinIO scan reports observed orphan data as incomplete when it reaches the scan limit', () => {
  const metrics = evaluateOrphanAndWasteMetrics(createOverview({
    minioInventoryComplete: false,
    minioScanLimit: 5000,
    orphanObjectCount: 2,
    orphanTotalSizeBytes: 80 * MB,
  }), [
    { objectKey: 'tmp/orphan-a?X-Amz-Signature=sensitive', sizeBytes: 40 * MB },
    { objectKey: 'tmp/orphan-b', sizeBytes: 40 * MB },
  ]);

  assert.equal(metrics.verified, false);
  assert.equal(metrics.observedOrphanObjectCount, 2);
  assert.equal(metrics.observedOrphanSizeBytes, 80 * MB);
  assert.equal(metrics.orphanRatioPct, null);
  assert.equal(metrics.storageDifferenceBytes, null);
  assert.equal(metrics.scanLimit, 5000);
  assert.ok(metrics.topOrphanKeys.every((key) => !key.includes('sensitive')));
});

test('missing orphan measurements remain unavailable even when the connectivity check responded', () => {
  const metrics = evaluateOrphanAndWasteMetrics({
    minioInventoryComplete: true,
    minioTotalSizeBytes: 100,
    totalSizeBytes: 90,
  });

  assert.equal(metrics.verified, false);
  assert.equal(metrics.observedOrphanObjectCount, null);
  assert.equal(metrics.observedOrphanSizeBytes, null);
  assert.equal(metrics.orphanRatioPct, null);
});

test('complete inventory may report ratios, while alert status stays UNKNOWN without approved thresholds', () => {
  const report = evaluateStorageHealthAlerts({
    overview: createOverview({
      totalSizeBytes: 720 * MB,
      minioTotalSizeBytes: 800 * MB,
      orphanObjectCount: 2,
      orphanTotalSizeBytes: 80 * MB,
    }),
  });

  assert.equal(report.orphanMetrics.verified, true);
  assert.equal(report.orphanMetrics.orphanRatioPct, 10);
  assert.equal(report.capacity.capacityUsagePct, null);
  assert.equal(report.status, STORAGE_ALERT_SEVERITY.UNVERIFIED);
  assert.equal(report.canConfigureThresholds, false);
  assert.equal(report.canTriggerSafeCleanup, false);
  assert.ok(report.alerts.some((alert) => alert.id === 'storage-alert-threshold-policy-unavailable'));
  assert.ok(!report.alerts.some((alert) => alert.category === STORAGE_ALERT_CATEGORY.GROWTH));
  assert.ok(!report.alerts.some((alert) => alert.id.startsWith('orphan-warning')));
});

test('explicit quota supports a measured percentage but missing warning policy remains UNKNOWN', () => {
  const report = evaluateStorageHealthAlerts({
    overview: createOverview({
      minioTotalSizeBytes: 4 * 1024 ** 3,
      quotaBytes: 5 * 1024 ** 3,
    }),
  });

  assert.equal(report.capacity.verified, true);
  assert.equal(report.capacity.capacityUsagePct, 80);
  assert.equal(report.status, STORAGE_ALERT_SEVERITY.UNVERIFIED);
  assert.ok(!report.alerts.some((alert) => alert.id.startsWith('capacity-warning')));
});

test('unavailable MinIO does not turn zero fallback fields into measured zero capacity or inventory', () => {
  const report = evaluateStorageHealthAlerts({
    overview: createOverview({
      minioConnected: false,
      bucketHealthy: false,
      minioTotalSizeBytes: 0,
      minioObjectCount: 0,
      minioInventoryComplete: false,
    }),
  });

  assert.equal(report.status, STORAGE_ALERT_SEVERITY.CRITICAL);
  assert.equal(report.capacity.minioObservedBytes, null);
  assert.equal(report.orphanMetrics.verified, false);
  assert.ok(report.alerts.some((alert) => alert.category === STORAGE_ALERT_CATEGORY.CONNECTIVITY));
  assert.equal(report.autoPurgeAllowed, false);
});

test('integrity and stale upload signals come from API counts, with no cleanup permission', () => {
  const report = evaluateStorageHealthAlerts({
    overview: createOverview({ integrityFailedFiles: 2, stalePendingUploadsCount: 1 }),
  });

  assert.equal(report.status, STORAGE_ALERT_SEVERITY.CRITICAL);
  assert.ok(report.alerts.some((alert) => alert.category === STORAGE_ALERT_CATEGORY.INTEGRITY));
  assert.ok(report.alerts.some((alert) => alert.id === 'storage-stale-pending-signal'));
  assert.equal(report.canTriggerSafeCleanup, false);
  assert.equal(report.autoPurgeAllowed, false);
});
