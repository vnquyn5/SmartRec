import React, { useEffect, useState } from 'react';
import AIUsageDashboard from '../../components/governance/AIUsageDashboard';
import { getAiUsageDashboard } from '../../services/modelGovernanceService';

const DEFAULT_FILTERS = { range: '30d', search: '' };

export default function ModelGovernancePage() {
  const [filters, setFilters] = useState(DEFAULT_FILTERS);
  const [usageData, setUsageData] = useState(null);
  const [error, setError] = useState(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let cancelled = false;
    getAiUsageDashboard()
      .then((result) => {
        if (!cancelled) {
          setUsageData(result);
          setError(null);
        }
      })
      .catch((requestError) => {
        if (!cancelled) {
          setUsageData(null);
          setError(requestError);
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => { cancelled = true; };
  }, []);

  return (
    <main className="w-full flex flex-col gap-5 pb-8 text-slate-100">
      <header className="pb-4 border-b border-[#18233c]">
        <h1 className="text-xl font-bold text-white tracking-tight">Mức sử dụng AI</h1>
        <p className="text-xs text-slate-400 mt-1.5">
          Các lượt xử lý AI được ghi nhận cho workspace hiện tại.
        </p>
      </header>
      <AIUsageDashboard
        usageData={usageData}
        error={error}
        filters={filters}
        loading={loading}
        onFiltersChange={setFilters}
      />
    </main>
  );
}
