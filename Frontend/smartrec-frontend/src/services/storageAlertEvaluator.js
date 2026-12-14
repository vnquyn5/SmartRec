import { redactSensitiveObjectRef } from './artifactRetentionValidator.js';

export const STORAGE_ALERT_SEVERITY = Object.freeze({
  UNVERIFIED: 'UNVERIFIED',
  HEALTHY: 'HEALTHY',
  WARNING: 'WARNING',
  CRITICAL: 'CRITICAL',
});

export const STORAGE_ALERT_CATEGORY = Object.freeze({
  CONNECTIVITY: 'CONNECTIVITY',
  CAPACITY: 'CAPACITY',
  ORPHAN: 'ORPHAN',
  GROWTH: 'GROWTH',
  INTEGRITY: 'INTEGRITY',
});

function toNonNegativeNumber(value, fallback = null) {
  if (value === null || value === undefined || value === '') return fallback;
  const number = Number(value);
  return Number.isFinite(number) && number >= 0 ? number : fallback;
}

function roundTo(value, decimals = 1) {
  if (!Number.isFinite(value)) return null;
  const factor = 10 ** decimals;
  return Math.round(value * factor) / factor;
}

export function evaluateStorageGrowthVelocity(
  recentDailyTrend,
  { currentBytes = null, quotaBytes = null } = {}
) {
  const empty = {
    status: STORAGE_ALERT_SEVERITY.UNVERIFIED,
    verified: false,
    trendDays: 0,
    last7dBytes: null,
    last7dFiles: null,
    prev7dBytes: null,
    prev7dFiles: null,
    avgDailyGrowthBytes: null,
    avgDailyFiles: null,
    baselineComparable: false,
    weekOverWeekGrowthPct: null,
    weekOverWeekDeltaBytes: null,
    peakDailyBytes: null,
    peakDate: null,
    estimatedDaysToQuota: null,
    reason: 'Chưa có chuỗi dữ liệu xu hướng ngày hợp lệ.',
  };
  if (!Array.isArray(recentDailyTrend) || recentDailyTrend.length === 0) return empty;

  const validPoints = recentDailyTrend
    .filter((entry) => entry && typeof entry === 'object'
      && typeof entry.date === 'string' && entry.date.trim())
    .map((entry) => ({
      date: entry.date.trim(),
      sizeBytes: toNonNegativeNumber(entry.sizeBytes),
      fileCount: toNonNegativeNumber(entry.fileCount),
    }))
    .filter((entry) => entry.sizeBytes !== null && entry.fileCount !== null)
    .sort((left, right) => left.date.localeCompare(right.date));
  if (validPoints.length === 0) return empty;

  const recentWindow = validPoints.slice(-7);
  const previousWindow = validPoints.slice(Math.max(0, validPoints.length - 14),
    Math.max(0, validPoints.length - 7));
  const last7dBytes = recentWindow.reduce((sum, day) => sum + day.sizeBytes, 0);
  const last7dFiles = recentWindow.reduce((sum, day) => sum + day.fileCount, 0);
  const previousBytes = previousWindow.length
    ? previousWindow.reduce((sum, day) => sum + day.sizeBytes, 0)
    : null;
  const previousFiles = previousWindow.length
    ? previousWindow.reduce((sum, day) => sum + day.fileCount, 0)
    : null;
  const baselineComparable = previousWindow.length >= 3 && previousBytes > 0;
  const weekOverWeekDeltaBytes = previousBytes === null ? null : last7dBytes - previousBytes;
  const weekOverWeekGrowthPct = baselineComparable
    ? roundTo((weekOverWeekDeltaBytes / previousBytes) * 100)
    : null;

  let peak = validPoints[0];
  validPoints.forEach((point) => {
    if (point.sizeBytes >= peak.sizeBytes) peak = point;
  });

  const safeCurrentBytes = toNonNegativeNumber(currentBytes);
  const safeQuotaBytes = toNonNegativeNumber(quotaBytes);
  const averageDailyBytes = Math.round(last7dBytes / recentWindow.length);
  let estimatedDaysToQuota = null;
  if (safeCurrentBytes !== null && safeQuotaBytes !== null && safeQuotaBytes > 0) {
    if (safeCurrentBytes >= safeQuotaBytes) estimatedDaysToQuota = 0;
    else if (averageDailyBytes > 0) {
      estimatedDaysToQuota = Math.ceil((safeQuotaBytes - safeCurrentBytes) / averageDailyBytes);
    }
  }

  return {
    status: STORAGE_ALERT_SEVERITY.UNVERIFIED,
    verified: true,
    trendDays: validPoints.length,
    last7dBytes,
    last7dFiles,
    prev7dBytes: previousBytes,
    prev7dFiles: previousFiles,
    avgDailyGrowthBytes: averageDailyBytes,
    avgDailyFiles: roundTo(last7dFiles / recentWindow.length),
    baselineComparable,
    weekOverWeekGrowthPct,
    weekOverWeekDeltaBytes,
    peakDailyBytes: peak.sizeBytes,
    peakDate: peak.date,
    estimatedDaysToQuota,
    reason: null,
  };
}

