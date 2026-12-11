import React, { useEffect, useState } from 'react';
import { getMeetingReviewHistory } from '../../services/meetingReviewService';

export default function ReviewHistoryTab({ meetingId }) {
  const [entries, setEntries] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError('');
    getMeetingReviewHistory(meetingId)
      .then((response) => {
        if (!cancelled) setEntries(Array.isArray(response) ? response : []);
      })
      .catch((failure) => {
        if (!cancelled) setError(failure?.response?.data?.message || 'Không thể tải lịch sử review.');
      })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [meetingId]);

  return (
    <section className="space-y-3 text-slate-300">
      <header className="border-b border-[#1b2640] pb-3">
        <h3 className="text-sm font-bold text-white">Review history</h3>
        <p className="mt-1 text-xs text-slate-400">Audit entries use the authenticated actor and the existing Meeting audit trail.</p>
      </header>
      {loading && <p role="status" className="text-xs text-slate-400">Đang tải lịch sử…</p>}
      {error && <p role="alert" className="text-xs text-rose-300">{error}</p>}
      {!loading && !error && entries.length === 0 && <p className="text-xs text-slate-500">Chưa có thao tác review được ghi nhận.</p>}
      <ol className="space-y-2">
        {entries.map((entry) => (
          <li key={entry.id} className="rounded-lg border border-[#202e49] bg-[#0d1526] p-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-xs font-semibold text-slate-200">
                {entry.eventType === 'HUMAN_SPEAKER_RENAME' ? 'Speaker rename' : 'Human review'} · {entry.entityType || 'record'}
              </span>
              <time className="text-[10px] text-slate-500">{entry.createdAt ? new Date(entry.createdAt).toLocaleString() : 'Time unavailable'}</time>
            </div>
            <p className="mt-1 text-xs text-slate-300">{entry.fieldName || 'event'}: {entry.newValue ?? '—'}</p>
            {entry.oldValue != null && <p className="mt-1 text-[10px] text-slate-500">Previous value: {entry.oldValue}</p>}
            <p className="mt-2 break-all text-[10px] text-slate-500">
              Actor: {entry.actorId || 'unavailable'} · Job: {entry.jobId || 'unavailable'}
            </p>
          </li>
        ))}
      </ol>
    </section>
  );
}
