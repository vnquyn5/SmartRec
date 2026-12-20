import React, { useEffect, useState } from 'react';

const ALIGN_OPTIONS = [
  { id: 'left', label: 'Trái', title: 'Căn trái' },
  { id: 'center', label: 'Giữa', title: 'Căn giữa' },
  { id: 'right', label: 'Phải', title: 'Căn phải' },
  { id: 'justify', label: 'Đều', title: 'Căn đều hai bên' },
];

const ALIGN_CLASS = {
  left: 'text-left',
  center: 'text-center',
  right: 'text-right',
  justify: 'text-justify',
};

export default function InlineEditableText({
  value,
  styleState,
  defaultAlign = 'left',
  placeholder = 'Nhấp để chỉnh sửa...',
  multiline = false,
  onCommit,
  className = '',
  ariaLabel = 'Chỉnh sửa nội dung báo cáo',
  emptyLabel = '',
}) {
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState(value ?? '');
  const [draftStyle, setDraftStyle] = useState(() => ({
    align: styleState?.align || defaultAlign,
    bold: Boolean(styleState?.bold),
    italic: Boolean(styleState?.italic),
  }));

  useEffect(() => {
    setDraft(value ?? '');
  }, [value]);

  useEffect(() => {
    setDraftStyle({
      align: styleState?.align || defaultAlign,
      bold: Boolean(styleState?.bold),
      italic: Boolean(styleState?.italic),
    });
  }, [styleState?.align, styleState?.bold, styleState?.italic, defaultAlign]);

  const activeAlign = styleState?.align || defaultAlign;
  const alignCls = ALIGN_CLASS[activeAlign] || 'text-left';
  const formatCls = `${styleState?.bold ? 'font-bold' : ''} ${styleState?.italic ? 'italic' : ''}`.trim();

  if (typeof onCommit !== 'function') {
    return value ? <span className={`${alignCls} ${formatCls} ${className}`}>{value}</span> : null;
  }

  if (editing) {
    const commit = () => {
      setEditing(false);
      const textChanged = draft !== (value ?? '');
      const styleChanged =
        draftStyle.align !== (styleState?.align || defaultAlign)
        || draftStyle.bold !== Boolean(styleState?.bold)
        || draftStyle.italic !== Boolean(styleState?.italic);
      if (textChanged || styleChanged) {
        onCommit(draft, draftStyle);
      }
    };
    const cancel = () => {
      setDraft(value ?? '');
      setDraftStyle({
        align: styleState?.align || defaultAlign,
        bold: Boolean(styleState?.bold),
        italic: Boolean(styleState?.italic),
      });
      setEditing(false);
    };
    const editAlignCls = ALIGN_CLASS[draftStyle.align] || 'text-left';
    const editFormatCls = `${draftStyle.bold ? 'font-bold' : ''} ${draftStyle.italic ? 'italic' : ''}`.trim();

    return (
      <div className="flex flex-col gap-1.5" onClick={(e) => e.stopPropagation()}>
        <div className="flex flex-wrap items-center gap-1 rounded border border-slate-200 bg-slate-50 px-1.5 py-1 text-[10px] font-normal text-slate-700">
          <button
            type="button"
            title="In đậm"
            aria-pressed={draftStyle.bold}
            onClick={() => setDraftStyle((prev) => ({ ...prev, bold: !prev.bold }))}
            className={`rounded px-1.5 py-0.5 font-bold transition ${
              draftStyle.bold ? 'bg-blue-600 text-white' : 'hover:bg-slate-200 text-slate-700'
            }`}
          >
            B
          </button>
          <button
            type="button"
            title="In nghiêng"
            aria-pressed={draftStyle.italic}
            onClick={() => setDraftStyle((prev) => ({ ...prev, italic: !prev.italic }))}
            className={`rounded px-1.5 py-0.5 italic font-serif transition ${
              draftStyle.italic ? 'bg-blue-600 text-white' : 'hover:bg-slate-200 text-slate-700'
            }`}
          >
            I
          </button>
          <span className="mx-0.5 h-3.5 w-px bg-slate-300" />
          {ALIGN_OPTIONS.map((opt) => (
            <button
              key={opt.id}
              type="button"
              title={opt.title}
              aria-pressed={draftStyle.align === opt.id}
              onClick={() => setDraftStyle((prev) => ({ ...prev, align: opt.id }))}
              className={`rounded px-1.5 py-0.5 font-medium transition ${
                draftStyle.align === opt.id
                  ? 'bg-blue-600 text-white'
                  : 'hover:bg-slate-200 text-slate-700'
              }`}
            >
              {opt.label}
            </button>
          ))}
        </div>

        {multiline ? (
          <textarea
            autoFocus
            rows={3}
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={(e) => {
              if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
                e.preventDefault();
                commit();
              } else if (e.key === 'Escape') {
                e.preventDefault();
                cancel();
              }
            }}
            aria-label={ariaLabel}
            className={`w-full rounded border border-blue-500 bg-white p-1.5 text-xs text-slate-900 shadow-sm focus:outline-none ${editAlignCls} ${editFormatCls}`}
          />
        ) : (
          <input
            autoFocus
            type="text"
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                e.preventDefault();
                commit();
              } else if (e.key === 'Escape') {
                e.preventDefault();
                cancel();
              }
            }}
            aria-label={ariaLabel}
            className={`w-full rounded border border-blue-500 bg-white px-2 py-1 text-xs text-slate-900 shadow-sm focus:outline-none ${editAlignCls} ${editFormatCls}`}
          />
        )}
        <div className="flex items-center gap-1.5 text-[10px]">
          <button
            type="button"
            onClick={commit}
            className="rounded bg-blue-600 px-2 py-0.5 font-semibold text-white hover:bg-blue-700"
          >
            Áp dụng
          </button>
          <button
            type="button"
            onClick={cancel}
            className="rounded border border-slate-300 bg-slate-100 px-2 py-0.5 font-medium text-slate-700 hover:bg-slate-200"
          >
            Hủy
          </button>
        </div>
      </div>
    );
  }

  return (
    <button
      type="button"
      onClick={() => {
        setDraft(value ?? '');
        setDraftStyle({
          align: styleState?.align || defaultAlign,
          bold: Boolean(styleState?.bold),
          italic: Boolean(styleState?.italic),
        });
        setEditing(true);
      }}
      title="Nhấp để chỉnh sửa nội dung & căn lề trực tiếp"
      className={`block w-full rounded px-1 -mx-1 transition hover:bg-blue-50/90 hover:outline hover:outline-1 hover:outline-dashed hover:outline-blue-400 cursor-text ${alignCls} ${formatCls} ${className}`}
    >
      {value ? value : <span className="italic text-slate-400">{emptyLabel || placeholder}</span>}
    </button>
  );
}