export function evaluateOrphanAndWasteMetrics(overview, orphans = []) {
  if (!overview || typeof overview !== 'object') {
    return {
      verified: false,
      inventoryComplete: false,
      scanLimit: null,
      observedOrphanObjectCount: null,
      observedOrphanSizeBytes: null,
      orphanRatioPct: null,
      storageDifferenceBytes: null,
      topOrphanKeys: [],
    };
  }

  const orphanList = Array.isArray(orphans) ? orphans : [];
  const listCount = orphanList.length;
  const listBytes = orphanList.reduce(
    (sum, item) => sum + toNonNegativeNumber(item?.sizeBytes, 0), 0
  );
  const reportedOrphanCount = toNonNegativeNumber(overview.orphanObjectCount);
  const reportedOrphanBytes = toNonNegativeNumber(overview.orphanTotalSizeBytes);
  const observedOrphanObjectCount = reportedOrphanCount === null && listCount === 0
    ? null
    : Math.max(reportedOrphanCount ?? 0, listCount);
  const observedOrphanSizeBytes = reportedOrphanBytes === null && listCount === 0
    ? null
    : Math.max(reportedOrphanBytes ?? 0, listBytes);
  const inventoryComplete = overview.minioInventoryComplete === true;
  const minioTotalSizeBytes = toNonNegativeNumber(overview.minioTotalSizeBytes);
  const dbTotalSizeBytes = toNonNegativeNumber(overview.totalSizeBytes);
  const storageDifferenceBytes = inventoryComplete
    && minioTotalSizeBytes !== null && dbTotalSizeBytes !== null
    ? minioTotalSizeBytes - dbTotalSizeBytes
    : null;
  const orphanRatioPct = inventoryComplete && minioTotalSizeBytes !== null
    && minioTotalSizeBytes > 0 && observedOrphanSizeBytes !== null
    ? roundTo((observedOrphanSizeBytes / minioTotalSizeBytes) * 100)
    : null;

  return {
    verified: inventoryComplete && observedOrphanObjectCount !== null
      && observedOrphanSizeBytes !== null && minioTotalSizeBytes !== null,
    inventoryComplete,
    scanLimit: toNonNegativeNumber(overview.minioScanLimit),
    observedOrphanObjectCount,
    observedOrphanSizeBytes,
    orphanRatioPct,
    storageDifferenceBytes,
    topOrphanKeys: orphanList.slice(0, 3)
      .map((item) => redactSensitiveObjectRef(item?.objectKey)).filter(Boolean),
  };
}

