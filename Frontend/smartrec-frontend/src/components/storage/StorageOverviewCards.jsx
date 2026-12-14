import React from 'react';
import { formatBytes } from '../../services/storageAdminService';

function metricNumber(value) {
  if (value === null || value === undefined || value === '') return null;
  const number = Number(value);
  return Number.isFinite(number) && number >= 0 ? number : null;
}

function formatMetricBytes(value) {
  const number = metricNumber(value);
  return number === null ? '—' : formatBytes(number);
}

function formatMetricCount(value) {
  const number = metricNumber(value);
  return number === null ? '—' : Math.floor(number).toLocaleString('vi-VN');
}

export default function StorageOverviewCards({ overview, loading }) {
  if (loading && !overview) {
    return (
      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-4">
        {[1, 2, 3, 4].map((idx) => (
          <div
            key={idx}
            className="h-32 rounded-2xl border border-[#1b2640] bg-[#0c1324] animate-pulse"
          />
        ))}
      </div>
    );
  }

  if (!overview) {
    return (
      <div role="status" className="rounded-xl border border-slate-700 bg-[#0c1324] px-4 py-3 text-xs text-slate-300">
        Storage overview unavailable. No capacity or inventory totals are being inferred.
      </div>
    );
  }

  const data = overview;
  const totalBytes = metricNumber(data.totalSizeBytes);
  const uploadedBytes = metricNumber(data.uploadedSizeBytes);
  const trashedBytes = metricNumber(data.trashedSizeBytes);
  const uploadedShare = totalBytes > 0 && uploadedBytes !== null
    ? `${Math.round((uploadedBytes / totalBytes) * 100)}%`
    : totalBytes === 0 && uploadedBytes === 0 ? '0%' : '—';
  const trashedShare = totalBytes > 0 && trashedBytes !== null
    ? `${Math.round((trashedBytes / totalBytes) * 100)}%`
    : totalBytes === 0 && trashedBytes === 0 ? '0%' : '—';
  const hasCleanupSignals = [
    data.expiredTrashCount,
    data.stalePendingUploadsCount,
    data.cancelledUploadSessionsCount,
    data.orphanObjectCount,
  ].some((value) => (metricNumber(value) ?? 0) > 0);

  const cards = [
    {
      label: 'Tổng dung lượng Media (DB)',
      value: formatMetricBytes(data.totalSizeBytes),
      sub: `${formatMetricCount(data.totalFiles)} file · ${data.minioConnected === true
        ? `MinIO scan observed: ${formatMetricBytes(data.minioTotalSizeBytes)} (${formatMetricCount(data.minioObjectCount)} objects${data.minioInventoryComplete === true ? '' : ' · incomplete'})`
        : 'MinIO inventory unavailable'}`,
      accent: 'text-[#38bdf8]',
      border: 'border-[#1b2b4b]',
    },
    {
      label: 'File hoạt động (UPLOADED)',
      value: formatMetricBytes(data.uploadedSizeBytes),
      sub: `${formatMetricCount(data.uploadedFiles)} file (${uploadedShare} tổng DB) · Đang upload: ${formatMetricCount(data.uploadingFiles)}`,
      accent: 'text-[#18c99a]',
      border: 'border-[#153a38]',
    },
    {
      label: 'Thùng rác & Lỗi toàn vẹn',
      value: formatMetricBytes(data.trashedSizeBytes),
      sub: `${formatMetricCount(data.trashedFiles)} trong Trash (${trashedShare}) · Hết hạn purge: ${formatMetricCount(data.expiredTrashCount)} · Lỗi: ${formatMetricCount(data.integrityFailedFiles)}`,
      accent: 'text-[#f59e0b]',
      border: 'border-[#3d2e14]',
    },
    {
      label: 'Cleanup source signals',
      value: 'Not summed',
      sub: `${formatMetricCount(data.expiredTrashCount)} expired trash · ${formatMetricCount(data.stalePendingUploadsCount)} stale pending · ${formatMetricCount(data.orphanObjectCount)} orphan observed${data.minioInventoryComplete === true ? '' : ' (partial scan)'}`,
      accent: hasCleanupSignals ? 'text-amber-300' : 'text-slate-300',
      border: 'border-[#1b2640]',
    },
  ];

  return (
    <div className="flex flex-col gap-3">
      {data.minioWarning && (
        <div
          role="alert"
          className="rounded-xl border border-amber-500/40 bg-amber-950/30 px-4 py-2.5 text-xs text-amber-200 flex items-center justify-between gap-3"
        >
          <span>
            <strong className="font-semibold">Cảnh báo MinIO:</strong> Inventory MinIO không khả dụng; chỉ hiển thị số liệu được theo dõi từ PostgreSQL.
          </span>
        </div>
      )}

      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-4">
        {cards.map((card) => (
          <div
            key={card.label}
            className={`rounded-2xl border ${card.border} bg-[#0c1324] p-4 flex flex-col justify-between gap-2 shadow-sm`}
          >
            <span className="text-[11px] uppercase tracking-wider font-semibold text-slate-400">
              {card.label}
            </span>
            <div className={`text-2xl font-bold tracking-tight ${card.accent}`}>
              {card.value}
            </div>
            <p className="text-xs text-slate-400 leading-relaxed">{card.sub}</p>
          </div>
        ))}
      </div>
    </div>
  );
}
