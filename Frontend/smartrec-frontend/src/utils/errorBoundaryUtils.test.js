import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ERROR_BOUNDARY_KINDS,
  buildDiagnosticReport,
  buildErrorBoundaryViewModel,
  classifyRuntimeError,
  generateIncidentId,
  hasResetKeysChanged,
  redactErrorSecrets,
  resolveManualChunk,
  sanitizeComponentStack,
  sanitizeErrorMessage,
} from './errorBoundaryUtils.js';

test('TC01: Classifies dynamic import and chunk load errors as CHUNK_LOAD_ERROR', () => {
  const dynamicImportErr = new TypeError(
    'Failed to fetch dynamically imported module: https://smartrec.local/assets/MeetingDetailPage-123.js'
  );
  assert.equal(
    classifyRuntimeError(dynamicImportErr),
    ERROR_BOUNDARY_KINDS.CHUNK_LOAD_ERROR
  );

  const webpackChunkErr = new Error('Loading chunk 14 failed.');
  webpackChunkErr.name = 'ChunkLoadError';
  assert.equal(
    classifyRuntimeError(webpackChunkErr),
    ERROR_BOUNDARY_KINDS.CHUNK_LOAD_ERROR
  );
});
test('TC02: Classifies normal render exceptions as RUNTIME_RENDER_ERROR', () => {
  const renderErr = new TypeError("Cannot read properties of null (reading 'segments')");
  assert.equal(
    classifyRuntimeError(renderErr),
    ERROR_BOUNDARY_KINDS.RUNTIME_RENDER_ERROR
  );
});

test('TC03: Redacts sensitive query tokens, Bearer tokens, and local filesystem paths from error messages', () => {
  const leakedError = new Error(
    'Failed loading C:\\Users\\Admin\\secret.js with ?X-Amz-Signature=supersecret123&token=my_tok and Bearer eyJhbGciOi.test'
  );
  const sanitized = sanitizeErrorMessage(leakedError, { isProduction: true });
  assert.ok(!sanitized.includes('supersecret123'));
  assert.ok(!sanitized.includes('my_tok'));
  assert.ok(!sanitized.includes('eyJhbGciOi'));
  assert.ok(!sanitized.includes('C:\\Users\\Admin'));
  assert.ok(sanitized.includes('[REDACTED]'));
  assert.ok(redactErrorSecrets('Failed loading /Users/admin/SmartRec/src/App.jsx').includes('[INTERNAL_PATH]'));
  assert.equal(redactErrorSecrets(null), '');
});

test('TC04: Detects resetKeys changes when navigating between routes', () => {
  assert.equal(hasResetKeysChanged(['/history', ''], ['/history', '']), false);
  assert.equal(hasResetKeysChanged(['/history', ''], ['/admin/storage', '']), true);
  assert.equal(hasResetKeysChanged(['/governance', '?tab=models'], ['/governance', '?tab=usage']), true);
});

test('TC05: Builds appropriate fallback view model for page vs app level errors', () => {
  const chunkVm = buildErrorBoundaryViewModel(
    new Error('Importing a module script failed.'),
    { level: 'page', isProduction: true }
  );
  assert.equal(chunkVm.isChunkError, true);
  assert.equal(chunkVm.primaryActionLabel, 'Tải lại trang mới');

  const runtimeVm = buildErrorBoundaryViewModel(
    new Error('Unexpected render state'),
    { level: 'app', isProduction: true }
  );
  assert.equal(runtimeVm.isChunkError, false);
  assert.equal(runtimeVm.title, 'Ứng dụng gặp sự cố hiển thị');

  const sectionVm = buildErrorBoundaryViewModel(
    new Error('Chart canvas failed'),
    { level: 'section', sectionName: 'usage', isProduction: true }
  );
  assert.equal(sectionVm.level, 'section');
  assert.ok(sectionVm.title.includes('"usage"'));
});

test('TC07: Generates deterministic incident IDs, sanitizes component stacks, and formats diagnostic report', () => {
  const fixedDate = new Date('2026-11-30T04:00:00.000Z');
  const incidentId = generateIncidentId(fixedDate, 0.5);
  assert.match(incidentId, /^INC-20261130-[0-9A-F]{4}$/);

  const rawStack = [
    '  at AIUsageDashboard (C:\\Users\\Admin\\SmartRec\\AIUsageDashboard.jsx:42)',
    '  at Suspense',
    '  at ErrorBoundary',
  ].join('\n');
  const cleanStack = sanitizeComponentStack(rawStack, { maxLines: 2 });
  assert.ok(!cleanStack.includes('C:\\Users\\Admin'));
  assert.ok(cleanStack.includes('[INTERNAL_PATH]'));
  assert.equal(cleanStack.split('\n').length, 2);

  const report = buildDiagnosticReport({
    incidentId,
    kind: ERROR_BOUNDARY_KINDS.RUNTIME_RENDER_ERROR,
    level: 'section',
    sectionName: 'usage',
    message: 'Failed with ?token=secret123',
    componentStack: rawStack,
    pathname: '/governance?tab=usage&token=secret123',
    timestamp: '2026-11-30T04:00:00.000Z',
  });
  assert.ok(report.includes(incidentId));
  assert.ok(report.includes('section (usage)'));
  assert.ok(!report.includes('secret123'));
  assert.ok(report.includes('[REDACTED]'));
});

test('TC06: Splits heavy node_modules dependencies into dedicated vendor chunks', () => {
  assert.equal(
    resolveManualChunk('G:/SmartRec Demo/node_modules/video.js/dist/video.es.js'),
    'vendor-media'
  );
  assert.equal(
    resolveManualChunk('/app/node_modules/chart.js/dist/chart.js'),
    'vendor-charts'
  );
  assert.equal(
    resolveManualChunk('/app/node_modules/react-dom/index.js'),
    'vendor-react'
  );
  assert.equal(
    resolveManualChunk('/app/node_modules/axios/index.js'),
    'vendor-network'
  );
  assert.equal(
    resolveManualChunk('/app/node_modules/antd/es/button/index.js'),
    'vendor-ui'
  );
  assert.equal(
    resolveManualChunk('/app/node_modules/@ant-design/icons/es/index.js'),
    'vendor-ui'
  );
  assert.equal(
    resolveManualChunk('/app/src/pages/meeting/MeetingDetailPage.jsx'),
    undefined
  );
});
