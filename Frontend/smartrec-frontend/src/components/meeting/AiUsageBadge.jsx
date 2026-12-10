import React from 'react';

export default function AiUsageBadge() {
  return (
    <a
      href="/governance?tab=usage"
      className="inline-flex items-center gap-2 rounded-full border border-[#20365e] bg-[#0b1426] px-3 py-1.5 text-[11px] font-semibold text-slate-300 shadow-md transition hover:border-[#38bdf8] hover:text-white"
      aria-label="Mở AI Usage Dashboard"
    >
      <span className="h-2 w-2 rounded-full bg-[#38bdf8]" aria-hidden="true" />
      AI Usage Dashboard
      <span aria-hidden="true" className="text-[#38bdf8]">→</span>
    </a>
  );
}
