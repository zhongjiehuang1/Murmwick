const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const source = fs.readFileSync(new URL('../../main/webapp/dictation.js', 'file://' + __filename), 'utf8');

function fixture(microphone) {
  const nodes = new Map(), calls = [], events = new Map();
  const $ = id => {
    if (!nodes.has(id)) nodes.set(id, {
      value: '', style: {setProperty() {}, removeProperty() {}}, setAttribute() {}, focus() {},
      setSelectionRange(position) { this.selectionStart = this.selectionEnd = position; }
    });
    return nodes.get(id);
  };
  $('task').value = 'chat';
  $('provider').value = 'openai';
  $('apiKey').value = 'fixture';
  Object.assign($('prompt'), {value: 'Please now', selectionStart: 7, selectionEnd: 7, maxLength: 30000});
  const stream = {getTracks: () => [{stop: () => calls.push('stop-track')}]};
  const scope = {
    $, current: {}, accountIdentityRevision: 1, ready: true, busy: false, publicInsecure: false,
    cloudHydrating: false, realtimeActive: false, rt: null, rtConnecting: false, t: value => value,
    navigator: {mediaDevices: {getUserMedia: microphone || (() => Promise.resolve(stream))}},
    AudioContext: class { async resume() {} async close() { calls.push('close-audio'); } },
    document: {addEventListener: (name, listener) => events.set(name, listener)},
    window: {addEventListener() {}}, showError: message => { if (message) calls.push(message); },
    scheduleHistorySave: () => calls.push('save-draft'),
    setTimeout: () => 1, clearTimeout() {},
    async connectRealtime(session) { scope.rt = {dictation: session}; session.started(); },
    async finishRecording() { scope.rt.dictation.committed(); },
    endRealtime(message) {
      const session = scope.rt?.dictation;
      scope.rt = null;
      session?.complete(message);
    },
    updateConnection() { $('send').disabled = false; scope.refreshDictation(); }
  };
  vm.runInNewContext(source, scope);
  return {scope, $, calls, events, stream};
}

const transcript = 'conversation.item.input_audio_transcription.';
test('dictation previews deltas and inserts only the final text in the existing draft', async () => {
  const {scope, $, calls} = fixture();
  $('dictate').onclick();
  await Promise.resolve();
  const session = scope.rt.dictation;
  assert.equal(session.model.id, 'gpt-live-transcribe');
  session.event({type: transcript + 'delta', item_id: 'turn', delta: 'spoke'});
  assert.equal($('dictationPreview').textContent, 'spoke');
  assert.equal($('prompt').value, 'Please now');
  assert.equal($('send').disabled, true);
  await $('dictate').onclick();
  assert.equal($('prompt').value, 'Please now');
  session.event({type: transcript + 'completed', item_id: 'turn', transcript: 'check this'});
  assert.equal($('prompt').value, 'Please check this now');
  assert.equal($('prompt').readOnly, false);
  assert.equal($('send').disabled, false);
  assert.deepEqual(calls, ['stop-track', 'close-audio', 'save-draft']);
});

test('a late microphone permission after cancellation stops the track and leaves the draft alone', async () => {
  let grant;
  const {scope, $, calls, stream} = fixture(() => new Promise(resolve => { grant = resolve; }));
  $('dictate').onclick();
  $('cancelDictation').onclick();
  grant(stream);
  await Promise.resolve();
  assert.equal(scope.rt, null);
  assert.equal($('prompt').value, 'Please now');
  assert.deepEqual(calls, ['close-audio', 'stop-track']);
});

test('changing account discards in-progress dictation', async () => {
  const {scope, $, calls, events} = fixture();
  $('dictate').onclick();
  await Promise.resolve();
  scope.rt.dictation.event({type: transcript + 'delta', item_id: 'turn', delta: 'private preview'});
  scope.accountIdentityRevision++;
  events.get('murmwick:account-changed')();
  assert.equal($('prompt').value, 'Please now');
  assert.equal($('dictationPreview').textContent, '');
  assert.deepEqual(calls, ['stop-track', 'close-audio']);
});
