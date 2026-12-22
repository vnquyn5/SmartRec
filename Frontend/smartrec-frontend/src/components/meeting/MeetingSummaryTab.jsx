import React, { useEffect, useMemo, useState } from 'react';
import EvidenceReferences from './EvidenceReferences';
import { evidenceReferences, getSummaryViewState } from './meetingResults';

const sections = [
  ['Decisions', 'decisions', 'Chưa xác định được quyết định đã xác nhận từ transcript.'],
  ['Key Points', 'keyPoints', 'Chưa có điểm chính đủ bằng chứng để ghi nhận.'],
  ['Open Issues', 'openIssues', 'Không có nội dung nào cần xem lại theo bằng chứng hiện có.'],
  ['Next Steps', 'nextSteps', 'Chưa có bước tiếp theo đủ bằng chứng để ghi nhận.'],
];

function EvidenceList({ title, items, emptyMessage, transcripts, onEvidenceClick }) {
  return (
    <section className="rounded-xl border border-[#1b2742] bg-[#0d1526] p-4">
      <h4 className="text-xs font-bold uppercase tracking-wide text-[#38bdf8]">{title}</h4>
      {items.length === 0 ? (
        <p className="mt-2 text-xs text-slate-500">{emptyMessage}</p>
      ) : (
        <ul className="mt-2 space-y-3">
          {items.map((item, index) => {
            const refs = evidenceReferences(item);
            return (
              <li key={`${item.text || 'item'}-${index}`} className="text-xs leading-relaxed text-slate-300">
                <p>{item.text || String(item)}</p>
                {item.kind && <span className="mt-1 inline-block text-[10px] text-slate-500">{item.kind}</span>}
                <EvidenceReferences references={refs} transcripts={transcripts} onNavigate={onEvidenceClick} />
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}

function ExplainabilityPanel({ summary, transcripts, onEvidenceClick }) {
  const assessment = summary?.explainability;
  const originalItems = summary?.originalActionItems || [];
  const assessedItems = Array.isArray(assessment?.actionItems) ? assessment.actionItems : [];
  return (
    <section className="rounded-xl border border-[#1b2742] bg-[#0d1526] p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h4 className="text-xs font-bold uppercase tracking-wide text-[#38bdf8]">AI evidence assessment</h4>
        <span className="text-[10px] text-slate-500">Original AI output</span>
      </div>
      <p className="mt-2 text-xs text-slate-400">
        Evidence status is not a calibrated accuracy probability. Human corrections do not inherit an AI confidence score.
      </p>
      {(summary?.promptVersion || summary?.modelConfigVersion) && (
        <p className="mt-2 text-[10px] text-slate-500">
          Pinned prompt: {summary.promptVersion || 'unavailable'} · model config: {summary.modelConfigVersion || 'unavailable'}
        </p>
      )}
      {!assessment ? (
        <p className="mt-3 text-xs text-slate-500">Explainability assessment unavailable for this result.</p>
      ) : (
        <>
          <p className="mt-2 text-[10px] text-slate-500">
            Status: {assessment.status || 'UNKNOWN'} · calibration: {assessment.calibrationStatus || 'unavailable'}
          </p>
          {originalItems.length === 0 ? (
            <p className="mt-3 text-xs text-slate-500">No original AI action items were assessed.</p>
          ) : (
            <ul className="mt-3 space-y-3">
              {originalItems.map((item, index) => {
                const explanation = assessedItems.find((entry) => entry.actionIndex === index);
                const fields = explanation?.fields && typeof explanation.fields === 'object'
                  ? Object.entries(explanation.fields) : [];
                return (
                  <li key={`${item.title || 'item'}-${index}`} className="rounded-lg border border-[#202e49] p-3">
                    <p className="text-xs font-medium text-slate-200">{item.title || `Action item ${index + 1}`}</p>
                    {fields.length ? (
                      <ul className="mt-2 flex flex-wrap gap-2">
                        {fields.map(([name, value]) => (
                          <li key={name} className="rounded border border-[#2b3b59] px-2 py-1 text-[10px] text-slate-300">
                            {name}: {value?.status || 'UNKNOWN'}
                          </li>
                        ))}
                      </ul>
                    ) : <p className="mt-2 text-[10px] text-slate-500">Field assessment unavailable.</p>}
                    <EvidenceReferences
                      references={explanation?.resolvedSourceRefs || explanation?.sourceRefs || item.source_refs}
                      transcripts={transcripts}
                      onNavigate={onEvidenceClick}
                    />
                  </li>
                );
              })}
            </ul>
          )}
        </>
      )}
    </section>
  );
}

export default function MeetingSummaryTab({
  summary,
  llmProvider = null,
  fallbackUsed = false,
  transcripts = [],
  onEvidenceClick,
  onSaveSummary,
  onDraftChange,
  aiStatus = 'processing',
  loading = false,
  error = '',
}) {
  const viewState = getSummaryViewState({ summary, aiStatus, loading, error });
  const savedText = summary?.executiveSummary || '';
  const [draftText, setDraftText] = useState(savedText);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const [savedNotice, setSavedNotice] = useState(false);
  const isDirty = useMemo(() => draftText !== savedText, [draftText, savedText]);

  useEffect(() => {
    setDraftText(savedText);
    setSaveError('');
    setSavedNotice(false);
  }, [savedText]);

  useEffect(() => {
    onDraftChange?.(isDirty);
  }, [isDirty, onDraftChange]);

  const saveSummary = async () => {
    if (!onSaveSummary || saving || !draftText.trim()) return;
    setSaving(true);
    setSaveError('');
    setSavedNotice(false);
    try {
      await onSaveSummary(draftText);
      setSavedNotice(true);
    } catch (saveFailure) {
      setSaveError(saveFailure?.message || 'Không thể lưu review lên máy chủ.');
    } finally {
      setSaving(false);
    }
  };

  const renderExecutiveSummaryEditor = () => (
    <section className="rounded-xl border border-[#1b2742] bg-[#0d1526] p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h4 className="text-xs font-bold uppercase tracking-wide text-[#38bdf8]">Executive Summary · Human Review</h4>
        {onSaveSummary && (
          <button
            type="button"
            onClick={saveSummary}
            disabled={saving || !draftText.trim()}
            className="rounded-lg bg-blue-600 px-3 py-1.5 text-xs font-semibold text-white disabled:cursor-not-allowed disabled:opacity-50"
          >
            {saving ? 'Đang lưu…' : isDirty ? 'Lưu review' : 'Xác nhận Review–Save'}
          </button>
        )}
      </div>
      {onSaveSummary ? (
        <textarea
          value={draftText}
          onChange={(event) => {
            setDraftText(event.target.value);
            setSaveError('');
            setSavedNotice(false);
          }}
          placeholder="Nhập tóm tắt cuộc họp để lưu review (mở khóa sửa transcript và đồng bộ công việc)..."
          rows={5}
          aria-label="Executive Summary đã review"
          className="mt-2 w-full resize-y rounded-lg border border-[#253559] bg-[#080e1d] p-3 text-sm leading-relaxed text-slate-200 focus:border-[#38bdf8] focus:outline-none"
        />
      ) : (
        <p className="mt-2 whitespace-pre-wrap text-sm leading-relaxed text-slate-200">{savedText}</p>
      )}
      {isDirty && <p className="mt-2 text-xs text-amber-300">Có bản nháp chưa lưu trên Backend. Export chỉ dùng dữ liệu đã lưu.</p>}
      {savedNotice && !isDirty && <p role="status" className="mt-2 text-xs text-emerald-300">Review đã được Backend xác nhận và ghi audit.</p>}
      {saveError && <p role="alert" className="mt-2 text-xs text-rose-300">{saveError}</p>}
      <EvidenceReferences references={summary?.executiveSummaryRefs} transcripts={transcripts} onNavigate={onEvidenceClick} />
    </section>
  );

  return (
    <div className="w-full min-w-0 flex flex-col gap-4 text-slate-300">
      <header className="pb-3 border-b border-[#1b2640]">
        <h3 className="text-sm font-bold text-white">AI Summary</h3>
        {viewState === 'success' && llmProvider && (
          <p className="mt-1 text-xs text-slate-400">
            Nguồn AI: {llmProvider}{fallbackUsed ? ' (dự phòng)' : ''}
          </p>
        )}
        <p className="mt-1 text-xs text-slate-400">Tóm tắt và các nội dung được hỗ trợ bởi bằng chứng cuộc họp.</p>
      </header>

      {viewState === 'error' ? (
        <p role="alert" className="rounded-xl border border-amber-500/30 bg-amber-950/20 px-4 py-5 text-sm text-amber-200">{error}</p>
      ) : viewState === 'loading' ? (
        <p role="status" className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Đang tải kết quả AI…</p>
      ) : viewState === 'success' ? (
        <>
          {renderExecutiveSummaryEditor()}
          <ExplainabilityPanel summary={summary} transcripts={transcripts} onEvidenceClick={onEvidenceClick} />
          <div className="grid grid-cols-1 gap-3">
            {sections.map(([title, key, emptyMessage]) => (
              <EvidenceList key={key} title={title} items={summary[key] || []} emptyMessage={emptyMessage} transcripts={transcripts} onEvidenceClick={onEvidenceClick} />
            ))}
          </div>
        </>
      ) : viewState === 'processing' ? (
        <p role="status" className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Đang xử lý. AI Summary sẽ xuất hiện khi có kết quả.</p>
      ) : viewState === 'failed' ? (
        <p className="rounded-xl border border-rose-500/30 bg-rose-950/20 px-4 py-5 text-sm text-rose-200">Xử lý cuộc họp thất bại; không có AI Summary khả dụng.</p>
      ) : viewState === 'enrichment_failed' ? (
        <>
          <p role="status" className="rounded-xl border border-amber-500/30 bg-amber-950/20 px-4 py-5 text-sm text-amber-200">Xử lý transcript đã hoàn tất nhưng AI Summary không tạo được. Transcript vẫn khả dụng.</p>
          {onSaveSummary && renderExecutiveSummaryEditor()}
        </>
      ) : viewState === 'enrichment_disabled' ? (
        <>
          <p role="status" className="rounded-xl border border-amber-500/30 bg-amber-950/20 px-4 py-5 text-sm text-amber-200">Xử lý transcript đã hoàn tất nhưng AI Summary đang bị tắt. Transcript vẫn khả dụng.</p>
          {onSaveSummary && renderExecutiveSummaryEditor()}
        </>
      ) : viewState === 'unprocessed' ? (
        <p className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Cuộc họp chưa được xử lý.</p>
      ) : (
        <p className="rounded-xl border border-[#1e2742] bg-[#0c101d] px-4 py-5 text-sm text-slate-400">Xử lý âm thanh đã kết thúc nhưng AI Summary chưa khả dụng.</p>
      )}
    </div>
  );
}
