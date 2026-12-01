'use strict';

document.addEventListener('DOMContentLoaded', () => {
  const notice = document.getElementById('cookieNotice');
  const settings = document.getElementById('cookieSettings');
  const customize = document.getElementById('customizeCookies');
  const categories = document.getElementById('cookieCategories');
  const optional = document.getElementById('optionalCookies');
  const status = document.getElementById('cookieStatus');

  function showCategories(expanded) {
    categories.hidden = !expanded;
    customize.setAttribute('aria-expanded', String(expanded));
    if (expanded) {
      optional.checked = StarStore.cookieConsent() === true;
      optional.focus();
    }
  }

  function save(preferences) {
    if (!StarStore.setCookieConsent(preferences)) {
      status.textContent = t('浏览器未能保存 Cookie 设置，本次页面仍可使用。');
      status.hidden = false;
      return;
    }
    const restoreFocus = notice.contains(document.activeElement);
    notice.hidden = true;
    status.hidden = true;
    if (restoreFocus) {
      const target = settings.closest('[inert]') ? document.getElementById('menuToggle') : settings;
      target.focus();
    }
  }

  notice.hidden = StarStore.cookieConsent() !== null;
  settings.addEventListener('click', () => {
    notice.hidden = false;
    status.hidden = true;
    showCategories(true);
  });
  customize.addEventListener('click', () => showCategories(categories.hidden));
  document.getElementById('necessaryCookies').addEventListener('click', () => save(false));
  document.getElementById('acceptCookies').addEventListener('click', () => save(true));
  document.getElementById('saveCookieSettings').addEventListener('click', () => save(optional.checked));

  notice.addEventListener('keydown', event => {
    if (event.key !== 'Escape' || StarStore.cookieConsent() === null) return;
    event.preventDefault();
    notice.hidden = true;
    const target = settings.closest('[inert]') ? document.getElementById('menuToggle') : settings;
    target.focus();
  });
});
