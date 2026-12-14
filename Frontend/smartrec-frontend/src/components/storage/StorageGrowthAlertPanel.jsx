import React, { useMemo } from 'react';
import {
  STORAGE_ALERT_CATEGORY,
  STORAGE_ALERT_SEVERITY,
  evaluateStorageHealthAlerts,
} from '../../services/storageAlertEvaluator';
import { formatBytes } from '../../services/storageAdminService';

const STATUS_STYLES = {
  [STORAGE_ALERT_SEVERITY.HEALTHY]: 'bg-emerald-950/50 text-emerald-300 border-emerald-500/40',
  [STORAGE_ALERT_SEVERITY.WARNING]: 'bg-amber-950/50 text-amber-300 border-amber-500/40',
  [STORAGE_ALERT_SEVERITY.CRITICAL]: 'bg-rose-950/50 text-rose-300 border-rose-500/45',
  [STORAGE_ALERT_SEVERITY.UNVERIFIED]: 'bg-slate-800 text-slate-300 border-slate-600/60',
};

const CATEGORY_LABELS = {
  [STORAGE_ALERT_CATEGORY.CONNECTIVITY]: 'Kết nối bucket',
  [STORAGE_ALERT_CATEGORY.CAPACITY]: 'Capacity policy',
  [STORAGE_ALERT_CATEGORY.ORPHAN]: 'Inventory / upload',
  [STORAGE_ALERT_CATEGORY.GROWTH]: 'Tăng trưởng',
  [STORAGE_ALERT_CATEGORY.INTEGRITY]: 'Toàn vẹn',
};

function formatCount(value) {
  return Number.isFinite(value) ? Math.floor(value).toLocaleString('vi-VN') : '—';
}

function formatMeasuredBytes(value) {
  return value === null || value === undefined ? '—' : formatBytes(value);
}

export default function StorageGrowthAlertPanel({
  overview,
  orphans = [],
  loading = false,
  dataSource = 'api',
}) {
  const report = useMemo(
    () => evaluateStorageHealthAlerts({ overview, orphans }),
    [overview, orphans]
  );
  const { status, capacity, orphanMetrics, growth, alerts } = report;
  const minioState = !overview
    ? 'Unknown'
    : overview.minioConnected === false || overview.bucketHealthy === false
      ? 'Unavailable / degraded'
      : overview.minioConnected === true && overview.bucketHealthy === true
        ? 'Responding'
        : 'Unknown';
  const inventoryLabel = orphanMetrics.inventoryComplete
    ? 'Complete scan'
    : overview?.minioConnected === true && overview?.bucketHealthy === true && orphanMetrics.scanLimit
      ? `Partial / capped at ${formatCount(orphanMetrics.scanLimit)}`
      : 'Not scanned / unavailable';

  const cards = [
    {
      title: 'MinIO observation',
      value: minioState,
      detail: `Bucket: ${report.bucketName || 'Unavailable'} · ${inventoryLabel}`,
    },
    {
      title: 'Measured bytes',
      value: formatMeasuredBytes(capacity.trackedMediaBytes),
      detail: `Tracked Media DB · MinIO scan observed: ${capacity.minioObservedBytes === null
        ? '—'
        : formatMeasuredBytes(capacity.minioObservedBytes)}`,
    },
    {
      title: 'Orphans observed in scan',
      value: overview && overview.minioConnected === true
        ? formatCount(orphanMetrics.observedOrphanObjectCount)
        : '—',
      detail: overview && overview.minioConnected === true
        ? `${formatMeasuredBytes(orphanMetrics.observedOrphanSizeBytes)} observed bytes${orphanMetrics.inventoryComplete
          ? ` · ${orphanMetrics.orphanRatioPct}% of scanned bytes`
          : ' · not a full-inventory total'}`
        : 'Unavailable until MinIO responds',
    },
    {
      title: 'Upload growth signal',
      value: growth.verified ? `${formatMeasuredBytes(growth.avgDailyGrowthBytes)} / day` : 'Unavailable',
      detail: growth.verified && growth.baselineComparable
        ? `Recent 7 days: ${formatMeasuredBytes(growth.last7dBytes)} · previous 7 days: ${formatMeasuredBytes(growth.prev7dBytes)}`
        : growth.verified
          ? `${growth.trendDays} daily points · prior baseline unavailable`
          : 'No valid daily trend source',
    },
  ];

  return (
    <section className="rounded-2xl border border-[#1b2640] bg-[#0c1324] p-4 sm:p-5 flex flex-col gap-4">
      <header className="flex flex-col md:flex-row md:items-center justify-between gap-3 pb-3 border-b border-[#162038]">
        <div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="w-1.5 h-4 bg-[#38bdf8] rounded-full inline-block" />
            <h2 className="text-sm sm:text-base font-semibold text-white">
              Storage operational signals
            </h2>
            <span
              data-testid="storage-alert-status-badge"
              className={`px-2.5 py-0.5 rounded-full text-[11px] font-semibold border ${STATUS_STYLES[status]}`}
            >
              {loading && !overview ? 'Đang tải…' : status}
            </span>
            <span className="px-2 py-0.5 rounded-full text-[10px] font-mono bg-[#090f1d] text-slate-400 border border-[#1b2742]">
              Alert thresholds: unavailable · Auto-Purge: OFF
            </span>
          </div>
          <p className="text-xs text-slate-400 mt-1 pl-3.5">
            Chỉ hiển thị số đo có nguồn; trạng thái UNVERIFIED không đồng nghĩa storage đang khỏe.
          </p>
        </div>
      </header>

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-3.5">
        {cards.map((card) => (
          <article key={card.title} className="rounded-xl border border-[#1b2742] bg-[#090f1d] p-4">
            <h3 className="text-[11px] font-semibold uppercase tracking-wider text-slate-400">
              {card.title}
            </h3>
            <p className="mt-2 text-lg font-bold font-mono text-white">{card.value}</p>
            <p className="mt-1 text-[11px] text-slate-400">{card.detail}</p>
          </article>
        ))}
      </div>

      <div className="flex flex-col gap-2">
        <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
          Source-backed signals · Source: {dataSource === 'api' ? 'API' : 'Unavailable'}
        </h3>
        {alerts.map((alert) => (
          <article
            key={alert.id}
            data-testid="storage-alert-item"
            className="rounded-xl border border-[#1b2742] bg-[#090f1d] px-4 py-3 text-xs"
          >
            <div className="flex flex-wrap items-center gap-2">
              <span className={`px-2 py-0.5 rounded-full text-[10px] font-bold border ${STATUS_STYLES[alert.severity]}`}>
                {alert.severity}
              </span>
              <span className="px-2 py-0.5 rounded bg-[#13203d] text-[#38bdf8] text-[10px] font-semibold">
                {CATEGORY_LABELS[alert.category] || alert.category}
              </span>
              <strong className="text-white">{alert.title}</strong>
            </div>
            <p className="mt-1 text-[11px] text-slate-300 leading-relaxed">{alert.detail}</p>
          </article>
        ))}
        {!alerts.length && (
          <p className="rounded-xl border border-slate-700 bg-[#090f1d] px-4 py-3 text-xs text-slate-300">
            Không có lỗi trực tiếp được báo trong snapshot này. Ngưỡng cảnh báo chưa được cấu hình; đây không phải xác nhận capacity an toàn.
          </p>
        )}
      </div>
    </section>
  );
}
