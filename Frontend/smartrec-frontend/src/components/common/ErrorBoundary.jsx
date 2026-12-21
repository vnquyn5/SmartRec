import React from 'react';
import { envConfig } from '../../config/env.js';
import {
  buildDiagnosticReport,
  buildErrorBoundaryViewModel,
  generateIncidentId,
  hasResetKeysChanged,
  sanitizeComponentStack,
} from '../../utils/errorBoundaryUtils';

const LAST_INCIDENT_STORAGE_KEY = 'smartrec:last_error_incident';

export default class ErrorBoundary extends React.Component {
  constructor(props) {
    super(props);
    this.state = {
      hasError: false,
      error: null,
      componentStack: '',
      incidentId: '',
      timestamp: '',
      showDetails: false,
      copied: false,
      retryCount: 0,
    };
    this.copyFeedbackTimer = null;
    this.handleReset = this.handleReset.bind(this);
    this.handleReloadPage = this.handleReloadPage.bind(this);
    this.handleNavigateHome = this.handleNavigateHome.bind(this);
    this.handleSimulatedError = this.handleSimulatedError.bind(this);
    this.handleToggleDetails = this.handleToggleDetails.bind(this);
    this.handleCopyReport = this.handleCopyReport.bind(this);
  }

  static getDerivedStateFromError(error) {
    const now = new Date();
    return {
      hasError: true,
      error: error || new Error('Unknown render error'),
      incidentId: generateIncidentId(now),
      timestamp: now.toISOString(),
    };
  }

  componentDidMount() {
    if (typeof window !== 'undefined' && envConfig.enableDebugEvents) {
      window.addEventListener('smartrec:simulate-error', this.handleSimulatedError);
    }
  }

  componentWillUnmount() {
    if (typeof window !== 'undefined' && envConfig.enableDebugEvents) {
      window.removeEventListener('smartrec:simulate-error', this.handleSimulatedError);
    }
    if (this.copyFeedbackTimer) {
      clearTimeout(this.copyFeedbackTimer);
    }
  }

  persistIncidentTelemetry(error, rawComponentStack, incidentId, timestamp) {
    if (typeof window === 'undefined' || !window.sessionStorage) return;
    try {
      const level = this.props.level || 'page';
      const sectionName = this.props.sectionName || '';
      const viewModel = buildErrorBoundaryViewModel(error, {
        level,
        sectionName,
        isProduction: true,
      });
      const payload = {
        incidentId,
        timestamp,
        kind: viewModel.kind,
        level,
        sectionName,
        pathname: window.location?.pathname || '/',
        message: viewModel.message,
        componentStack: sanitizeComponentStack(rawComponentStack, { maxLines: 6 }),
      };
      window.sessionStorage.setItem(LAST_INCIDENT_STORAGE_KEY, JSON.stringify(payload));
    } catch {
      // Ignore storage quota or private mode issues
    }
  }

  handleSimulatedError(event) {
    const targetLevel = event?.detail?.level || 'page';
    const currentLevel = this.props.level || 'page';
    if (targetLevel !== currentLevel) return;

    const targetSection = event?.detail?.sectionName || '';
    const currentSection = this.props.sectionName || '';
    if (targetSection && targetSection !== currentSection) return;

    const simulatedMessage =
      event?.detail?.message ||
      'Simulated workspace render exception (Test Error Boundary)';
    const simulatedError = new Error(simulatedMessage);
    if (event?.detail?.name) {
      simulatedError.name = event.detail.name;
    }

    const now = new Date();
    const incidentId = generateIncidentId(now);
    const timestamp = now.toISOString();
    const simulatedStack =
      event?.detail?.componentStack ||
      `at ${currentSection || 'WorkspaceView'}\nat GuardedSection (${currentLevel})`;

    this.setState({
      hasError: true,
      error: simulatedError,
      componentStack: sanitizeComponentStack(simulatedStack, { maxLines: 6 }),
      incidentId,
      timestamp,
      showDetails: Boolean(event?.detail?.showDetails),
      copied: false,
    });
    this.persistIncidentTelemetry(simulatedError, simulatedStack, incidentId, timestamp);
  }

