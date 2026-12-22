import test from 'node:test';
import assert from 'node:assert/strict';
import {
  buildManualTemplateMapping,
  formatTemplateError,
  isAiTemplateMappingFailure,
  isTemplateReviewConfirmationError,
} from './templateExportHelpers.js';

test('classifies Review-Save conflicts separately from server failures', () => {
  const error = { status: 409, code: 'TEMPLATE_MAPPING_REVIEW_NOT_CONFIRMED' };
  assert.equal(isTemplateReviewConfirmationError(error), true);
  assert.match(formatTemplateError(error, 'fallback'), /Review-Save/);
});

test('reports AI mapping failure and allows a manual mapping fallback', () => {
  const error = { status: 502, code: 'CUSTOM_AI_TASK_FAILED' };
  assert.equal(isAiTemplateMappingFailure(error), true);
  assert.match(formatTemplateError(error, 'fallback'), /AI Engine.*HTTP 502/);
  assert.deepEqual(buildManualTemplateMapping([{ fieldId: 'PH:title' }]), {
    mappings: [{ fieldId: 'PH:title', value: '', status: 'MISSING', sourceRefs: [] }],
    missingInformation: ['AI mapping unavailable; fill each field manually.'],
    modelIdentifier: null,
    modelConfigVersion: null,
  });
});

test('keeps MinIO and malformed DOCX errors out of the AI fallback path', () => {
  const storageError = { status: 503, code: 'TEMPLATE_STORAGE_UNAVAILABLE' };
  const docxError = { status: 400, code: 'TEMPLATE_DOCX_INVALID', message: 'DOCX không hợp lệ' };
  assert.equal(isAiTemplateMappingFailure(storageError), false);
  assert.match(formatTemplateError(storageError, 'fallback'), /MinIO.*503/);
  assert.equal(isAiTemplateMappingFailure(docxError), false);
  assert.equal(formatTemplateError(docxError, 'fallback'), 'DOCX không hợp lệ');
});
