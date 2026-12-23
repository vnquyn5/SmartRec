import React, { useEffect, useMemo, useState } from 'react';
import DocxLivePreview from './DocxLivePreview';
import InlineEditableText from './InlineEditableText';
import InlineReviewField from './InlineReviewField';
import SmartRecDocLogo from './SmartRecDocLogo';
import {
  ACCENT_THEMES,
  generateExportJson,
  generateMarkdown,
  getCsvTableData,
} from '../../services/documentExporterService';

export default function DocumentA4Preview({
  docModel,
  config,
  wordOptions,
  onWordOptionsChange,
  onDownloadDocx,
  editableReview = false,
  onUpdateSummary,
  onUpdateTask,
  serverBacked = false,
  onInlineEdit,
  reportDraft,
}) {
  const [viewMode, setViewMode] = useState(
    config?.format === 'docx' ? 'docx' : config?.format === 'csv' ? 'csv' : 'a4'
  );
  const [zoom, setZoom] = useState(0.9);

  useEffect(() => {
    if (config?.format === 'docx') setViewMode('docx');
    else if (config?.format === 'csv') setViewMode('csv');
    else if (config?.format === 'md') setViewMode('markdown');
    else if (config?.format === 'json') setViewMode('json');
    else if (config?.format === 'pdf' || config?.format === 'html') setViewMode('a4');
  }, [config?.format]);

  const sections = config.sections || {};
  const theme = useMemo(
    () => ACCENT_THEMES.find((t) => t.id === config.accentTheme) || ACCENT_THEMES[0],
    [config.accentTheme]
  );

  const markdownSource = useMemo(() => {
    if (viewMode !== 'markdown') return '';
    return generateMarkdown(docModel, config);
  }, [viewMode, docModel, config]);

  const jsonSource = useMemo(() => {
    if (viewMode !== 'json') return '';
    return generateExportJson(docModel, config);
  }, [viewMode, docModel, config]);

  const csvTable = useMemo(() => {
    if (viewMode !== 'csv') return { headers: [], rows: [] };
    return getCsvTableData(docModel, config);
  }, [viewMode, docModel, config]);

  const noSectionsSelected = !Object.values(sections).some(Boolean);

  return (
    <div className="flex flex-col h-full min-h-[540px] bg-[#090f1d] border border-[#1b2640] rounded-2xl overflow-hidden">
      {/* Preview Toolbar */}
      <div className="flex flex-wrap items-center justify-between gap-2 px-4 py-2.5 bg-[#070c18] border-b border-[#18233c] shrink-0">
        <div className="inline-flex rounded-lg bg-[#0c1324] border border-[#1b2742] p-0.5 text-[11px]">
          {[
            { id: 'docx', label: 'Word (.docx) Live' },
            { id: 'a4', label: 'Trang giấy A4' },
            { id: 'csv', label: 'Bảng CSV' },
            { id: 'markdown', label: 'Markdown' },
            { id: 'json', label: 'JSON' },
          ].filter((mode) => !serverBacked || ['docx', 'a4', 'csv'].includes(mode.id)).map((mode) => (
            <button
              key={mode.id}
              type="button"
              onClick={() => setViewMode(mode.id)}
              className={`px-3 py-1 rounded-md font-semibold transition ${viewMode === mode.id
                ? 'bg-[#2563eb] text-white'
                : 'text-slate-400 hover:text-white'
                }`}
            >
              {mode.label}
            </button>
          ))}
        </div>

        <div className="flex items-center gap-3 text-[11px] text-slate-400">
          <span>
            {docModel.stats.wordCount} từ · ~{docModel.stats.estimatedPages} trang A4
          </span>
          {viewMode === 'a4' && (
            <div className="inline-flex items-center gap-1 bg-[#0c1324] border border-[#1b2742] rounded-lg px-1.5 py-0.5">
              {[0.75, 0.9, 1].map((scale) => (
                <button
                  key={scale}
                  type="button"
                  onClick={() => setZoom(scale)}
                  className={`px-1.5 py-0.5 rounded font-semibold transition ${zoom === scale ? 'bg-[#13203d] text-[#38bdf8]' : 'text-slate-400 hover:text-white'
                    }`}
                >
                  {Math.round(scale * 100)}%
                </button>
              ))}
            </div>
          )}
        </div>
      </div>

      {/* Preview Body */}
      {viewMode === 'docx' && !noSectionsSelected ? (
        <div className="flex-1 min-h-0 flex flex-col">
          <DocxLivePreview
            docModel={docModel}
            config={config}
            wordOptions={wordOptions}
            onWordOptionsChange={onWordOptionsChange}
            onDownloadDocx={onDownloadDocx}
            onInlineEdit={onInlineEdit}
            reportDraft={reportDraft}
            editableReview={editableReview}
            onUpdateSummary={onUpdateSummary}
            onUpdateTask={onUpdateTask}
          />
        </div>
      ) : (
        <div className="flex-1 overflow-auto p-4 sm:p-6 bg-[#060a14]">
          {noSectionsSelected ? (
            <div className="h-full min-h-[360px] flex items-center justify-center text-xs text-slate-400 border border-dashed border-[#1e2c4d] rounded-xl p-6 text-center">
              Hãy bật ít nhất một thành phần nội dung ở cột bên trái để xem trước tài liệu.
            </div>
          ) : viewMode === 'csv' ? (
            <div className="rounded-xl border border-[#1b2742] bg-[#0b1222] overflow-hidden">
              <div className="px-4 py-2 bg-[#090f1d] border-b border-[#18233c] text-[11px] text-slate-400 flex items-center justify-between">
                <span>Xem trước bảng CSV (UTF-8 BOM chuẩn Excel)</span>
                <span>{csvTable.rows.length} dòng</span>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-left border-collapse text-xs">
                  <thead>
                    <tr className="bg-[#0e172c] text-[#38bdf8] border-b border-[#1b2742]">
                      {csvTable.headers.map((header) => (
                        <th key={header} className="py-2 px-3 font-semibold whitespace-nowrap">
                          {header}
                        </th>
                      ))}
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-[#152039]">
                    {csvTable.rows.length === 0 ? (
                      <tr>
                        <td colSpan={Math.max(1, csvTable.headers.length)} className="py-8 text-center text-slate-400">
                          Không có dữ liệu phù hợp chế độ CSV đang chọn.
                        </td>
                      </tr>
                    ) : (
                      csvTable.rows.map((row, rowIdx) => (
                        <tr key={rowIdx} className="hover:bg-[#101a32]/70">
                          {row.map((cell, cellIdx) => (
                            <td key={cellIdx} className="py-2 px-3 text-slate-200 max-w-xs truncate" title={String(cell)}>
                              {String(cell || '—')}
                            </td>
                          ))}
                        </tr>
                      ))
                    )}
                  </tbody>
                </table>
              </div>
            </div>
          ) : viewMode === 'markdown' ? (
            <pre className="w-full rounded-xl border border-[#1b2742] bg-[#0b1222] p-4 text-xs text-slate-200 font-mono whitespace-pre-wrap leading-relaxed">
              {markdownSource}
            </pre>
          ) : viewMode === 'json' ? (
            <pre className="w-full rounded-xl border border-[#1b2742] bg-[#0b1222] p-4 text-xs text-sky-200 font-mono whitespace-pre-wrap leading-relaxed">
              {jsonSource}
            </pre>
          ) : (
            <div className="flex flex-col items-center gap-6">
              {config.includeCoverPage !== false && (
                <article
                  aria-label="Live A4 Cover Page"
                  style={{
                    width: `${Math.round(740 * zoom)}px`,
                    minHeight: `${Math.round(1046 * zoom)}px`,
                    padding: `${Math.round(48 * zoom)}px`,
                    fontSize: `${Math.round(13 * zoom)}px`,
                    fontFamily: '"Times New Roman", Times, Georgia, serif',
                  }}
                  className="bg-white text-slate-900 rounded-md shadow-2xl border border-slate-300 flex flex-col justify-between transition-all"
                >
                  <div
                    className="flex-1 flex flex-col justify-between bg-white p-[3px]"
                    style={{ border: '2px solid #1e293b' }}
                  >
                    <div
                      className="flex-1 flex flex-col justify-between px-8 py-8 bg-white"
                      style={{ border: '1px solid #334155' }}
                    >
                      <div className="flex flex-col items-center text-center">
                        <SmartRecDocLogo size={38} organizationName={docModel.organizationName} />
                      </div>

                      <div className="my-6 w-full text-center flex flex-col gap-2.5">
                        <div className="w-full text-[1.12em] font-bold text-slate-900">
                          <InlineEditableText
                            value={docModel.documentSubtitle}
                            defaultAlign="center"
                            styleState={reportDraft?.fieldStyles?.documentSubtitle}
                            ariaLabel="Chỉnh sửa tiêu đề phụ trang bìa"
                            onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'documentSubtitle', value: val, style }) : undefined}
                          />
                        </div>
                        <div className="text-[0.88em] font-bold text-slate-800">
                          Số / Ký hiệu: {docModel.documentCode}
                        </div>
                        <div className="text-[0.85em] font-semibold text-slate-700">
                          Ngày ban hành: {docModel.exportedAtLabel}
                        </div>
                        <h2 className="w-full text-[1.6em] font-bold text-slate-900 leading-snug mt-2 break-words">
                          <InlineEditableText
                            value={docModel.title}
                            defaultAlign="center"
                            styleState={reportDraft?.titleStyle}
                            ariaLabel="Chỉnh sửa tiêu đề báo cáo"
                            onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'title', value: val, style }) : undefined}
                          />
                        </h2>
                        <div className="w-full text-[0.9em] text-slate-700 leading-relaxed">
                          <InlineEditableText
                            value={docModel.coverDescription || 'Biên bản tổng hợp nội dung thảo luận, kết luận điều hành và bảng phân công nhiệm vụ.'}
                            defaultAlign="center"
                            styleState={reportDraft?.fieldStyles?.coverDescription}
                            multiline
                            ariaLabel="Chỉnh sửa mô tả trang bìa"
                            onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'coverDescription', value: val, style }) : undefined}
                          />
                        </div>
                        <div className="mt-4 w-full flex flex-col gap-1 text-[0.88em]">
                          <div className="font-bold text-slate-900">Người lập &amp; Thành phần</div>
                          <div className="w-full text-slate-800">
                            <InlineEditableText
                              value={docModel.authorName}
                              defaultAlign="center"
                              styleState={reportDraft?.fieldStyles?.authorName}
                              ariaLabel="Chỉnh sửa người lập biên bản"
                              onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'authorName', value: val, style }) : undefined}
                            />
                          </div>
                          <div className="w-full text-slate-700">
                            <InlineEditableText
                              value={docModel.participants?.join(', ') || ''}
                              defaultAlign="center"
                              emptyLabel="Thành phần tham dự (nhấp để nhập)"
                              styleState={reportDraft?.fieldStyles?.participantsText}
                              ariaLabel="Chỉnh sửa thành phần tham dự"
                              onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'participantsText', value: val, style }) : undefined}
                            />
                          </div>
                        </div>
                      </div>

                      <div className="mt-4">
                        <div className="text-center font-bold text-[0.9em] text-slate-900 mb-5">
                          Phê duyệt (Approved by)
                        </div>
                        <div className="max-w-md mx-auto space-y-5 text-[0.82em] text-slate-800">
                          <div>
                            <div className="font-bold border-b border-slate-800 pb-0.5 mb-1.5">
                              Đại diện Ban Giám đốc / Phê duyệt:
                            </div>
                            <div className="grid grid-cols-3 text-center text-slate-700">
                              <span>Họ tên</span>
                              <span>Chữ ký</span>
                              <span>Ngày</span>
                            </div>
                          </div>
                          <div>
                            <div className="font-bold border-b border-slate-800 pb-0.5 mb-1.5">
                              Người lập biên bản:
                            </div>
                            <div className="grid grid-cols-3 text-center text-slate-700">
                              <span>{docModel.authorName}</span>
                              <span>Chữ ký</span>
                              <span>Ngày</span>
                            </div>
                          </div>
                        </div>
                      </div>
                    </div>
                  </div>
                </article>
              )}

              <article
                aria-label="Live A4 Document Preview"
                style={{
                  width: `${Math.round(740 * zoom)}px`,
                  minHeight: `${Math.round(1046 * zoom)}px`,
                  padding: `${Math.round(48 * zoom)}px`,
                  fontSize: `${Math.round(13 * zoom)}px`,
                  fontFamily: '"Times New Roman", Times, Georgia, serif',
                }}
                className="bg-white text-slate-900 rounded-md shadow-2xl border border-slate-300 flex flex-col justify-between transition-all"
              >
                <div>
                  <div className="pb-2 mb-4 border-b border-slate-300 flex items-center justify-between text-[0.78em] text-slate-500">
                    <span className="truncate max-w-[65%]">{docModel.title}</span>
                    <span>{docModel.organizationName} · {docModel.documentCode}</span>
                  </div>

                {/* Mục lục */}
                {config.includeToc !== false && docModel.tocItems?.length > 0 && (
                  <nav
                    aria-label="Mục lục"
                    className="mb-5 bg-white text-xs"
                    style={{ fontFamily: '"Times New Roman", Times, Georgia, serif' }}
                  >
                    <div className="font-bold uppercase text-sm text-slate-900 mb-2">
                      MỤC LỤC
                    </div>
                    <ul className="flex flex-col gap-1.5">
                      {docModel.tocItems.map((item) => (
                        <li key={item.key} className="flex items-baseline justify-between gap-2 text-slate-900">
                          <span className="font-semibold">
                            <strong>{item.number}.</strong> {item.label}
                          </span>
                          <span className="flex-1 border-b border-dotted border-slate-500 mx-2" />
                          <span className="font-semibold text-[11px] text-slate-800">§{item.number}</span>
                        </li>
                      ))}
                    </ul>
                  </nav>
                )}

                {/* Metadata Grid */}
                {sections.metadata && (
                  <section className="mb-6">
                    <h3 className="text-center text-[1.05em] font-bold uppercase text-slate-900 mb-3">
                      THÔNG TIN CUỘC HỌP
                    </h3>
                    <table className="w-full border-collapse text-[0.9em] border border-slate-800">
                      <tbody>
                        <tr className="border-b border-slate-800">
                          <td className="py-2 px-3 font-bold text-slate-900 border-r border-slate-800 w-36">Đơn vị chủ trì</td>
                          <td className="py-2 px-3 text-slate-900 border-r border-slate-800">
                            <InlineEditableText
                              value={docModel.organizationName}
                              styleState={reportDraft?.fieldStyles?.organizationName}
                              ariaLabel="Chỉnh sửa đơn vị"
                              onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'organizationName', value: val, style }) : undefined}
                            />
                          </td>
                          <td className="py-2 px-3 font-bold text-slate-900 border-r border-slate-800 w-28">Người lập</td>
                          <td className="py-2 px-3 text-slate-900">
                            <InlineEditableText
                              value={docModel.authorName}
                              styleState={reportDraft?.fieldStyles?.authorName}
                              ariaLabel="Chỉnh sửa người lập"
                              onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'authorName', value: val, style }) : undefined}
                            />
                          </td>
                        </tr>
                        <tr className="border-b border-slate-800">
                          <td className="py-2 px-3 font-bold text-slate-900 border-r border-slate-800">Ngày họp</td>
                          <td className="py-2 px-3 text-slate-900 border-r border-slate-800">{docModel.createdAtLabel}</td>
                          <td className="py-2 px-3 font-bold text-slate-900 border-r border-slate-800">Thời lượng</td>
                          <td className="py-2 px-3 text-slate-900">{docModel.durationLabel}</td>
                        </tr>
                        <tr>
                          <td className="py-2 px-3 font-bold text-slate-900 border-r border-slate-800">Thành phần</td>
                          <td colSpan={3} className="py-2 px-3 text-slate-900">
                            <InlineEditableText
                              value={docModel.participants.join(', ')}
                              emptyLabel="— Nhấp để nhập thành phần tham gia"
                              styleState={reportDraft?.fieldStyles?.participantsText}
                              ariaLabel="Chỉnh sửa thành phần tham gia"
                              onCommit={onInlineEdit ? (val, style) => onInlineEdit({ type: 'field', key: 'participantsText', value: val, style }) : undefined}
                            />
                          </td>
                        </tr>
                      </tbody>
                    </table>
                  </section>
                )}

                {/* AI Summary */}
                {sections.summary && (
                  <section className="mb-5">
                    <h3
                      className="text-sm font-bold pl-2.5 mb-2.5"
                      style={{
                        color: theme.primary,
                        borderLeft: `4px solid ${theme.primary}`,
                      }}
                    >
                      Tóm tắt điều hành (AI Summary)
                    </h3>
                    <div className="flex flex-col gap-2">
                      {docModel.summary.length === 0 ? (
                        <p className="text-xs italic text-slate-500">Chưa có nội dung tóm tắt.</p>
                      ) : (
                        docModel.summary.map((item, idx) => (
                          <div
                            key={idx}
                            className="border-l-[3px] pl-3 py-1 mb-2"
                            style={{ borderLeftColor: theme.primary }}
                          >
                            <div className="text-xs font-bold text-slate-900 mb-1">
                              <InlineEditableText
                                value={item.heading || `Mục ${idx + 1}`}
                                ariaLabel={`Chỉnh sửa tiêu đề mục ${idx + 1}`}
                                onCommit={
                                  onInlineEdit
                                    ? (val) => onInlineEdit({ type: 'summary-heading', index: idx, value: val })
                                    : undefined
                                }
                              />
                            </div>
                            <div className="text-xs text-slate-800 leading-relaxed whitespace-pre-wrap">
                              {editableReview ? (
                                <InlineReviewField
                                  value={item.content}
                                  label={`Summary ${idx + 1}`}
                                  multiline
                                  editable
                                  onChange={(value) => onUpdateSummary?.(idx, value)}
                                />
                              ) : (
                                <InlineEditableText
                                  value={item.content}
                                  styleState={reportDraft?.summaryStyles?.[String(idx)]}
                                  multiline
                                  ariaLabel={`Chỉnh sửa nội dung ${item.heading || `Mục ${idx + 1}`}`}
                                  onCommit={
                                    onInlineEdit
                                      ? (val, style) => onInlineEdit({ type: 'summary', index: idx, value: val, style })
                                      : undefined
                                  }
                                />
                              )}
                            </div>
                          </div>
                        ))
                      )}
                    </div>
                  </section>
                )}

                {/* Action Items Table */}
                {sections.tasks && (
                  <section className="mb-5">
                    <h3
                      className="text-sm font-bold pl-2.5 mb-2.5"
                      style={{
                        color: theme.primary,
                        borderLeft: `4px solid ${theme.primary}`,
                      }}
                    >
                      Bảng Action Items &amp; Phân công ({docModel.tasks.length})
                    </h3>
                    {docModel.tasks.length === 0 ? (
                      <p className="text-xs italic text-slate-500">Chưa có công việc nào.</p>
                    ) : (
                      <div className="overflow-x-auto">
                        <table className="w-full border-collapse text-[0.9em] border border-slate-800">
                          <thead>
                            <tr className="bg-slate-100 text-slate-900 font-bold">
                              <th className="p-2 text-center border border-slate-800 w-8">#</th>
                              <th className="p-2 text-left border border-slate-800">Công việc</th>
                              <th className="p-2 text-left border border-slate-800 w-24">Thực hiện</th>
                              <th className="p-2 text-left border border-slate-800 w-24">Phụ trách</th>
                              <th className="p-2 text-left border border-slate-800 w-20">Hạn chót</th>
                              {config.includeTimestamps && (
                                <th className="p-2 text-center border border-slate-800 w-14">TG</th>
                              )}
                            </tr>
                          </thead>
                          <tbody>
                            {docModel.tasks.map((task, idx) => (
                              <tr key={idx}>
                                <td className="p-2 text-center border border-slate-800 font-semibold">
                                  {task.task_index ?? idx + 1}
                                </td>
                                <td className="p-2 border border-slate-800 text-slate-900">
                                  {editableReview ? (
                                    <>
                                      <InlineReviewField
                                        value={task.content}
                                        label={`Action Item ${task.task_index ?? idx + 1}`}
                                        multiline
                                        editable
                                        onChange={(value) => onUpdateTask?.(task.id, 'title', value)}
                                      />
                                      {task.description && (
                                        <div className="mt-1 text-[11px] leading-snug text-slate-600 whitespace-pre-line">
                                          {task.description}
                                        </div>
                                      )}
                                    </>
                                  ) : (
                                    <>
                                      <div>
                                        <InlineEditableText
                                          value={task.content}
                                          styleState={reportDraft?.taskStyles?.[String(idx)]?.content}
                                          ariaLabel={`Chỉnh sửa tên công việc ${idx + 1}`}
                                          onCommit={
                                            onInlineEdit
                                              ? (val, style) => onInlineEdit({ type: 'task-content', index: idx, value: val, style })
                                              : undefined
                                          }
                                        />
                                      </div>
                                      <div className="mt-1 text-[11px] leading-snug text-slate-600 whitespace-pre-line">
                                        <InlineEditableText
                                          value={task.description || ''}
                                          styleState={reportDraft?.taskStyles?.[String(idx)]?.description}
                                          multiline
                                          emptyLabel="+ Thêm mô tả báo cáo"
                                          ariaLabel={`Chỉnh sửa mô tả công việc ${idx + 1}`}
                                          onCommit={
                                            onInlineEdit
                                              ? (val, style) => onInlineEdit({ type: 'task-description', index: idx, value: val, style })
                                              : undefined
                                          }
                                        />
                                      </div>
                                    </>
                                  )}
                                </td>
                                <td className="p-2 border border-slate-800 text-slate-800">
                                  {editableReview ? (
                                    <InlineReviewField
                                      value={task.assignee}
                                      label={`người thực hiện Action Item ${task.task_index ?? idx + 1}`}
                                      editable
                                      onChange={(value) => onUpdateTask?.(task.id, 'assigneeName', value)}
                                    />
                                  ) : (
                                    <InlineEditableText
                                      value={task.assignee || ''}
                                      emptyLabel="—"
                                      styleState={reportDraft?.taskStyles?.[String(idx)]?.assignee}
                                      ariaLabel={`Chỉnh sửa người thực hiện việc ${idx + 1}`}
                                      onCommit={
                                        onInlineEdit
                                          ? (val, style) => onInlineEdit({ type: 'task-assignee', index: idx, value: val, style })
                                          : undefined
                                      }
                                    />
                                  )}
                                </td>
                                <td className="p-2 border border-slate-300 text-slate-700">
                                  <InlineEditableText
                                    value={task.responsible || ''}
                                    emptyLabel="—"
                                    styleState={reportDraft?.taskStyles?.[String(idx)]?.responsible}
                                    ariaLabel={`Chỉnh sửa người phụ trách việc ${idx + 1}`}
                                    onCommit={
                                      onInlineEdit
                                        ? (val, style) => onInlineEdit({ type: 'task-responsible', index: idx, value: val, style })
                                        : undefined
                                    }
                                  />
                                </td>
                                <td className="p-2 border border-slate-800 text-slate-800 whitespace-nowrap">
                                  {editableReview ? (
                                    <div className="min-w-36 space-y-1">
                                      <label className="block text-[10px] text-slate-500">dueDate (ISO-8601)</label>
                                      <InlineReviewField
                                        value={task.dueDate}
                                        label={`dueDate Action Item ${task.task_index ?? idx + 1}`}
                                        editable
                                        onChange={(value) => onUpdateTask?.(task.id, 'dueDate', value)}
                                      />
                                      <label className="block text-[10px] text-slate-500">deadlineRaw</label>
                                      <InlineReviewField
                                        value={task.deadlineRaw}
                                        label={`deadlineRaw Action Item ${task.task_index ?? idx + 1}`}
                                        editable
                                        onChange={(value) => onUpdateTask?.(task.id, 'deadlineRaw', value)}
                                      />
                                    </div>
                                  ) : (
                                    <InlineEditableText
                                      value={task.deadline || ''}
                                      emptyLabel="—"
                                      styleState={reportDraft?.taskStyles?.[String(idx)]?.deadline}
                                      ariaLabel={`Chỉnh sửa hạn chót việc ${idx + 1}`}
                                      onCommit={
                                        onInlineEdit
                                          ? (val, style) => onInlineEdit({ type: 'task-deadline', index: idx, value: val, style })
                                          : undefined
                                      }
                                    />
                                  )}
                                </td>
                                {config.includeTimestamps && (
                                  <td className="p-2 text-center border border-slate-300 font-mono text-[11px] text-slate-600">
                                    {task.timestamp || '—'}
                                  </td>
                                )}
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    )}
                  </section>
                )}

                {/* OCR Slides */}
                {sections.ocr && docModel.ocrSlides.length > 0 && (
                  <section className="mb-5">
                    <h3
                      className="text-sm font-bold pl-2.5 mb-2.5"
                      style={{
                        color: theme.primary,
                        borderLeft: `4px solid ${theme.primary}`,
                      }}
                    >
                      Slide Keyframes &amp; OCR ({docModel.ocrSlides.length})
                    </h3>
                    <div className="grid grid-cols-1 gap-2">
                      {docModel.ocrSlides.map((slide, idx) => (
                        <div
                          key={idx}
                          className="rounded-lg border border-slate-200 bg-slate-50 p-2.5"
                        >
                          <div className="flex items-center justify-between gap-2 mb-1">
                            <strong className="text-xs text-slate-900">
                              {idx + 1}. {slide.slide_title}
                            </strong>
                            {config.includeTimestamps && slide.timestamp && (
                              <span
                                className="text-[10px] font-mono px-1.5 py-0.5 rounded font-semibold"
                                style={{ backgroundColor: theme.soft, color: theme.primary }}
                              >
                                {slide.timestamp}
                              </span>
                            )}
                          </div>
                          <p className="text-xs text-slate-700 font-mono">{slide.raw_text}</p>
                        </div>
                      ))}
                    </div>
                  </section>
                )}

                {/* Transcript */}
                {sections.transcript && (
                  <section className="mb-4">
                    <h3
                      className="text-sm font-bold pl-2.5 mb-2.5"
                      style={{
                        color: theme.primary,
                        borderLeft: `4px solid ${theme.primary}`,
                      }}
                    >
                      Transcript chi tiết ({docModel.transcript.length} đoạn)
                    </h3>
                    <div className="flex flex-col divide-y divide-slate-100">
                      {docModel.transcript.map((entry) => (
                        <div key={entry.chunkKey} className="py-2 text-xs">
                          <div className="flex items-center gap-2 mb-0.5">
                            <span className="font-bold" style={{ color: theme.primary }}>
                              {entry.speakerName}
                            </span>
                            {config.includeTimestamps && (
                              <span className="font-mono text-[11px] text-slate-500">
                                [{entry.timeStart} - {entry.timeEnd}]
                              </span>
                            )}
                            {entry.edited && (
                              <span className="text-[10px] px-1.5 py-0.2 rounded bg-amber-100 text-amber-800 font-medium">
                                Đã sửa
                              </span>
                            )}
                          </div>
                          <p className="text-slate-700 leading-relaxed">{entry.text}</p>
                        </div>
                      ))}
                    </div>
                  </section>
                )}

                <section className="mt-6 pt-4 border-t border-slate-200 grid grid-cols-2 gap-6 text-center text-xs">
                  <div>
                    <div className="font-bold uppercase text-slate-800">Người lập biên bản</div>
                    <div className="text-[11px] italic text-slate-500">(Ký và ghi rõ họ tên)</div>
                    <div className="mt-10 font-semibold text-slate-900">{docModel.authorName}</div>
                  </div>
                  <div>
                    <div className="font-bold uppercase text-slate-800">Đại diện phê duyệt</div>
                    <div className="text-[11px] italic text-slate-500">(Ký và ghi rõ họ tên)</div>
                    <div className="mt-10 font-semibold text-slate-900">{docModel.recipientGroup}</div>
                  </div>
                </section>
                </div>

                {config.includeWatermark && (
                  <footer className="mt-6 pt-3 border-t border-slate-200 flex items-center justify-between text-[11px] text-slate-500">
                    <span>
                      Generated by SmartRec AI Workspace · {docModel.documentCode}
                    </span>
                    <span>{docModel.exportedAtLabel}</span>
                  </footer>
                )}
              </article>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