export function evaluateStorageHealthAlerts({ overview = null, orphans = [] } = {}) {
  const hasValidOverview = Boolean(overview && typeof overview === 'object'
    && overview.totalSizeBytes !== undefined);
  const unavailableMetrics = evaluateOrphanAndWasteMetrics(null);
  const unverifiedGrowth = evaluateStorageGrowthVelocity(null);
  if (!hasValidOverview) {
    return {
      status: STORAGE_ALERT_SEVERITY.UNVERIFIED,
      verified: false,
      bucketName: null,
      canConfigureThresholds: false,
      canTriggerSafeCleanup: false,
      autoPurgeAllowed: false,
      thresholds: null,
      capacity: {
        verified: false,
        trackedMediaBytes: null,
        minioObservedBytes: null,
        quotaBytes: null,
        capacityUsagePct: null,
      },
      orphanMetrics: unavailableMetrics,
      growth: unverifiedGrowth,
      alerts: [{
        id: 'storage-unverified-input',
        category: STORAGE_ALERT_CATEGORY.CONNECTIVITY,
        severity: STORAGE_ALERT_SEVERITY.UNVERIFIED,
        title: 'Chưa có dữ liệu tổng quan Storage đã xác minh',
        detail: 'API chưa trả về số liệu tổng quan hợp lệ; không suy ra bucket hoặc trạng thái healthy.',
        destructivePurgeBlocked: true,
      }],
    };
  }

  const inventory = evaluateOrphanAndWasteMetrics(overview, orphans);
  const trackedMediaBytes = toNonNegativeNumber(overview.totalSizeBytes);
  const minioObservedBytes = overview.minioConnected === true
    ? toNonNegativeNumber(overview.minioTotalSizeBytes)
    : null;
  const quotaBytes = toNonNegativeNumber(overview.quotaBytes);
  const capacityUsagePct = inventory.inventoryComplete && quotaBytes > 0
    && minioObservedBytes !== null
    ? roundTo((minioObservedBytes / quotaBytes) * 100)
    : null;
  const capacityVerified = capacityUsagePct !== null;
  const growth = evaluateStorageGrowthVelocity(overview.recentDailyTrend, {
    currentBytes: trackedMediaBytes,
    quotaBytes,
  });
  const alerts = [];

  if (overview.minioConnected === false || overview.bucketHealthy === false) {
    alerts.push({
      id: 'minio-connectivity-alert',
      category: STORAGE_ALERT_CATEGORY.CONNECTIVITY,
      severity: STORAGE_ALERT_SEVERITY.CRITICAL,
      title: 'MinIO báo không kết nối hoặc bucket không khỏe',
      detail: 'Storage API đã báo trạng thái bucket lỗi; số liệu inventory không được xem là đầy đủ.',
      destructivePurgeBlocked: true,
    });
  } else if (overview.minioConnected !== true || overview.bucketHealthy !== true) {
    alerts.push({
      id: 'minio-connectivity-unverified',
      category: STORAGE_ALERT_CATEGORY.CONNECTIVITY,
      severity: STORAGE_ALERT_SEVERITY.UNVERIFIED,
      title: 'Trạng thái MinIO chưa xác minh',
      detail: 'Thiếu tín hiệu kết nối hoặc bucket health từ API.',
      destructivePurgeBlocked: true,
    });
  }

  if (!inventory.inventoryComplete) {
    alerts.push({
      id: 'storage-inventory-incomplete',
      category: STORAGE_ALERT_CATEGORY.ORPHAN,
      severity: STORAGE_ALERT_SEVERITY.UNVERIFIED,
      title: 'Inventory MinIO chưa đầy đủ',
      detail: overview.minioConnected === true && overview.bucketHealthy === true && inventory.scanLimit
        ? `Đợt quét bị giới hạn ở ${inventory.scanLimit} object; số orphan chỉ là số quan sát được.`
        : 'Không có inventory thành công hoặc API chưa cung cấp bằng chứng rằng inventory đã được quét đầy đủ.',
      destructivePurgeBlocked: true,
    });
  } else if (!inventory.verified) {
    alerts.push({
      id: 'storage-orphan-metrics-unavailable',
      category: STORAGE_ALERT_CATEGORY.ORPHAN,
      severity: STORAGE_ALERT_SEVERITY.UNVERIFIED,
      title: 'Orphan measurements are unavailable',
      detail: 'Inventory coverage is marked complete but one or more count/byte measurements are missing.',
      destructivePurgeBlocked: true,
    });
  }

  if (toNonNegativeNumber(overview.integrityFailedFiles, 0) > 0) {
    alerts.push({
      id: 'storage-integrity-failure',
      category: STORAGE_ALERT_CATEGORY.INTEGRITY,
      severity: STORAGE_ALERT_SEVERITY.CRITICAL,
      title: 'Storage API báo file lỗi toàn vẹn',
      detail: `Số file INTEGRITY_FAILED được báo cáo: ${Math.floor(overview.integrityFailedFiles)}.`,
      destructivePurgeBlocked: true,
    });
  }
  if (toNonNegativeNumber(overview.stalePendingUploadsCount, 0) > 0) {
    alerts.push({
      id: 'storage-stale-pending-signal',
      category: STORAGE_ALERT_CATEGORY.ORPHAN,
      severity: STORAGE_ALERT_SEVERITY.WARNING,
      title: 'Có phiên upload pending đã quá hạn',
      detail: `Số phiên được API báo cáo: ${Math.floor(overview.stalePendingUploadsCount)}.`,
      destructivePurgeBlocked: true,
    });
  }

  if (!capacityVerified) {
    alerts.push({
      id: 'storage-capacity-policy-unavailable',
      category: STORAGE_ALERT_CATEGORY.CAPACITY,
      severity: STORAGE_ALERT_SEVERITY.UNVERIFIED,
      title: 'Chưa có quota/policy đã duyệt để đánh giá capacity',
      detail: 'Số byte được đo vẫn có thể xem; không có quota hoặc ngưỡng capacity được API xác nhận.',
      destructivePurgeBlocked: true,
    });
  }
  alerts.push({
    id: 'storage-alert-threshold-policy-unavailable',
    category: STORAGE_ALERT_CATEGORY.CAPACITY,
    severity: STORAGE_ALERT_SEVERITY.UNVERIFIED,
    title: 'Alert thresholds chưa được cung cấp bởi policy có thẩm quyền',
    detail: 'Capacity, orphan và growth được giữ dưới dạng source signals; không tự đặt ngưỡng cảnh báo.',
    destructivePurgeBlocked: true,
  });

  const hasCritical = alerts.some((alert) => alert.severity === STORAGE_ALERT_SEVERITY.CRITICAL);
  const hasWarning = alerts.some((alert) => alert.severity === STORAGE_ALERT_SEVERITY.WARNING);
  const hasUnverified = alerts.some((alert) => alert.severity === STORAGE_ALERT_SEVERITY.UNVERIFIED)
    || !growth.verified;
  const status = hasCritical ? STORAGE_ALERT_SEVERITY.CRITICAL
    : hasWarning ? STORAGE_ALERT_SEVERITY.WARNING
      : hasUnverified ? STORAGE_ALERT_SEVERITY.UNVERIFIED
        : STORAGE_ALERT_SEVERITY.HEALTHY;

  return {
    status,
    verified: status === STORAGE_ALERT_SEVERITY.HEALTHY,
    bucketName: redactSensitiveObjectRef(overview.bucketName) || null,
    canConfigureThresholds: false,
    canTriggerSafeCleanup: false,
    autoPurgeAllowed: false,
    thresholds: null,
    capacity: {
      verified: capacityVerified,
      trackedMediaBytes,
      minioObservedBytes,
      quotaBytes,
      capacityUsagePct,
    },
    orphanMetrics: inventory,
    growth,
    alerts,
  };
}
