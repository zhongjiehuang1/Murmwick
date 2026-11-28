'use strict';
(function migrateApplicationStorage() {
  const project = 'murmwick';
  const preferenceFields = new Set([
    'history', 'historyEnabled', 'selection', 'modelControls', 'webSearch', 'language',
    'cookieChoice', 'workspaceLayout', 'setupDone', 'settingsOpen', 'parameterSettings'
  ]);
  const sessionFields = new Set(['keys', 'history', 'pendingFile', 'tabId', 'pendingFlush']);
  const sessionOperations = /^(?:account-operation|file-operation|guest-image-import|guest-attachment-import|guest-chat-import)\.[^\s]+$/;
  const preferenceFieldsOutsideVersion = /^(?:provider\.operations|download\.language|memory\.draft\.[^\s]+)$/;

  function move(storage, inSession) {
    if (!storage || typeof storage.key !== 'function') return;
    const fields = inSession ? sessionFields : preferenceFields;
    const outsideVersion = inSession ? sessionOperations : preferenceFieldsOutsideVersion;
    const previous = new Map();
    for (let index = 0; index < storage.length; index++) {
      const key = storage.key(index);
      const match = /^([a-z][a-z0-9-]{2,24})\.(.+)$/.exec(key || '');
      if (!match || match[1] === project) continue;
      const suffix = match[2];
      if (!(suffix.startsWith('v1.') && fields.has(suffix.slice(3))) && !outsideVersion.test(suffix)) continue;
      if (!previous.has(match[1])) previous.set(match[1], []);
      previous.get(match[1]).push([key, suffix]);
    }
    if (previous.size !== 1) return;
    for (const [from, suffix] of previous.values().next().value) {
      const to = project + '.' + suffix;
      const prior = storage.getItem(from);
      if (prior === null) continue;
      if (storage.getItem(to) === null) storage.setItem(to, prior);
      if (storage.getItem(to) === prior) storage.removeItem(from);
    }
  }

  try { move(window.localStorage, false); } catch { /* Keep the original if storage refuses the copy. */ }
  try { move(window.sessionStorage, true); } catch { /* Keep the original if storage refuses the copy. */ }
})();
