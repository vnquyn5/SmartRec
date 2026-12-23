import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  analyzeMeetingTemplate,
  deleteMeetingTemplate,
  downloadConfirmedCustomReport,
  downloadMappedTemplate,
  getMeetingExportPreview,
  listMeetingTemplates,
  mapMeetingTemplate,
  renameMeetingTemplate,
  requestCustomMeetingReport,
  uploadMeetingTemplate,
} from '../../services/meetingExportService.js';
import {
  buildManualTemplateMapping,
  formatTemplateError,
  isAiTemplateMappingFailure,
  isTemplateReviewConfirmationError,
} from './templateExportHelpers.js';

const PANEL = 'rounded-xl border border-[#1b2742] bg-[#0c101d] p-4 sm:p-5';
const INPUT = 'w-full rounded-lg border border-[#24304b] bg-[#070b19] px-3 py-2 text-sm text-slate-100 placeholder:text-slate-500 focus:outline-none focus:border-[#38bdf8]';
const BUTTON = 'rounded-lg border border-[#294267] bg-[#12203a] px-3 py-2 text-xs font-semibold text-sky-200 hover:bg-[#182b4c] disabled:cursor-not-allowed disabled:opacity-50';

function safeMessage(error, fallback) {
  const message = error?.message;
  return typeof message === 'string' && message.length < 300 ? message : fallback;
}

