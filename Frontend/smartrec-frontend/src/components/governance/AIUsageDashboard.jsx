import React, { useMemo, useState } from 'react';
import AiUsageChart from './AiUsageChart';

const RANGE_OPTIONS = [
  { value: 'today', label: 'Hôm nay' },
  { value: '7d', label: '7 ngày' },
  { value: '30d', label: '30 ngày' },
  { value: 'all', label: 'Tất cả' },
];
const PAGE_SIZE = 8;

function formatDateTime(value) {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '—';
  return date.toLocaleString('vi-VN', {
    day: '2-digit', month: '2-digit', year: 'numeric',
    hour: '2-digit', minute: '2-digit',
  });
}

function formatCount(value) {
  return Number(value).toLocaleString('vi-VN');
}

function statusLabel(status) {
  if (status === 'success') return 'Hoàn thành';
  if (status === 'failed') return 'Thất bại';
  return 'Chưa xác định';
}

export default function AIUsageDashboard({
  usageData,
  error,
  filters,
  loading = false,
  onFiltersChange,
}) {
  const [page, setPage] = useState(1);
  const allLogs = Array.isArray(usageData?.logs) ? usageData.logs : [];
  const logs = useMemo(() => {
    const now = Date.now();
    const cutoff = filters.range === 'today'
      ? new Date(new Date(now).setHours(0, 0, 0, 0)).getTime()
      : filters.range === '7d' ? now - 7 * 24 * 60 * 60 * 1000
        : filters.range === '30d' ? now - 30 * 24 * 60 * 60 * 1000 : 0;
    const keyword = String(filters.search || '').trim().toLowerCase();
    return allLogs.filter((log) => {
      const createdAt = new Date(log.createdAt).getTime();
      if (cutoff && Number.isFinite(createdAt) && createdAt < cutoff) return false;
      if (keyword && !`${log.meetingTitle || ''} ${log.stage || ''}`.toLowerCase().includes(keyword)) return false;
      return true;
    });
  }, [allLogs, filters.range, filters.search]);

  const knownStatuses = logs.filter((log) => log.status === 'success' || log.status === 'failed');
  const successCount = logs.filter((log) => log.status === 'success').length;
  const failedCount = logs.filter((log) => log.status === 'failed').length;
  const totalPages = Math.max(1, Math.ceil(logs.length / PAGE_SIZE));
  const safePage = Math.min(page, totalPages);
  const visibleLogs = logs.slice((safePage - 1) * PAGE_SIZE, safePage * PAGE_SIZE);

  const updateFilter = (patch) => {
    setPage(1);
    onFiltersChange?.({ ...filters, ...patch });
  };

  return (
    <section className="flex flex-col gap-5" aria-label="AI Usage">
      {error && (
        <p role="alert" className="rounded-xl border border-rose-500/40 bg-rose-950/25 px-4 py-3 text-sm text-rose-200">
          {error.status === 401
            ? 'Phiên đăng nhập không hợp lệ. Đăng nhập lại để xem mức sử dụng AI.'
            : error.status === 403
              ? 'Tài khoản hiện tại không có quyền xem dữ liệu này.'
              : error.message || 'Không thể tải mức sử dụng AI từ Backend.'}
        </p>
      )}

      <div className="rounded-2xl border border-[#1b2640] bg-[#0c1324] p-4 flex flex-wrap items-center gap-3 text-xs">
        <div className="inline-flex rounded-xl bg-[#090f1d] border border-[#1d2b4a] p-1" aria-label="Khoảng thời gian">
          {RANGE_OPTIONS.map((option) => (
            <button
              key={option.value}
              type="button"
              aria-pressed={filters.range === option.value}
              onClick={() => updateFilter({ range: option.value })}
              className={`px-3 py-1 rounded-lg font-medium transition ${filters.range === option.value
                ? 'bg-[#2563eb] text-white shadow-sm'
                : 'text-slate-400 hover:text-white'}`}
            >
              {option.label}
            </button>
          ))}
        </div>
        <label className="relative flex-1 min-w-[200px]">
          <span className="sr-only">Tìm theo cuộc họp hoặc loại tác vụ</span>
          <input
            type="search"
            value={filters.search || ''}
            onChange={(event) => updateFilter({ search: event.target.value })}
            placeholder="Tìm cuộc họp hoặc loại tác vụ..."
            className="w-full h-9 px-3 rounded-xl bg-[#090f1d] border border-[#223254] text-slate-200 placeholder-slate-500 focus:outline-none focus:border-[#38bdf8]"
          />
        </label>
      </div>

      {!loading && !error && logs.length === 0 && (
        <p role="status" className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-3 text-sm text-slate-300">
          {allLogs.length === 0
            ? 'Backend chưa có bản ghi sử dụng AI cho workspace này.'
            : 'Không có bản ghi phù hợp với bộ lọc.'}
        </p>
      )}

      <div className="grid grid-cols-1 sm:grid-cols-3 gap-4">
        {[
          ['Lượt xử lý AI', loading ? '…' : formatCount(logs.length), 'Bản ghi trong khoảng thời gian đã chọn'],
          ['Hoàn thành đã ghi nhận', loading ? '…' : knownStatuses.length ? formatCount(successCount) : '—', 'Chỉ tính trạng thái được Backend ghi nhận'],
          ['Thất bại đã ghi nhận', loading ? '…' : knownStatuses.length ? formatCount(failedCount) : '—', 'Trạng thái chưa rõ không được tính là 0'],
        ].map(([label, value, hint]) => (
          <div key={label} className="rounded-2xl border border-[#1b2640] bg-[#0c1324] p-4 shadow-md">
            <div className="text-[11px] font-medium text-slate-400">{label}</div>
            <div className="text-xl font-bold text-white mt-1.5">{value}</div>
            <div className="text-[11px] text-slate-400 mt-1">{hint}</div>
          </div>
        ))}
      </div>

      {!loading && !error && usageData && (
        <AiUsageChart
          dailySeries={usageData.dailySeries || []}
          modelBreakdown={usageData.modelBreakdown || []}
          summary={usageData.summary || {}}
        />
      )}

      <div className="rounded-2xl border border-[#1b2640] bg-[#0c1324] overflow-hidden">
        <div className="px-4 py-3 border-b border-[#18233c] flex items-center justify-between gap-3">
          <h2 className="text-sm font-semibold text-white">Lịch sử sử dụng</h2>
          <span className="text-[11px] text-slate-400">{loading ? 'Đang tải…' : `${formatCount(logs.length)} lượt`}</span>
        </div>
        <div className="overflow-x-auto">
          <table className="w-full text-left text-xs">
            <thead className="bg-[#0a1020] text-slate-400">
              <tr>
                <th className="px-4 py-3 font-medium">Cuộc họp</th>
                <th className="px-4 py-3 font-medium">Hoạt động</th>
                <th className="px-4 py-3 font-medium">Thời gian</th>
                <th className="px-4 py-3 font-medium">Trạng thái</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[#152039]">
              {visibleLogs.map((log, index) => (
                <tr key={log.id || log.jobId || `${log.createdAt}-${index}`} className="hover:bg-[#101a32]/70">
                  <td className="px-4 py-3 text-slate-200">{log.meetingTitle || 'Cuộc họp'}</td>
                  <td className="px-4 py-3 text-slate-300">{log.stage || '—'}</td>
                  <td className="px-4 py-3 text-slate-400 whitespace-nowrap">{formatDateTime(log.createdAt)}</td>
                  <td className="px-4 py-3">
                    <span className={`px-2 py-1 rounded-full border ${log.status === 'success'
                      ? 'border-emerald-500/30 bg-emerald-950/30 text-emerald-300'
                      : log.status === 'failed'
                        ? 'border-rose-500/30 bg-rose-950/30 text-rose-300'
                        : 'border-slate-600/40 bg-slate-900 text-slate-400'}`}>
                      {statusLabel(log.status)}
                    </span>
                  </td>
                </tr>
              ))}
              {!loading && visibleLogs.length === 0 && (
                <tr><td colSpan={4} className="px-4 py-8 text-center text-slate-400">Chưa có dữ liệu để hiển thị.</td></tr>
              )}
            </tbody>
          </table>
        </div>
        {logs.length > PAGE_SIZE && (
          <div className="px-4 py-3 border-t border-[#18233c] flex justify-end items-center gap-2 text-xs">
            <button type="button" disabled={safePage <= 1} onClick={() => setPage((value) => Math.max(1, value - 1))}
              className="px-3 py-1.5 rounded-lg border border-[#223254] text-slate-300 disabled:opacity-40">Trước</button>
            <span className="text-slate-400">{safePage}/{totalPages}</span>
            <button type="button" disabled={safePage >= totalPages} onClick={() => setPage((value) => Math.min(totalPages, value + 1))}
              className="px-3 py-1.5 rounded-lg border border-[#223254] text-slate-300 disabled:opacity-40">Sau</button>
          </div>
        )}
      </div>
    </section>
  );
}
