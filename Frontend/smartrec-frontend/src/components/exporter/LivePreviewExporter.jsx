import React, { useEffect, useMemo, useRef, useState } from 'react';
import ExportControlsSidebar from './ExportControlsSidebar';
import DocumentA4Preview from './DocumentA4Preview';
import {
  DEFAULT_EXPORT_CONFIG,
  EXPORT_FORMATS,
  buildExportDocumentModel,
  downloadExportFile,
  generateMarkdown,
  getPresetConfig,
  printDocumentPreview,
} from '../../services/documentExporterService';
import {
  DEFAULT_WORD_OPTIONS,
  downloadDocxFile,
} from '../../services/docxGeneratorService';
import { downloadMeetingExport, getMeetingExportPreview } from '../../services/meetingExportService.js';
import {
  applyExportReportDraft,
  clearExportReportDraft,
  loadExportReportDraft,
  saveExportReportDraft,
} from '../../services/meetingReviewService.js';
import { reviewSnapshotDraftIsDirty } from '../../services/reviewSaveDraft.js';

function isReviewConfirmationError(error) {
  const code = error?.code || error?.response?.data?.code || '';
  const status = error?.status || error?.response?.status;
  return status === 409 && String(code).includes('REVIEW_NOT_CONFIRMED');
}

export default function LivePreviewExporter({
  meeting,
  speakers = [],
  speakerNameMap,
  summaryList,
  tasks,
  ocrSlides,
  defaultAuthorName = '',
  initialFormat,
  onExported,
  serverBacked = false,
  hasUnsavedReviewChanges = false,
  onServerExport,
  editableReview = false,
  onSaveReview,
}) {
  const [config, setConfig] = useState(() => ({
    ...DEFAULT_EXPORT_CONFIG,
    ...(initialFormat || serverBacked ? { format: initialFormat || 'pdf' } : {}),
    ...(serverBacked ? { sections: { metadata: true, summary: true, tasks: true, ocr: false, transcript: false } } : {}),
    authorName: defaultAuthorName,
  }));
  const [wordOptions, setWordOptions] = useState(DEFAULT_WORD_OPTIONS);
  const [notice, setNotice] = useState('');
  const [noticeType, setNoticeType] = useState('success');
  const [serverExporting, setServerExporting] = useState(false);
  const [reviewSaving, setReviewSaving] = useState(false);
  const [reviewConfirmationRequired, setReviewConfirmationRequired] = useState(false);
  const [reviewSummaryDraft, setReviewSummaryDraft] = useState(summaryList || []);
  const [reviewTasksDraft, setReviewTasksDraft] = useState(tasks || []);
  const serverExportInFlight = useRef(false);
  const [reportDraft, setReportDraft] = useState(() => loadExportReportDraft(meeting?.id));
  const [undoStack, setUndoStack] = useState([]);

  useEffect(() => {
    setReportDraft(loadExportReportDraft(meeting?.id));
    setUndoStack([]);
  }, [meeting?.id]);

  useEffect(() => {
    setReviewSummaryDraft(summaryList || []);
    setReviewTasksDraft(tasks || []);
  }, [summaryList, tasks]);

  useEffect(() => {
    if (!defaultAuthorName) return;
    setConfig((prev) => (prev.authorName ? prev : { ...prev, authorName: defaultAuthorName }));
  }, [defaultAuthorName]);

  const showNotice = (msg, type = 'success') => {
    setNotice(msg);
    setNoticeType(type);
    setTimeout(() => {
      setNotice((prev) => (prev === msg ? '' : prev));
    }, 3000);
  };

  const baseDocModel = useMemo(
    () =>
      buildExportDocumentModel({
        meeting,
        speakers,
        speakerNameMap,
        summaryList: editableReview ? reviewSummaryDraft : summaryList,
        tasks: editableReview ? reviewTasksDraft : tasks,
        ocrSlides,
        config,
      }),
    [meeting, speakers, speakerNameMap, summaryList, tasks, reviewSummaryDraft, reviewTasksDraft, editableReview, ocrSlides, config]
  );

  const docModel = useMemo(
    () => applyExportReportDraft(baseDocModel, reportDraft, config.includeCoverPage !== false),
    [baseDocModel, reportDraft, config.includeCoverPage]
  );

  const hasReportDraftEdits = Boolean(
    reportDraft.title
    || reportDraft.titleStyle
    || Object.keys(reportDraft.fields || {}).length > 0
    || Object.keys(reportDraft.fieldStyles || {}).length > 0
    || Object.keys(reportDraft.summaryOverrides || {}).length > 0
    || Object.keys(reportDraft.summaryHeadings || {}).length > 0
    || Object.keys(reportDraft.summaryStyles || {}).length > 0
    || Object.keys(reportDraft.taskOverrides || {}).length > 0
    || Object.keys(reportDraft.taskStyles || {}).length > 0
  );

  const updateReportDraft = (updater) => {
    setUndoStack((prev) => [...prev.slice(-19), reportDraft]);
    const nextDraft = typeof updater === 'function' ? updater(reportDraft) : updater;
    setReportDraft(nextDraft);
    saveExportReportDraft(meeting?.id, nextDraft);
  };

  const handleInlineEdit = ({ type, key: fieldKey, index, value, style }) => {
    const cleanVal = String(value ?? '');
    if (type === 'title') {
      const trimmed = cleanVal.trim();
      updateReportDraft((prev) => ({
        ...prev,
        title: trimmed && trimmed !== baseDocModel.title ? trimmed : null,
        titleStyle: style ?? prev.titleStyle ?? null,
      }));
      return;
    }
    if (type === 'field' && fieldKey) {
      updateReportDraft((prev) => {
        const nextFields = { ...(prev.fields || {}), [fieldKey]: cleanVal };
        const nextFieldStyles = { ...(prev.fieldStyles || {}) };
        if (style) nextFieldStyles[fieldKey] = style;
        return { ...prev, fields: nextFields, fieldStyles: nextFieldStyles };
      });
      return;
    }
    if (type === 'summary' || type === 'summary-heading') {
      const key = String(index);
      const isHeading = type === 'summary-heading';
      const original = isHeading
        ? (baseDocModel.summary?.[index]?.heading ?? '')
        : (baseDocModel.summary?.[index]?.content ?? '');
      updateReportDraft((prev) => {
        const mapName = isHeading ? 'summaryHeadings' : 'summaryOverrides';
        const nextMap = { ...(prev[mapName] || {}) };
        if (cleanVal === original) delete nextMap[key];
        else nextMap[key] = cleanVal;
        const nextStyles = { ...(prev.summaryStyles || {}) };
        if (!isHeading && style) nextStyles[key] = style;
        return { ...prev, [mapName]: nextMap, summaryStyles: nextStyles };
      });
      return;
    }
    if (type?.startsWith('task-')) {
      const field = type.replace('task-', '');
      const key = String(index);
      const original = baseDocModel.tasks?.[index]?.[field] ?? '';
      updateReportDraft((prev) => {
        const nextTaskOverrides = { ...(prev.taskOverrides || {}) };
        const currentEntry = { ...(nextTaskOverrides[key] || {}) };
        if (cleanVal === original) delete currentEntry[field];
        else currentEntry[field] = cleanVal;
        if (Object.keys(currentEntry).length === 0) delete nextTaskOverrides[key];
        else nextTaskOverrides[key] = currentEntry;

        const nextTaskStyles = { ...(prev.taskStyles || {}) };
        if (style) {
          nextTaskStyles[key] = { ...(nextTaskStyles[key] || {}), [field]: style };
        }
        return { ...prev, taskOverrides: nextTaskOverrides, taskStyles: nextTaskStyles };
      });
    }
  };

  const handleSaveReportDraft = () => {
    saveExportReportDraft(meeting?.id, reportDraft);
    showNotice('Đã lưu bản nháp báo cáo cục bộ (không ghi đè Review–Save gốc).');
  };

  const handleUndoReportDraft = () => {
    if (undoStack.length === 0) return;
    const previous = undoStack[undoStack.length - 1];
    setUndoStack((prev) => prev.slice(0, -1));
    setReportDraft(previous);
    saveExportReportDraft(meeting?.id, previous);
    showNotice('Đã hoàn tác thao tác chỉnh sửa báo cáo gần nhất.');
  };

  const handleResetReportDraft = () => {
    setUndoStack((prev) => [...prev.slice(-19), reportDraft]);
    const empty = {
      title: null,
      titleStyle: null,
      fields: {},
      fieldStyles: {},
      summaryOverrides: {},
      summaryHeadings: {},
      summaryStyles: {},
      taskOverrides: {},
      taskStyles: {},
    };
    setReportDraft(empty);
    clearExportReportDraft(meeting?.id);
    showNotice('Đã khôi phục nội dung báo cáo theo dữ liệu Review–Save gốc.');
  };

  const hasSelectedSections = Object.values(config.sections || {}).some(Boolean);
  const reviewDraftDirty = editableReview && reviewSnapshotDraftIsDirty(
    summaryList?.[0]?.content,
    reviewSummaryDraft?.[0]?.content,
    tasks || [],
    reviewTasksDraft || [],
  );
  const exportBlockedByDraft = hasUnsavedReviewChanges || reviewDraftDirty;
  const activeFormatMeta =
    EXPORT_FORMATS.find((f) => f.id === config.format) || EXPORT_FORMATS[0];

  const handleSelectTemplate = (templateId) => {
    setConfig((prev) => getPresetConfig(templateId, prev));
  };

  const handleUpdateConfig = (patch) => {
    setConfig((prev) => ({ ...prev, ...patch }));
  };

  const handleToggleSection = (sectionKey) => {
    setConfig((prev) => ({
      ...prev,
      sections: {
        ...prev.sections,
        [sectionKey]: !prev.sections?.[sectionKey],
      },
    }));
  };

  const handleUpdateSummary = (index, content) => {
    setReviewSummaryDraft((current) => current.map((item, itemIndex) =>
      itemIndex === index ? { ...item, content } : item));
  };

  const handleUpdateTask = (id, field, value) => {
    if (id == null) return;
    const viewField = field === 'title' ? 'content' : field === 'assigneeName' ? 'assignee' : field;
    setReviewTasksDraft((current) => current.map((item) =>
      String(item.id) === String(id) ? { ...item, [viewField]: value } : item));
  };

  const handleSaveReview = async () => {
    if (!editableReview || typeof onSaveReview !== 'function') return false;
    const summary = String(reviewSummaryDraft?.[0]?.content || '').trim();
    if (!summary) {
      showNotice('Không có Summary hợp lệ để Review–Save. Cuộc họp chưa có Summary AI nên chưa thể xác nhận hoặc xuất.', 'error');
      return false;
    }
    setReviewSaving(true);
    try {
      await onSaveReview({ summary, actionItems: reviewTasksDraft });
      setReviewConfirmationRequired(false);
      showNotice('Review–Save đã được xác nhận; preview Backend đã tải lại.');
      return true;
    } catch (error) {
      showNotice(error?.message || 'Không thể lưu Review lên Backend.', 'error');
      return false;
    } finally {
      setReviewSaving(false);
    }
  };

  const handleCopyMarkdown = async () => {
    if (!hasSelectedSections) return;
    const md = generateMarkdown(docModel, config);
    try {
      if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(md);
      }
      showNotice('Đã sao chép Markdown vào clipboard.');
    } catch {
      showNotice('Không thể truy cập clipboard trên trình duyệt này.');
    }
  };

  const handlePrintPdf = () => {
    if (!hasSelectedSections) return;
    const ok = printDocumentPreview(docModel, config);
    if (ok) {
      showNotice('Đang mở hộp thoại In / Lưu PDF (A4)...');
      onExported?.({ format: 'pdf', fileName: `${docModel.title}.pdf` });
    }
  };

  const handleDownloadDocx = (targetModel = docModel, targetWordOptions = wordOptions) => {
    if (!hasSelectedSections) return;
    const result = downloadDocxFile(targetModel, targetWordOptions, config);
    if (result.ok) {
      showNotice(`Đã tạo và tải xuống file Word ${result.fileName}`);
      onExported?.({ format: 'docx', fileName: result.fileName });
    }
  };

  const handleServerExport = async (format) => {
    if (!serverBacked || serverExportInFlight.current) return;
    if (exportBlockedByDraft) {
      showNotice('Lưu Summary và Action Items lên Backend trước khi xuất. Tệp tải về chỉ chứa review đã lưu.', 'error');
      return;
    }
    serverExportInFlight.current = true;
    setServerExporting(true);
    try {
      const result = onServerExport
        ? await onServerExport(format)
        : await downloadMeetingExport(meeting?.id, format);
      showNotice(`Backend đã tạo và tải ${result.fileName}.`);
      onExported?.(result);
    } catch (error) {
      if (isReviewConfirmationError(error)) setReviewConfirmationRequired(true);
      showNotice(error?.message || 'Không thể xuất báo cáo đã lưu từ Backend.', 'error');
    } finally {
      serverExportInFlight.current = false;
      setServerExporting(false);
    }
  };

  const handleConfirmReviewAndRetry = async (format = config.format) => {
    if (exportBlockedByDraft) {
      showNotice('Có thay đổi Review chưa lưu. Hãy bấm Lưu Review trước khi xác nhận snapshot.', 'error');
      return;
    }
    const saved = await handleSaveReview();
    if (!saved) return;
    try {
      await getMeetingExportPreview(meeting?.id);
      setReviewConfirmationRequired(false);
      await handleServerExport(format);
    } catch (error) {
      if (isReviewConfirmationError(error)) setReviewConfirmationRequired(true);
      showNotice(error?.message || 'Chưa tải lại được preview đã xác nhận.', 'error');
    }
  };

  const handleDownload = async () => {
    if (!hasSelectedSections) return;
    if (serverBacked && !hasReportDraftEdits) {
      await handleServerExport(config.format);
      return;
    }
    if (config.format === 'docx') {
      handleDownloadDocx(docModel, wordOptions);
      return;
    }
    const result = downloadExportFile(docModel, config);
    if (result.ok) {
      showNotice(
        result.mode === 'print'
          ? 'Đang mở hộp thoại Lưu PDF (A4)...'
          : `Đã tải xuống tệp ${result.fileName}`
      );
      onExported?.({ format: config.format, fileName: result.fileName });
    }
  };

  return (
    <div className="flex flex-col gap-4 w-full min-w-0">
      {/* Action Header Bar */}
      <div className="flex flex-col md:flex-row md:items-center justify-between gap-3 rounded-2xl border border-[#1b2640] bg-[#0c1324] px-4 py-3">
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-xs font-bold text-white truncate max-w-md">
              {docModel.title}
            </span>
            <span className="px-2 py-0.5 rounded-full text-[10px] font-semibold bg-[#13203d] text-[#38bdf8] border border-[#243b6b]">
              {activeFormatMeta.label}
            </span>
            {serverBacked && (
              <span
                className={`px-2 py-0.5 rounded-full text-[10px] font-semibold border ${
                  hasReportDraftEdits
                    ? 'bg-violet-950/50 text-violet-200 border-violet-500/40'
                    : exportBlockedByDraft
                      ? 'bg-amber-950/50 text-amber-300 border-amber-500/40'
                      : serverExporting
                        ? 'bg-sky-950/50 text-sky-300 border-sky-500/40'
                        : noticeType === 'error' && notice
                          ? 'bg-rose-950/50 text-rose-300 border-rose-500/40'
                          : 'bg-emerald-950/40 text-emerald-300 border-emerald-500/35'
                }`}
              >
                {hasReportDraftEdits
                  ? 'Bản nháp báo cáo (cục bộ)'
                  : exportBlockedByDraft
                    ? 'Chưa lưu Review'
                    : serverExporting
                      ? 'Đang xuất tệp...'
                      : noticeType === 'error' && notice
                        ? 'Lỗi xuất'
                        : 'Đã lưu Review (Chính thức)'}
              </span>
            )}
          </div>
          <p className="text-[11px] text-slate-400 mt-0.5">
            {serverBacked && editableReview
              ? 'Nhấp vào Summary hoặc Action Item để sửa nội dung. Lưu Review sẽ ghi dữ liệu chính thức; font, lề và cỡ chữ chỉ áp dụng cho preview phía client.'
              : serverBacked
                ? 'Xem trước nội dung Review đã lưu từ Backend. Tùy chọn bố cục chỉ đổi khung xem trước, không thay đổi dữ liệu đã lưu chính thức.'
              : 'Xem trước trực tiếp thời gian thực — thay đổi tùy chọn bên trái chỉ dùng trong bản xem trước tạm thời.'}
          </p>
        </div>

        {editableReview && (
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              disabled={reviewSaving || hasUnsavedReviewChanges || !String(reviewSummaryDraft?.[0]?.content || '').trim()}
              onClick={handleSaveReview}
              className="rounded-xl bg-emerald-700 px-3 py-1.5 text-xs font-semibold text-white disabled:opacity-40"
            >
              {reviewSaving ? 'Đang lưu…' : reviewDraftDirty ? 'Lưu Review' : 'Xác nhận Review–Save'}
            </button>
            {reviewDraftDirty && (
              <button
                type="button"
                disabled={reviewSaving}
                onClick={() => {
                  setReviewSummaryDraft(summaryList || []);
                  setReviewTasksDraft(tasks || []);
                }}
                className="rounded-xl border border-[#233357] px-3 py-1.5 text-xs font-semibold text-slate-200 disabled:opacity-40"
              >
                Hoàn tác
              </button>
            )}
          </div>
        )}

        <div className="flex flex-wrap items-center gap-2 shrink-0">
          {!serverBacked && <button
            type="button"
            disabled={!hasSelectedSections}
            onClick={handleCopyMarkdown}
            className="px-3 py-1.5 rounded-xl border border-[#233357] bg-[#090f1d] hover:bg-[#13203d] text-xs font-semibold text-slate-200 disabled:opacity-40 transition"
          >
            Copy Markdown
          </button>}
          {!serverBacked && <button
            type="button"
            disabled={!hasSelectedSections}
            onClick={handlePrintPdf}
            className="px-3 py-1.5 rounded-xl border border-[#233357] bg-[#090f1d] hover:bg-[#13203d] text-xs font-semibold text-[#38bdf8] disabled:opacity-40 transition"
          >
            In / Lưu PDF
          </button>}
          <button
            type="button"
            disabled={!hasSelectedSections || serverExporting}
            onClick={handleDownload}
            className="px-4 py-1.5 rounded-xl bg-[#2563eb] hover:bg-[#1d4ed8] text-xs font-semibold text-white shadow-sm disabled:opacity-40 transition"
          >
            {serverExporting ? 'Đang xuất...' : `Xuất ${activeFormatMeta.ext.toUpperCase()}`}
          </button>
        </div>
      </div>

      {(hasReportDraftEdits || undoStack.length > 0) && (
        <div
          role="status"
          className="flex flex-wrap items-center justify-between gap-3 px-4 py-2.5 rounded-xl border border-violet-500/40 bg-violet-950/25 text-xs text-violet-100"
        >
          <span>
            <strong>Chỉnh sửa trực tiếp bản báo cáo:</strong>{' '}
            {hasReportDraftEdits
              ? 'Bản xuất sẽ dùng nội dung bạn vừa sửa trên Preview (riêng biệt với dữ liệu Review–Save gốc trên Backend).'
              : 'Đã khôi phục nội dung gốc Review–Save.'}
          </span>
          <div className="flex flex-wrap items-center gap-2 shrink-0">
            {hasReportDraftEdits && (
              <button
                type="button"
                onClick={handleSaveReportDraft}
                className="px-2.5 py-1 rounded-lg border border-violet-400/40 bg-violet-900/40 hover:bg-violet-800/60 text-xs font-semibold text-white transition"
              >
                Lưu nháp báo cáo
              </button>
            )}
            <button
              type="button"
              onClick={handleUndoReportDraft}
              disabled={undoStack.length === 0}
              className="px-2.5 py-1 rounded-lg border border-[#2a3b61] bg-[#0e162a] hover:bg-[#162240] text-xs font-medium text-slate-200 disabled:opacity-40 transition"
            >
              Hoàn tác
            </button>
            {hasReportDraftEdits && (
              <button
                type="button"
                onClick={handleResetReportDraft}
                className="px-2.5 py-1 rounded-lg border border-amber-500/40 bg-amber-950/30 hover:bg-amber-900/50 text-xs font-semibold text-amber-200 transition"
              >
                Khôi phục bản gốc Review–Save
              </button>
            )}
          </div>
        </div>
      )}

      {exportBlockedByDraft && (
        <div
          role="alert"
          className="px-4 py-2.5 rounded-xl border border-amber-500/40 bg-amber-950/30 text-xs text-amber-200"
        >
          <strong>Cảnh báo chưa lưu Review:</strong> Bạn đang có thay đổi Summary hoặc Action Items chưa lưu lên Backend. Hãy bấm Lưu Review trước khi xuất để tệp tải về đồng bộ với nội dung mới nhất.
        </div>
      )}

      {notice && (
        <div
          role={noticeType === 'error' ? 'alert' : 'status'}
          className={`px-4 py-2 rounded-xl border text-xs ${noticeType === 'error'
            ? 'border-rose-500/40 bg-rose-950/30 text-rose-300'
            : 'border-emerald-500/40 bg-emerald-950/35 text-emerald-300'}`}
        >
          {notice}
        </div>
      )}
      {reviewConfirmationRequired && editableReview && !exportBlockedByDraft && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-amber-500/40 bg-amber-950/25 px-4 py-3 text-xs text-amber-200">
          <span>Backend chưa có Review-Save hợp lệ cho snapshot hiện tại.</span>
          <button
            type="button"
            disabled={reviewSaving || serverExporting}
            onClick={() => handleConfirmReviewAndRetry(config.format)}
            className="rounded-lg bg-amber-700 px-3 py-2 font-semibold text-white disabled:opacity-50"
          >
            {reviewSaving ? 'Đang xác nhận…' : 'Xác nhận Review–Save ngay và xuất lại'}
          </button>
        </div>
      )}

      {/* Split Workspace: Controls + Live Preview */}
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-4 items-stretch">
        <div className="lg:col-span-4 min-w-0">
          <ExportControlsSidebar
            config={config}
            stats={docModel.stats}
            onSelectTemplate={handleSelectTemplate}
            onUpdateConfig={handleUpdateConfig}
            onToggleSection={handleToggleSection}
            allowedFormats={serverBacked ? ['docx', 'pdf', 'csv', 'json'] : undefined}
            allowedSections={serverBacked ? ['metadata', 'summary', 'tasks'] : undefined}
            serverBacked={serverBacked}
          />
        </div>
        <div className="lg:col-span-8 min-w-0">
          <DocumentA4Preview
            docModel={docModel}
            config={config}
            wordOptions={wordOptions}
            onWordOptionsChange={setWordOptions}
            onDownloadDocx={
              serverBacked && !hasReportDraftEdits
                ? () => handleServerExport('docx')
                : () => handleDownloadDocx(docModel, wordOptions)
            }
            editableReview={editableReview}
            onUpdateSummary={handleUpdateSummary}
            onUpdateTask={handleUpdateTask}
            serverBacked={serverBacked}
            onInlineEdit={handleInlineEdit}
            reportDraft={reportDraft}
          />
        </div>
      </div>
    </div>
  );
}
