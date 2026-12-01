const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const source = readFileSync(path.join(__dirname, '../../main/webapp/storage-migration.js'), 'utf8');

function storage(entries, blocked = false) {
  const data = new Map(entries);
  return {
    get length() { return data.size; },
    key(i) { return [...data.keys()][i] ?? null; },
    getItem(key) { return data.get(key) ?? null; },
    setItem(key, value) { if (blocked) throw new Error('Storage full'); data.set(key, value); },
    removeItem(key) { data.delete(key); }
  };
}

function exercise(localStorage, sessionStorage) {
  vm.runInNewContext(source, {window: {localStorage, sessionStorage}});
}

test('preserves guest tab and operation IDs while migrating known keys', () => {
  const local = storage([['murmwick.v1.cookieChoice', '{"version":2,"preferences":true}'], ['earlier.v1.language', '"zh"'], ['earlier.unknown', 'keep']]);
  const session = storage([['earlier.v1.tabId', 'tab'], ['earlier.file-operation.hash', 'operation']]);
  exercise(local, session);
  assert.equal(local.getItem('murmwick.v1.language'), '"zh"');
  assert.equal(local.getItem('earlier.v1.language'), null);
  assert.equal(local.getItem('earlier.unknown'), 'keep');
  assert.equal(session.getItem('murmwick.v1.tabId'), 'tab');
  assert.equal(session.getItem('murmwick.file-operation.hash'), 'operation');
  exercise(local, session);
  assert.equal(session.getItem('murmwick.v1.tabId'), 'tab');
});

test('keeps the existing copy and refuses ambiguity or a failed write', () => {
  const local = storage([['earlier.v1.language', '"zh"'], ['murmwick.v1.language', '"en"']]);
  const session = storage([['earlier.v1.tabId', 'tab-a'], ['other.v1.tabId', 'tab-b']]);
  exercise(local, session);
  assert.equal(local.getItem('murmwick.v1.language'), '"en"');
  assert.equal(local.getItem('earlier.v1.language'), '"zh"');
  assert.equal(session.getItem('murmwick.v1.tabId'), null);
  const blocked = storage([['earlier.v1.language', '"zh"']], true);
  exercise(blocked, null);
  assert.equal(blocked.getItem('earlier.v1.language'), '"zh"');
});

test('does not migrate optional preferences without consent', () => {
  const local = storage([['earlier.v1.language', '"zh"'], ['earlier.v1.historyEnabled', 'true']]);
  exercise(local, null);
  assert.equal(local.getItem('murmwick.v1.language'), null);
  assert.equal(local.getItem('murmwick.v1.historyEnabled'), 'true');
});