  componentDidCatch(error, errorInfo) {
    const cleanStack = sanitizeComponentStack(errorInfo?.componentStack || '', {
      maxLines: 6,
    });
    const now = new Date();
    const incidentId = this.state.incidentId || generateIncidentId(now);
    const timestamp = this.state.timestamp || now.toISOString();

    this.setState({
      componentStack: cleanStack,
      incidentId,
      timestamp,
    });

    this.persistIncidentTelemetry(error, cleanStack, incidentId, timestamp);

    if (typeof this.props.onError === 'function') {
      this.props.onError(error, errorInfo, { incidentId, timestamp });
    }
  }

  componentDidUpdate(prevProps) {
    if (!this.state.hasError) return;
    if (hasResetKeysChanged(prevProps.resetKeys, this.props.resetKeys)) {
      this.setState({
        hasError: false,
        error: null,
        componentStack: '',
        showDetails: false,
        copied: false,
      });
    }
  }

  handleReset() {
    this.setState((prev) => ({
      hasError: false,
      error: null,
      componentStack: '',
      showDetails: false,
      copied: false,
      retryCount: prev.retryCount + 1,
    }));
    if (typeof this.props.onReset === 'function') {
      this.props.onReset();
    }
  }

  handleReloadPage() {
    if (typeof window !== 'undefined' && window.location) {
      window.location.reload();
    }
  }

  handleNavigateHome() {
    this.setState({
      hasError: false,
      error: null,
      componentStack: '',
      showDetails: false,
      copied: false,
    });
    if (typeof this.props.onNavigateHome === 'function') {
      this.props.onNavigateHome();
      return;
    }
    if (typeof window !== 'undefined' && window.location) {
      window.location.assign('/history');
    }
  }

  handleToggleDetails() {
    this.setState((prev) => ({ showDetails: !prev.showDetails }));
  }

