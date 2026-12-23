import React, { useState } from 'react';

export default function InlineReviewField({ value, onChange, label, multiline = false, editable = false }) {
  const [editing, setEditing] = useState(false);
  const display = value == null || value === '' ? '—' : String(value);
  if (!editable) return display;

  if (!editing) {
    return (
      <button
        type="button"
        title={`Nhấp để chỉnh sửa ${label}`}
        aria-label={`Sửa ${label}`}
        onClick={() => setEditing(true)}
        className="group flex w-full items-start gap-1 rounded border border-dashed border-transparent px-1 py-0.5 text-left hover:border-sky-400/60 hover:bg-sky-100/70 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-500 whitespace-pre-wrap cursor-text"
      >
        <span className="min-w-0 flex-1">{display}</span>
        <span aria-hidden="true" className="shrink-0 text-[0.72em] text-sky-700 opacity-50 group-hover:opacity-100">✎</span>
      </button>
    );
  }

  const common = {
    autoFocus: true,
    value: value ?? '',
    onChange: (event) => onChange?.(event.target.value),
    onBlur: () => setEditing(false),
    'aria-label': `Nội dung ${label}`,
    className: 'w-full min-w-20 rounded border border-sky-500 bg-white px-1.5 py-1 text-inherit focus:outline-none focus:ring-2 focus:ring-sky-400',
  };
  return multiline ? <textarea {...common} rows={3} /> : <input {...common} type="text" />;
}
