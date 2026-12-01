'use strict';

let activeDictation = null;
const dictationModel = {
  id: 'gpt-live-transcribe',
  provider: 'openai',
  categories: ['realtime'],
  outputs: ['text']
};
const dictationLabels = {
  connecting: '正在开启听写…',
  recording: '正在听写…',
  finishing: '正在完成听写…'
};

function refreshDictation() {
  const session = activeDictation, button = $('dictate'), prompt = $('prompt');
  button.hidden = $('task').value !== 'chat' || $('provider').value !== 'openai';
  button.disabled = session ? session.phase !== 'recording' : !ready || busy || cloudHydrating || realtimeActive || publicInsecure;
  const label = t(session ? '完成听写' : '开始听写');
  button.setAttribute('aria-label', label);
  button.title = label;
  button.setAttribute('aria-pressed', String(Boolean(session)));
  $('dictationPanel').hidden = !session;
  $('dictationStatus').textContent = session ? t(dictationLabels[session.phase]) : '';
  prompt.readOnly = Boolean(session) || (typeof composerVoice!=='undefined'&&composerVoice);
  if (session) $('send').disabled = true;
  if(typeof refreshImageShortcut==='function')refreshImageShortcut();
}

function startDictation() {
  if (activeDictation || busy || realtimeActive || publicInsecure || !ready || cloudHydrating ||
      $('task').value !== 'chat' || $('provider').value !== 'openai') return;
  if (!$('apiKey').value.trim()) { openSetup(); return; }
  if (!navigator.mediaDevices?.getUserMedia || typeof AudioContext !== 'function') { showError(t('当前浏览器无法使用听写。')); return; }
  let audio;
  try {
    audio = new AudioContext({sampleRate: 24000});
    audio.resume().catch(() => {});
  } catch {
    showError(t('音频设备未能启动，请检查系统音频设置。'));
    return;
  }

  const chat = current, owner = accountIdentityRevision, prompt = $('prompt');
  const draft = prompt.value, start = prompt.selectionStart, end = prompt.selectionEnd;
  const ownsDraft = () => current === chat && accountIdentityRevision === owner;
  const segments = new Map(), order = [];
  let commits = 0, completed = 0, waiting = false, cancelled = false, failed = false, timer;
  const transcript = () => [...new Set([...order, ...segments.keys()])]
    .map(id => segments.get(id)?.text.trim()).filter(Boolean).join(' ');

  function finishIfReady() {
    if (waiting && completed >= commits) {
      const message = failed ? t('部分听写未能完成。') : transcript() ? '' : t('这段语音没有识别出文字。');
      endRealtime(message, true);
    }
  }

  const session = {
    model: dictationModel,
    audio,
    phase: 'connecting',
    started() {
      session.phase = 'recording';
      refreshDictation();
    },
    committed() { commits++; },
    audioLevel(level) {
      const height = Number.isFinite(level) ? Math.min(1, .18 + Math.sqrt(Math.max(0, level)) * 2.5) : .18;
      $('dictationWaveform').style.setProperty('--dictation-level', String(height));
    },
    event(event) {
      if (event.type === 'input_audio_buffer.committed') {
        if (typeof event.item_id === 'string') order.push(event.item_id);
        return true;
      }
      const prefix = 'conversation.item.input_audio_transcription.';
      if (!event.type.startsWith(prefix)) return false;
      const kind = event.type.slice(prefix.length);
      if (!['delta', 'intermediate', 'completed', 'failed'].includes(kind) || typeof event.item_id !== 'string') return true;
      const part = segments.get(event.item_id) || {text: '', done: false};
      if (part.done) return true;
      if (kind === 'delta' && typeof event.delta === 'string') {
        part.text += event.delta;
        if (event.delta.trim() && typeof StarSessionIdle !== 'undefined') StarSessionIdle.activity(true, true);
      } else if (kind === 'intermediate') {
        part.text = event.transcript || event.text || event.delta || part.text;
      } else if (kind === 'completed' || kind === 'failed') {
        if (kind === 'completed') part.text = event.transcript || event.text || part.text;
        else failed = true;
        part.done = true;
        completed++;
      }
      segments.set(event.item_id, part);
      $('dictationPreview').textContent = transcript();
      $('dictationPreview').scrollTop = $('dictationPreview').scrollHeight;
      finishIfReady();
      return true;
    },
    async stop() {
      if (session.phase !== 'recording') return;
      session.phase = 'finishing';
      refreshDictation();
      await finishRecording();
      if (activeDictation !== session) return;
      waiting = true;
      timer = setTimeout(() => endRealtime(t('听写等待超时，已保留收到的文字。'), true), 15000);
      finishIfReady();
    },
    cancel() {
      cancelled = true;
      if (rt?.dictation === session || rtConnecting) endRealtime('', true);
      session.complete();
    },
    complete(message) {
      if (activeDictation !== session) return;
      clearTimeout(timer);
      session.stream?.getTracks().forEach(track => track.stop());
      audio.close().catch(() => {});
      activeDictation = null;
      $('dictationPreview').textContent = '';
      $('dictationWaveform').style.removeProperty('--dictation-level');
      updateConnection();
      if (cancelled || !ownsDraft()) return;
      const text = transcript();
      if (text) {
        const value = prompt.value;
        const from = value === draft ? start : value.length;
        const to = value === draft ? end : value.length;
        const left = value.slice(0, from), right = value.slice(to);
        const separator = left && !/\s$/.test(left) ? ' ' : '';
        const suffix = right && !/^\s/.test(right) ? ' ' : '';
        const insertion = (separator + text + suffix).slice(0, Math.max(0, prompt.maxLength - left.length - right.length));
        prompt.value = left + insertion + right;
        prompt.setSelectionRange(from + insertion.length, from + insertion.length);
        if (typeof resetMemoryInputTracking === 'function') resetMemoryInputTracking();
        scheduleHistorySave();
      }
      if (message) showError(message);
      prompt.focus({preventScroll: true});
    }
  };
  activeDictation = session;
  showError('');
  refreshDictation();
  if(typeof refreshComposerVoice==='function')refreshComposerVoice();
  navigator.mediaDevices.getUserMedia({audio: {channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true}, video: false})
    .then(async stream => {
      if (activeDictation !== session) { stream.getTracks().forEach(track => track.stop()); return; }
      session.stream = stream;
      if (!ownsDraft() || busy || rt || rtConnecting || $('task').value !== 'chat') { session.cancel(); return; }
      await connectRealtime(session);
    })
    .catch(error => session.complete(error.name === 'NotAllowedError'
      ? t('麦克风权限未开启，请在浏览器地址栏允许本站使用麦克风。')
      : t('音频设备未能启动，请检查系统音频设置。')));
}

$('dictate').onclick = () => activeDictation ? activeDictation.stop() : startDictation();
$('cancelDictation').onclick = () => activeDictation?.cancel();
document.addEventListener('murmwick:languagechanged', refreshDictation);
document.addEventListener('murmwick:modelchanged', () => {
  if (activeDictation && ($('task').value !== 'chat' || $('provider').value !== 'openai')) activeDictation.cancel();
  refreshDictation();
});
document.addEventListener('murmwick:account-changed', () => activeDictation?.cancel());
window.addEventListener('pagehide', () => activeDictation?.cancel());
