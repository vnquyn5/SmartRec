import test from 'node:test';
import assert from 'node:assert/strict';
import {
  deleteOrphanObjects,
  deleteStorageObject,
  getOrphanObjects,
  getStorageObjects,
  getStorageOverview,
  runStorageCleanup,
} from './storageAdminService.js';

function rejectingClient(error) {
  const reject = async () => { throw error; };
  return { get: reject, post: reject, delete: reject };
}

for (const status of [403, 404, 503]) {
  test(`Storage admin ${status} errors stay unavailable and never return seed success`, async () => {
    const error = Object.assign(new Error(`HTTP ${status}`), { response: { status } });
    const client = rejectingClient(error);
    const operations = [
      () => getStorageOverview(client),
      () => getStorageObjects({}, client),
      () => getOrphanObjects(client),
      () => runStorageCleanup('ALL_SAFE', client),
      () => deleteStorageObject('media-1', false, client),
      () => deleteOrphanObjects(['orphan-key'], client),
    ];

    for (const operation of operations) {
      await assert.rejects(operation(), (actual) => actual === error);
    }
  });
}

test('Storage admin network errors stay unavailable', async () => {
  const error = Object.assign(new Error('offline'), { code: 'ERR_NETWORK' });
  await assert.rejects(getStorageOverview(rejectingClient(error)), (actual) => actual === error);
});