export default function SmartExporterTools({ meetingId, reviewReady, templateOnly = false, onConfirmReviewSave }) {
  const [templates, setTemplates] = useState([]);
  const [selectedTemplateId, setSelectedTemplateId] = useState('system');
  const [templateName, setTemplateName] = useState('');
  const [renameName, setRenameName] = useState('');
  const [templateFile, setTemplateFile] = useState(null);
  const [templatesLoading, setTemplatesLoading] = useState(false);
  const [templateBusy, setTemplateBusy] = useState(false);
  const [templateError, setTemplateError] = useState('');
  const [templateNotice, setTemplateNotice] = useState('');
  const [reviewConfirmationRequired, setReviewConfirmationRequired] = useState(false);
  const [confirmingReview, setConfirmingReview] = useState(false);
  const [analysis, setAnalysis] = useState(null);
  const [mapping, setMapping] = useState(null);
  const [mappingValues, setMappingValues] = useState({});
  const [mappingConfirmed, setMappingConfirmed] = useState(false);

  const [prompt, setPrompt] = useState('');
  const [customBusy, setCustomBusy] = useState(false);
  const [customError, setCustomError] = useState('');
  const [customReport, setCustomReport] = useState(null);
  const [draftContent, setDraftContent] = useState('');
  const [draftConfirmed, setDraftConfirmed] = useState(false);
  const [exportBusy, setExportBusy] = useState(false);
  const mappingRequest = useRef(null);
  const customRequest = useRef(null);

  const selectedTemplate = useMemo(
    () => templates.find((item) => item.id === selectedTemplateId) || null,
    [templates, selectedTemplateId],
  );

  useEffect(() => {
    if (!meetingId) {
      setTemplates([]);
      setSelectedTemplateId('system');
      return undefined;
    }
    const controller = new AbortController();
    setTemplatesLoading(true);
    setTemplateError('');
    listMeetingTemplates(meetingId, { signal: controller.signal })
      .then((result) => {
        if (controller.signal.aborted) return;
        const list = Array.isArray(result) ? result : [];
        setTemplates(list);
        setSelectedTemplateId((current) => current === 'system' || list.some((item) => item.id === current)
          ? current : 'system');
      })
      .catch((error) => {
        if (!controller.signal.aborted) setTemplateError(formatTemplateError(error, 'Không thể tải biểu mẫu đã lưu.'));
      })
      .finally(() => {
        if (!controller.signal.aborted) setTemplatesLoading(false);
      });
    return () => controller.abort();
  }, [meetingId]);

  useEffect(() => () => {
    mappingRequest.current?.abort();
    customRequest.current?.abort();
  }, [meetingId]);

  useEffect(() => {
    setAnalysis(null);
    setMapping(null);
    setMappingValues({});
    setMappingConfirmed(false);
    setTemplateBusy(false);
    setCustomReport(null);
    setDraftContent('');
    setDraftConfirmed(false);
    setCustomBusy(false);
    setCustomError('');
  }, [meetingId]);

  const refreshTemplates = async (preferId) => {
    const result = await listMeetingTemplates(meetingId);
    const list = Array.isArray(result) ? result : [];
    setTemplates(list);
    if (preferId && list.some((item) => item.id === preferId)) setSelectedTemplateId(preferId);
  };

  const handleUpload = async (event) => {
    event.preventDefault();
    if (!templateFile || !templateName.trim()) return;
    setTemplateBusy(true);
    setTemplateError('');
    setTemplateNotice('');
    try {
      const saved = await uploadMeetingTemplate(meetingId, templateFile, templateName.trim());
      await refreshTemplates(saved.id);
      setTemplateFile(null);
      setTemplateName('');
      setAnalysis(null);
      setMapping(null);
      setTemplateNotice('Biểu mẫu DOCX đã được kiểm tra và lưu trong kho của bạn.');
    } catch (error) {
      setTemplateError(formatTemplateError(error, 'Không thể tải và lưu biểu mẫu DOCX.'));
    } finally {
      setTemplateBusy(false);
    }
  };

  const handleRename = async () => {
    if (!selectedTemplate || !renameName.trim()) return;
    setTemplateBusy(true);
    setTemplateError('');
    try {
      const updated = await renameMeetingTemplate(meetingId, selectedTemplate.id, renameName.trim());
      await refreshTemplates(updated.id);
      setRenameName('');
      setTemplateNotice('Đã cập nhật tên biểu mẫu.');
    } catch (error) {
      setTemplateError(formatTemplateError(error, 'Không thể đổi tên biểu mẫu.'));
    } finally {
      setTemplateBusy(false);
    }
  };

  const handleDelete = async () => {
    if (!selectedTemplate || !window.confirm(`Xóa biểu mẫu “${selectedTemplate.name}”?`)) return;
    setTemplateBusy(true);
    setTemplateError('');
    try {
      await deleteMeetingTemplate(meetingId, selectedTemplate.id);
      await refreshTemplates();
      setSelectedTemplateId('system');
      setAnalysis(null);
      setMapping(null);
      setTemplateNotice('Biểu mẫu đã được xóa khỏi danh sách của bạn.');
    } catch (error) {
      setTemplateError(formatTemplateError(error, 'Không thể xóa biểu mẫu.'));
    } finally {
      setTemplateBusy(false);
    }
  };

  const handleMap = async () => {
    if (!selectedTemplate || (!templateOnly && !reviewReady)) return;
    mappingRequest.current?.abort();
    const controller = new AbortController();
    mappingRequest.current = controller;
    setTemplateBusy(true);
    setTemplateError('');
    setTemplateNotice('');
    setMapping(null);
    setMappingValues({});
    setMappingConfirmed(false);
    let structure = null;
    try {
      structure = await analyzeMeetingTemplate(meetingId, selectedTemplate.id, { signal: controller.signal });
      if (controller.signal.aborted) return;
      setAnalysis(structure);
      const result = await mapMeetingTemplate(meetingId, selectedTemplate.id, { signal: controller.signal });
      if (controller.signal.aborted) return;
      setMapping(result);
      setMappingValues(Object.fromEntries((result?.mappings || []).map((item) => [item.fieldId, item.value || ''])));
    } catch (error) {
      if (!controller.signal.aborted) {
        if (isTemplateReviewConfirmationError(error)) setReviewConfirmationRequired(true);
        if (structure && isAiTemplateMappingFailure(error)) {
          const manualMapping = buildManualTemplateMapping(structure.fields || []);
          setAnalysis(structure);
          setMapping(manualMapping);
          setMappingValues(Object.fromEntries(manualMapping.mappings.map((item) => [item.fieldId, ''])));
          setTemplateNotice('AI không tạo được gợi ý. Các trường bên dưới đang để trống để bạn tự mapping.');
        }
        setTemplateError(formatTemplateError(error, 'Không thể phân tích hoặc đối chiếu biểu mẫu.'));
      }
    } finally {
      if (mappingRequest.current === controller) {
        mappingRequest.current = null;
        setTemplateBusy(false);
      }
    }
  };

  const handleTemplateExport = async () => {
    if (!selectedTemplate || !mappingConfirmed) return;
    setExportBusy(true);
    setTemplateError('');
    try {
      const fields = Object.entries(mappingValues)
        .filter(([, value]) => String(value || '').trim())
        .map(([fieldId, value]) => ({ fieldId, value: String(value) }));
      await downloadMappedTemplate(meetingId, selectedTemplate.id, fields);
    } catch (error) {
      if (isTemplateReviewConfirmationError(error)) setReviewConfirmationRequired(true);
      setTemplateError(formatTemplateError(error, 'Không thể tạo DOCX từ biểu mẫu.'));
    } finally {
      setExportBusy(false);
    }
  };

  const handleConfirmReviewForTemplate = async () => {
    if (!onConfirmReviewSave || confirmingReview) return;
    setConfirmingReview(true);
    setTemplateError('');
    try {
      await onConfirmReviewSave();
      await getMeetingExportPreview(meetingId);
      setReviewConfirmationRequired(false);
      setTemplateNotice('Review-Save đã xác nhận. Hãy phân tích và đối chiếu biểu mẫu để tiếp tục.');
    } catch (error) {
      if (isTemplateReviewConfirmationError(error)) setReviewConfirmationRequired(true);
      setTemplateError(formatTemplateError(error, 'Không thể xác nhận Review-Save cho template.'));
    } finally {
      setConfirmingReview(false);
    }
  };

  const handleCustomReport = async (event) => {
    event.preventDefault();
    if (!reviewReady || !prompt.trim()) return;
    const controller = new AbortController();
    customRequest.current?.abort();
    customRequest.current = controller;
    setCustomBusy(true);
    setCustomError('');
    setCustomReport(null);
    setDraftConfirmed(false);
    try {
      const result = await requestCustomMeetingReport(meetingId, prompt.trim(), { signal: controller.signal });
      if (controller.signal.aborted) return;
      setCustomReport(result);
      setDraftContent((result?.sections || []).map((section) => {
        const sources = (section.sourceRefs || []).join(', ');
        return `${section.heading}\n${section.content}${sources ? `\nNguồn tham chiếu: ${sources}` : ''}`;
      }).join('\n\n'));
    } catch (error) {
      if (!controller.signal.aborted) setCustomError(safeMessage(error, 'Không thể tạo bản nháp bằng AI nội bộ.'));
    } finally {
      if (customRequest.current === controller) {
        customRequest.current = null;
        setCustomBusy(false);
      }
    }
  };

  const handleCustomDownload = async () => {
    if (!draftConfirmed || !draftContent.trim()) return;
    setExportBusy(true);
    setCustomError('');
    try {
      await downloadConfirmedCustomReport(meetingId, draftContent);
    } catch (error) {
      setCustomError(safeMessage(error, 'Không thể xuất bản nháp đã xác nhận.'));
    } finally {
      setExportBusy(false);
    }
  };

  return (
    <section className="flex flex-col gap-4" aria-label={templateOnly ? 'Biểu mẫu DOCX cá nhân' : 'Công cụ Smart Exporter'}>
      {!templateOnly && <div className={PANEL}>
        <div className="flex flex-col gap-1">
          <h2 className="text-base font-semibold text-white">Yêu cầu báo cáo riêng</h2>
          <p className="text-xs text-slate-400">Dùng dữ liệu của phiên bản đã Review-Save. Kết quả là bản nháp có dẫn chiếu, không ghi đè Summary hoặc Review.</p>
        </div>
        <form className="mt-3 flex flex-col gap-2" onSubmit={handleCustomReport}>
          <textarea
            value={prompt}
            onChange={(event) => setPrompt(event.target.value.slice(0, 3000))}
            maxLength={3000}
            rows={3}
            className={INPUT}
            placeholder="Ví dụ: Tóm tắt quyết định, công việc và hạn hoàn thành cho lãnh đạo…"
            aria-label="Yêu cầu báo cáo riêng"
            disabled={!reviewReady || customBusy}
          />
          <div className="flex items-center justify-between gap-3">
            <span className="text-[11px] text-slate-500">{prompt.length}/3000 ký tự · Local AI</span>
            <button type="submit" className={BUTTON} disabled={!reviewReady || customBusy || !prompt.trim()}>
              {customBusy ? 'Đang tạo bản nháp…' : 'Tạo bản nháp'}
            </button>
          </div>
        </form>
        {!reviewReady && <p className="mt-2 text-xs text-amber-200">Cần có Review-Save hợp lệ trước khi tạo báo cáo AI.</p>}
        {customError && <p role="alert" className="mt-2 text-xs text-rose-200">{customError}</p>}
        {customReport && (
          <div className="mt-4 flex flex-col gap-3 border-t border-[#1b2742] pt-4">
            <p className="text-xs text-amber-200">Bản nháp · cần đọc và xác nhận trước khi xuất · model {customReport.modelIdentifier || 'Local'}</p>
            {(customReport.sections || []).map((section, index) => (
              <div key={`${section.heading}-${index}`} className="rounded-lg border border-[#1b2742] bg-[#080d19] p-3">
                <h3 className="text-sm font-medium text-slate-100">{section.heading}</h3>
                <p className="mt-1 whitespace-pre-wrap text-xs leading-5 text-slate-300">{section.content}</p>
                <p className="mt-2 text-[10px] text-slate-500">Nguồn: {(section.sourceRefs || []).join(', ')}</p>
              </div>
            ))}
            {(customReport.missingInformation || []).length > 0 && (
              <p className="text-xs text-amber-200">Thiếu thông tin: {customReport.missingInformation.join(' · ')}</p>
            )}
            <label className="text-xs text-slate-300">Nội dung sẽ xuất (có thể chỉnh sửa)
              <textarea
                value={draftContent}
                onChange={(event) => { setDraftContent(event.target.value.slice(0, 12000)); setDraftConfirmed(false); }}
                rows={7}
                maxLength={12000}
                className={`${INPUT} mt-1`}
                aria-label="Chỉnh sửa bản nháp báo cáo"
              />
            </label>
            <div className="flex flex-wrap items-center gap-2">
              <button type="button" className={BUTTON} onClick={() => setDraftConfirmed(true)} disabled={!draftContent.trim()}>
                Tôi đã xem và xác nhận nội dung
              </button>
              <button type="button" className={BUTTON} onClick={handleCustomDownload}
                disabled={!draftConfirmed || exportBusy || !draftContent.trim()}>
                {exportBusy ? 'Đang tạo DOCX…' : 'Xuất DOCX theo mẫu hệ thống'}
              </button>
            </div>
            {draftConfirmed && <span role="status" className="text-xs text-emerald-300">Nội dung đã được xác nhận cho lần xuất này; không lưu vào Review.</span>}
          </div>
        )}
      </div>}

      <div className={PANEL}>
        <div className="flex flex-col gap-1">
          <h2 className="text-base font-semibold text-white">Biểu mẫu DOCX</h2>
          <p className="text-xs text-slate-400">Biểu mẫu riêng được lưu theo tài khoản và kiểm tra lại quyền sở hữu mỗi lần dùng. Mẫu người dùng chỉ xuất DOCX.</p>
        </div>
        <label className="mt-3 block text-xs text-slate-300">Chọn mẫu cho luồng này
          <select className={`${INPUT} mt-1`} value={selectedTemplateId} onChange={(event) => {
            setSelectedTemplateId(event.target.value); setAnalysis(null); setMapping(null); setMappingConfirmed(false);
          }} aria-label="Chọn mẫu xuất báo cáo">
            <option value="system">Mẫu hệ thống · Biên bản SmartRec mặc định</option>
            {templates.map((template) => <option key={template.id} value={template.id}>{template.name}</option>)}
          </select>
        </label>
        {templatesLoading && <p role="status" className="mt-2 text-xs text-slate-400">Đang tải biểu mẫu…</p>}
        {selectedTemplateId === 'system' ? (
          <p className="mt-2 text-xs text-slate-400">Mẫu hệ thống hiện có: biên bản SmartRec mặc định. Các định dạng Word, PDF, CSV và JSON vẫn được chọn riêng trong bảng xuất phía trên.</p>
        ) : selectedTemplate && (
          <div className="mt-3 flex flex-wrap gap-2">
            <button type="button" className={BUTTON} onClick={() => setRenameName(selectedTemplate.name)} disabled={templateBusy}>Đổi tên</button>
            <button type="button" className={BUTTON} onClick={handleDelete} disabled={templateBusy}>Xóa mẫu</button>
            <button type="button" className={BUTTON} onClick={handleMap} disabled={(!templateOnly && !reviewReady) || templateBusy}>
              {templateBusy ? 'Đang phân tích…' : 'Phân tích và đối chiếu dữ liệu'}
            </button>
          </div>
        )}

        {selectedTemplateId !== 'system' && selectedTemplate && renameName && (
          <div className="mt-2 flex gap-2">
            <input className={INPUT} value={renameName} onChange={(event) => setRenameName(event.target.value)} maxLength={100} aria-label="Tên biểu mẫu mới" />
            <button type="button" className={BUTTON} onClick={handleRename} disabled={templateBusy}>Đổi tên</button>
          </div>
        )}

        <form className="mt-4 flex flex-col gap-2 border-t border-[#1b2742] pt-4" onSubmit={handleUpload}>
          <h3 className="text-xs font-semibold text-slate-200">Tải biểu mẫu DOCX lên</h3>
          <div className="grid gap-2 sm:grid-cols-[1fr_1fr_auto]">
            <input className={INPUT} value={templateName} onChange={(event) => setTemplateName(event.target.value)} maxLength={100} placeholder="Tên biểu mẫu" aria-label="Tên biểu mẫu mới" />
            <input className={`${INPUT} file:mr-2 file:rounded file:border-0 file:bg-[#182b4c] file:px-2 file:py-1 file:text-xs file:font-semibold file:text-slate-100`} type="file" accept=".docx,application/vnd.openxmlformats-officedocument.wordprocessingml.document" onChange={(event) => {
              const file = event.target.files?.[0] || null;
              setTemplateFile(file);
              if (file && !templateName.trim()) setTemplateName(file.name.replace(/\.docx$/i, ''));
            }} aria-label="Chọn tệp DOCX biểu mẫu" />
            <button type="submit" className={BUTTON} disabled={!templateFile || !templateName.trim() || templateBusy}>
              {templateBusy ? 'Đang lưu…' : 'Lưu biểu mẫu'}
            </button>
          </div>
          <p className="text-[11px] text-slate-500">DOCX tối đa 10 MB; macro và liên kết ngoài bị từ chối.</p>
        </form>

        {analysis && (
          <div className="mt-3 flex flex-col gap-2 text-xs text-slate-300">
            <p>Đã nhận diện {analysis.fields?.length || 0} trường trong đoạn và bảng. Bảng action item: {analysis.actionItemTableSupported ? 'có thể điền từ Review' : 'không phát hiện cấu trúc được hỗ trợ'}.</p>
            {analysis.warnings?.map((warning) => <p key={warning} className="text-amber-200">Cấu trúc cần lưu ý: {warning}</p>)}
            {(analysis.structure || []).length > 0 && (
              <details className="rounded-lg border border-[#1b2742] bg-[#080d19] p-3">
                <summary className="cursor-pointer text-slate-300">Cấu trúc được trích xuất ({analysis.structure.length} mục)</summary>
                <div className="mt-2 max-h-48 overflow-auto">
                  {(analysis.structure || []).slice(0, 40).map((item, index) => (
                    <p key={`${item.location}-${index}`} className="border-t border-[#1b2742] py-1.5 text-[11px]">
                      <span className="text-sky-300">{item.elementType}{item.heading ? ' / heading' : ''}</span>
                      <span className="ml-2 text-slate-500">{item.location}</span>
                      {item.text && <span className="ml-2 text-slate-300">{item.text}</span>}
                    </p>
                  ))}
                </div>
              </details>
            )}
          </div>
        )}
        {mapping && (
          <div className="mt-3 flex flex-col gap-2 border-t border-[#1b2742] pt-3">
            <p className="text-xs text-amber-200">Xem lại từng trường trước khi xuất. Trường MISSING/AMBIGUOUS cần được bổ sung hoặc sửa bởi bạn.</p>
            {(mapping.mappings || []).map((item) => {
              const field = (analysis?.fields || []).find((candidate) => candidate.fieldId === item.fieldId);
              return (
                <label key={item.fieldId} className="grid gap-1 rounded-lg border border-[#1b2742] bg-[#080d19] p-3 text-xs sm:grid-cols-[minmax(120px,0.8fr)_2fr]">
                  <span className="text-slate-300">{field?.label || item.fieldId}<small className="mt-1 block text-[10px] text-slate-500">{item.status} · {field?.section ? `${field.section} · ` : ''}{field?.location || 'Trường biểu mẫu'}</small></span>
                  <textarea className={INPUT} rows={2} value={mappingValues[item.fieldId] ?? ''} onChange={(event) => {
                    setMappingValues((current) => ({ ...current, [item.fieldId]: event.target.value.slice(0, 2000) }));
                    setMappingConfirmed(false);
                  }} aria-label={`Giá trị cho ${field?.label || item.fieldId}`} />
                </label>
              );
            })}
            {(mapping.missingInformation || []).map((item, index) => <p key={index} className="text-xs text-amber-200">Cần kiểm tra: {item}</p>)}
            <p className="text-[10px] text-slate-500">Preview này xác nhận mapping; bố cục Word đầy đủ chưa được render trong trình duyệt.</p>
            <div className="flex flex-wrap items-center gap-2">
              <button type="button" className={BUTTON} onClick={() => setMappingConfirmed(true)}>Tôi xác nhận mapping</button>
              <button type="button" className={BUTTON} onClick={handleTemplateExport}
                disabled={!mappingConfirmed || exportBusy || templateBusy}>
                {exportBusy ? 'Đang tạo DOCX…' : 'Tải DOCX từ biểu mẫu này'}
              </button>
            </div>
            {mappingConfirmed && <span role="status" className="text-xs text-emerald-300">Mapping đã xác nhận; các giá trị được gửi để tạo file lần này.</span>}
          </div>
        )}
        {reviewConfirmationRequired && (
          <div className="mt-3 flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/40 bg-amber-950/25 p-3 text-xs text-amber-200">
            <span>Template mapping/export cần Review-Save hợp lệ cho snapshot hiện tại.</span>
            {onConfirmReviewSave ? (
              <button type="button" className={BUTTON} onClick={handleConfirmReviewForTemplate} disabled={confirmingReview}>
                {confirmingReview ? 'Đang xác nhận…' : 'Xác nhận Review–Save ngay'}
              </button>
            ) : <span>Quay lại tab Summary để lưu hoặc xác nhận Review.</span>}
          </div>
        )}
        {templateError && <p role="alert" className="mt-3 text-xs text-rose-200">{templateError}</p>}
        {templateNotice && <p role="status" className="mt-3 text-xs text-emerald-300">{templateNotice}</p>}
      </div>
    </section>
  );
}