  async handleCopyReport() {
    const level = this.props.level || 'page';
    const sectionName = this.props.sectionName || '';
    const viewModel = buildErrorBoundaryViewModel(this.state.error, {
      level,
      sectionName,
      isProduction: true,
    });
    const pathname =
      typeof window !== 'undefined' && window.location
        ? window.location.pathname + window.location.search
        : '/';
    const reportText = buildDiagnosticReport({
      incidentId: this.state.incidentId || 'INC-UNKNOWN',
      kind: viewModel.kind,
      level,
      sectionName,
      message: viewModel.message,
      componentStack: this.state.componentStack,
      pathname,
      timestamp: this.state.timestamp,
    });

    try {
      if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(reportText);
      }
      this.setState({ copied: true });
      if (this.copyFeedbackTimer) clearTimeout(this.copyFeedbackTimer);
      this.copyFeedbackTimer = setTimeout(() => {
        this.setState({ copied: false });
      }, 2500);
    } catch {
      this.setState({ showDetails: true });
    }
  }

  render() {
    if (!this.state.hasError) {
      return this.props.children;
    }

    if (typeof this.props.fallback === 'function') {
      return this.props.fallback({
        error: this.state.error,
        incidentId: this.state.incidentId,
        resetErrorBoundary: this.handleReset,
      });
    }

    const level = this.props.level || 'page';
    const sectionName = this.props.sectionName || '';
    const viewModel = buildErrorBoundaryViewModel(this.state.error, {
      level,
      sectionName,
      isProduction: true,
    });

    const isSectionLevel = level === 'section';
    const containerClass =
      level === 'app' || level === 'route'
        ? 'min-h-screen w-full bg-[#070b19] text-slate-100 flex items-center justify-center p-6'
        : isSectionLevel
          ? 'min-h-[220px] w-full rounded-2xl border border-[#1b2640] bg-[#0a1020] text-slate-100 flex items-center justify-center p-4 my-2'
          : 'min-h-[380px] w-full rounded-2xl border border-[#1b2640] bg-[#0c1324] text-slate-100 flex items-center justify-center p-6 my-2';

    const currentRoute =
      typeof window !== 'undefined' && window.location
        ? window.location.pathname
        : '/';

    const formattedTime = this.state.timestamp
      ? new Date(this.state.timestamp).toLocaleTimeString('vi-VN', {
          hour: '2-digit',
          minute: '2-digit',
          second: '2-digit',
        })
      : '';

    return (
      <div
        role="alert"
        data-testid="error-boundary-fallback"
        data-error-level={level}
        className={containerClass}
      >
        <div className="max-w-xl w-full rounded-2xl border border-rose-500/35 bg-[#090f1d] p-6 shadow-2xl flex flex-col gap-4">
          <div className="flex items-start gap-3.5">
            <div className="w-10 h-10 rounded-xl bg-rose-500/15 border border-rose-500/40 text-rose-300 flex items-center justify-center shrink-0 font-bold text-base">
              !
            </div>
            <div className="flex flex-col gap-1.5 min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-2">
                <h2 className="text-base font-bold text-white">{viewModel.title}</h2>
                <span className="px-2 py-0.5 rounded-full text-[10px] font-mono font-semibold bg-rose-950/60 text-rose-300 border border-rose-500/40">
                  {viewModel.kind}
                </span>
              </div>
              <p className="text-xs text-slate-300 leading-relaxed">{viewModel.message}</p>

              <div className="flex flex-wrap items-center gap-2 pt-1 text-[11px] text-slate-400">
                {this.state.incidentId && (
                  <span className="px-2 py-0.5 rounded-md bg-[#0f172a] border border-[#1e293b] font-mono text-slate-300">
                    Mã sự cố: {this.state.incidentId}
                  </span>
                )}
                {formattedTime && (
                  <span className="px-2 py-0.5 rounded-md bg-[#0f172a] border border-[#1e293b]">
                    Lúc: {formattedTime}
                  </span>
                )}
                <span className="px-2 py-0.5 rounded-md bg-[#0f172a] border border-[#1e293b] font-mono">
                  Phạm vi: {level}
                  {sectionName ? `/${sectionName}` : ''}
                </span>
              </div>
            </div>
          </div>

          <div className="flex flex-col gap-2">
            <div className="flex items-center justify-between gap-2">
              <button
                type="button"
                onClick={this.handleToggleDetails}
                className="text-[11px] font-medium text-sky-400 hover:text-sky-300 transition inline-flex items-center gap-1"
              >
                <span>{this.state.showDetails ? '▾ Ẩn chi tiết kỹ thuật' : '▸ Xem chi tiết kỹ thuật'}</span>
              </button>

              <button
                type="button"
                onClick={this.handleCopyReport}
                className="px-2.5 py-1 rounded-lg border border-[#1e293b] bg-[#0f172a] hover:bg-[#16223b] text-[11px] font-medium text-slate-300 transition"
              >
                {this.state.copied ? 'Đã sao chép báo cáo ✓' : 'Sao chép mã sự cố'}
              </button>
            </div>

            {this.state.showDetails && (
              <div className="rounded-xl border border-[#1b2640] bg-[#060a14] p-3 text-[11px] font-mono text-slate-300 overflow-x-auto space-y-1.5">
                <div>
                  <span className="text-slate-500">Route: </span>
                  <span>{currentRoute}</span>
                </div>
                <div>
                  <span className="text-slate-500">Chi tiết: </span>
                  <span className="text-rose-300">{viewModel.message}</span>
                </div>
                {this.state.componentStack && (
                  <div>
                    <div className="text-slate-500 mb-0.5">Component Stack:</div>
                    <pre className="text-[10px] text-slate-400 whitespace-pre-wrap leading-relaxed">
                      {this.state.componentStack}
                    </pre>
                  </div>
                )}
              </div>
            )}
          </div>

          <div className="flex flex-wrap items-center justify-end gap-2.5 pt-3 border-t border-[#162038]">
            {!isSectionLevel && (
              <button
                type="button"
                onClick={this.handleNavigateHome}
                className="px-3.5 py-2 rounded-xl border border-[#223254] bg-[#0c1324] hover:bg-[#13203d] text-xs font-semibold text-slate-200 transition"
              >
                {viewModel.secondaryActionLabel}
              </button>
            )}

            {viewModel.isChunkError ? (
              <button
                type="button"
                onClick={this.handleReloadPage}
                className="px-4 py-2 rounded-xl bg-[#2563eb] hover:bg-[#1d4ed8] text-xs font-semibold text-white transition shadow-sm"
              >
                {viewModel.primaryActionLabel}
              </button>
            ) : (
              <>
                <button
                  type="button"
                  onClick={this.handleReloadPage}
                  className="px-3.5 py-2 rounded-xl border border-[#223254] bg-[#0c1324] hover:bg-[#13203d] text-xs font-semibold text-slate-300 hover:text-white transition"
                >
                  Tải lại trang
                </button>
                <button
                  type="button"
                  onClick={this.handleReset}
                  className="px-4 py-2 rounded-xl bg-[#2563eb] hover:bg-[#1d4ed8] text-xs font-semibold text-white transition shadow-sm"
                >
                  {viewModel.primaryActionLabel}
                </button>
              </>
            )}
          </div>
        </div>
      </div>
    );
  }
}
