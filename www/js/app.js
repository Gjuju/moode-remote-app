/*
 * moOde Audio Remote — local screens.
 *
 * This page only manages the list of moOde instances and the error screen.
 * The moOde UI itself is displayed by the native MoodeWebView plugin, above this page.
 * Only one instance is connected at a time.
 */
(function () {
  'use strict';

  var Capacitor = window.Capacitor;
  var Preferences = Capacitor.registerPlugin('Preferences');
  var MoodeWebView = Capacitor.registerPlugin('MoodeWebView');
  var normalizeUrl = window.MoodeUrl.normalizeUrl;
  var t = window.MoodeI18n.t;

  var STORAGE_KEY = 'moode.instances';

  /** Saved data: ordered instances + id of the primary one (opened at startup). */
  var store = { items: [], primaryId: null };
  /** Instance loaded (or being loaded) in the native WebView. */
  var currentId = null;
  /** Visible local screen: boot | list | form | error. */
  var screen = 'boot';
  /** Where "Fermer" on the list goes back to: 'moode', 'error' or null (nowhere). */
  var listReturn = null;
  /** Form context: edited instance id (null = new) and where "Annuler" goes back to. */
  var form = { id: null, from: null };
  var lastError = null;
  /** Connection in progress: addresses of the instance in the order tried, and the current one. */
  var attempt = null;

  var $ = function (id) { return document.getElementById(id); };

  // ------------------------------------------------------------------ storage

  function load() {
    return Preferences.get({ key: STORAGE_KEY }).then(function (res) {
      if (!res || !res.value) return;
      try {
        var data = JSON.parse(res.value);
        if (data && Array.isArray(data.items)) {
          store.items = data.items.filter(function (i) { return i && i.id && i.url; });
          store.primaryId = data.primaryId;
        }
      } catch (e) {
        console.error('Invalid saved data', e);
      }
      fixPrimary();
    });
  }

  function save() {
    fixPrimary();
    return Preferences.set({ key: STORAGE_KEY, value: JSON.stringify(store) });
  }

  /** There is always exactly one primary instance when the list is not empty. */
  function fixPrimary() {
    if (!find(store.primaryId)) store.primaryId = store.items.length ? store.items[0].id : null;
  }

  function find(id) {
    for (var i = 0; i < store.items.length; i++) if (store.items[i].id === id) return store.items[i];
    return null;
  }

  function indexOf(id) {
    for (var i = 0; i < store.items.length; i++) if (store.items[i].id === id) return i;
    return -1;
  }

  function displayName(item) {
    if (item.name) return item.name;
    try { return new URL(item.url).host; } catch (e) { return item.url; }
  }

  /** Addresses of an instance: its address, then its optional second one (e.g. Ethernet + Wi-Fi). */
  function addresses(item) {
    return item.url2 ? [item.url, item.url2] : [item.url];
  }

  /** Volume change per volume key press (moOde set_volume -up/-dn N), 1 to 10. */
  function volumeStep(item) {
    var n = Number(item && item.volumeStep);
    return n >= 1 && n <= 10 ? Math.floor(n) : 1;
  }

  function newId() {
    return Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
  }

  // ------------------------------------------------------------------ screens

  function show(name) {
    screen = name;
    ['boot', 'list', 'form', 'error'].forEach(function (s) {
      $('screen-' + s).hidden = s !== name;
    });
    window.scrollTo(0, 0);
  }

  function connect(id) {
    var item = find(id);
    if (!item) return showList(null);
    currentId = id;
    lastError = null;
    // The address that worked last time first, then the other one.
    var urls = addresses(item);
    if (item.url2 && item.lastUrl === item.url2) urls.reverse();
    attempt = { id: id, urls: urls, index: 0 };
    show('boot');
    return openAttempt();
  }

  function openAttempt() {
    var url = attempt.urls[attempt.index];
    return MoodeWebView.open({ url: url, volumeStep: volumeStep(find(attempt.id)) }).catch(function (err) {
      onLoadError({ kind: 'network', code: 0, message: String(err && err.message || err), status: 0, url: url });
    });
  }

  // --- list

  function showList(returnTo) {
    if (!store.items.length) return showForm(null, null);
    if (returnTo !== undefined) listReturn = returnTo;
    renderList();
    $('list-close').hidden = !listReturn;
    show('list');
  }

  function renderList() {
    var ul = $('list');
    ul.textContent = '';
    store.items.forEach(function (item, index) {
      var li = document.createElement('li');
      li.className = 'item';

      var star = button('star', item.id === store.primaryId ? '★' : '☆', function () { setPrimary(item.id); });
      star.setAttribute('aria-pressed', String(item.id === store.primaryId));
      star.setAttribute('aria-label', t('list.setPrimary'));

      var main = button('main', '', function () { connect(item.id); });
      var name = document.createElement('span');
      name.className = 'name';
      name.textContent = displayName(item);
      if (item.id === currentId && listReturn === 'moode') {
        var badge = document.createElement('span');
        badge.className = 'badge';
        badge.textContent = t('list.connected');
        name.appendChild(badge);
      }
      var url = document.createElement('span');
      url.className = 'url';
      url.textContent = addresses(item).join(' / ') + (item.version ? ' · moOde ' + item.version : '');
      main.appendChild(name);
      main.appendChild(url);

      var move = document.createElement('div');
      move.className = 'move';
      var up = button('', '▲', function () { moveItem(item.id, -1); });
      up.setAttribute('aria-label', t('list.moveUp'));
      up.disabled = index === 0;
      var down = button('', '▼', function () { moveItem(item.id, 1); });
      down.setAttribute('aria-label', t('list.moveDown'));
      down.disabled = index === store.items.length - 1;
      move.appendChild(up);
      move.appendChild(down);

      var edit = button('edit', '✎', function () { showForm(item.id, 'list'); });
      edit.setAttribute('aria-label', t('list.edit'));

      li.appendChild(star);
      li.appendChild(main);
      if (store.items.length > 1) li.appendChild(move);
      li.appendChild(edit);
      ul.appendChild(li);
    });
  }

  function button(className, text, onClick) {
    var b = document.createElement('button');
    b.type = 'button';
    if (className) b.className = className;
    b.textContent = text;
    b.addEventListener('click', onClick);
    return b;
  }

  function setPrimary(id) {
    store.primaryId = id;
    save().then(renderList, alertError);
  }

  function moveItem(id, delta) {
    var i = indexOf(id);
    var j = i + delta;
    if (i < 0 || j < 0 || j >= store.items.length) return;
    var tmp = store.items[i];
    store.items[i] = store.items[j];
    store.items[j] = tmp;
    save().then(renderList, alertError);
  }

  function closeList() {
    if (listReturn === 'error') return showError();
    // Back to the connected instance, without reloading it.
    return MoodeWebView.show().then(function (res) {
      if (!res || !res.shown) connect(currentId || store.primaryId);
    });
  }

  // --- form

  function showForm(id, from) {
    var item = id ? find(id) : null;
    form = { id: item ? item.id : null, from: store.items.length ? from || 'list' : null };

    $('form-title').textContent = item ? t('form.titleEdit') : store.items.length ? t('form.titleNew') : 'moOde Audio';
    $('f-name').value = item ? item.name || '' : '';
    $('f-url').value = item ? item.url : '';
    $('f-url2').value = item ? item.url2 || '' : '';
    $('f-step').value = String(volumeStep(item));
    $('f-step-row').hidden = Capacitor.getPlatform() !== 'android'; // volume keys: Android only
    $('f-error').hidden = true;

    var others = store.items.length - (item ? 1 : 0);
    var isPrimary = item && item.id === store.primaryId;
    $('f-primary-row').hidden = others < 1;
    $('f-primary').checked = !!isPrimary;
    $('f-primary').disabled = !!isPrimary; // choose another primary instead of unchecking

    $('f-cancel').hidden = !form.from;
    $('f-delete').hidden = !item;
    show('form');
  }

  function submitForm(event) {
    event.preventDefault();
    var result = normalizeUrl($('f-url').value);
    if (result.error) return formError(t('url.error.' + result.error), 'f-url');

    var url2 = '';
    if ($('f-url2').value.trim()) {
      var result2 = normalizeUrl($('f-url2').value);
      if (result2.error) return formError(t('url.error.' + result2.error), 'f-url2');
      url2 = result2.url;
      if (url2 === result.url) return formError(t('form.sameAddresses'), 'f-url2');
    }

    var step = null; // unchanged where the field is not shown
    if (!$('f-step-row').hidden) {
      step = Number($('f-step').value);
      if (!(step >= 1 && step <= 10 && Math.floor(step) === step)) return formError(t('form.volumeStepError'), 'f-step');
    }

    var taken = function (url) {
      return store.items.some(function (i) { return i.id !== form.id && addresses(i).indexOf(url) >= 0; });
    };
    if (taken(result.url)) return formError(t('form.duplicate'), 'f-url');
    if (url2 && taken(url2)) return formError(t('form.duplicate'), 'f-url2');

    var name = $('f-name').value.trim();
    var item = form.id ? find(form.id) : null;
    if (item) {
      item.name = name;
      if (item.url !== result.url) delete item.version; // other server: version unknown until connected
      item.url = result.url;
    } else {
      item = { id: newId(), name: name, url: result.url };
      store.items.push(item);
    }
    if (url2) item.url2 = url2;
    else delete item.url2;
    if (addresses(item).indexOf(item.lastUrl) < 0) delete item.lastUrl;
    if (step !== null) {
      if (step === 1) delete item.volumeStep; // default
      else item.volumeStep = step;
    }
    if ($('f-primary').checked || !find(store.primaryId)) store.primaryId = item.id;

    // Saved only once validated; then the instance is opened directly.
    save().then(function () {
      $('f-url').blur();
      connect(item.id);
    }, alertError);
  }

  function formError(message, fieldId) {
    $('f-error').textContent = message;
    $('f-error').hidden = false;
    $(fieldId || 'f-url').focus();
  }

  function cancelForm() {
    if (form.from === 'error') return showError();
    showList();
  }

  function deleteItem() {
    var item = find(form.id);
    if (!item) return;
    if (!window.confirm(t('form.deleteConfirm', { name: displayName(item) }))) return;
    store.items.splice(indexOf(item.id), 1);
    if (currentId === item.id) {
      currentId = null;
      listReturn = null; // nothing to go back to
    }
    save().then(function () { showList(); }, alertError);
  }

  // --- error

  function onLoadError(error) {
    error = error || {};
    // This address does not answer (or answers but is not moOde, e.g. an IP reassigned by DHCP):
    // try the instance's other address. A 5xx means the player was reached: no point.
    if (attempt && attempt.id === currentId && error.kind !== 'http' && attempt.index + 1 < attempt.urls.length) {
      attempt.index++;
      return openAttempt();
    }
    attempt = null;
    lastError = error;
    showError();
  }

  function showError() {
    var e = lastError || {};
    var item = find(currentId);
    var title = t('error.network.title');
    var text = t('error.network.text');
    if (e.kind === 'http') {
      title = t('error.http.title');
      text = t('error.http.text', { status: e.status });
    } else if (e.kind === 'notmoode') {
      title = t('error.notmoode.title');
      text = t('error.notmoode.text');
    } else if (e.kind === 'ssl') {
      text = t('error.ssl.text');
    } else if (e.kind === 'timeout') {
      text = t('error.timeout.text');
    }
    $('err-title').textContent = title;
    $('err-text').textContent = text;

    var detail = item ? displayName(item) + ' — ' + addresses(item).join(' / ') : e.url || '';
    if (e.kind !== 'http' && e.kind !== 'notmoode' && e.message) detail += ' (' + e.message + ')';
    $('err-detail').textContent = detail;
    $('err-list').hidden = store.items.length < 2;
    show('error');
  }

  // ------------------------------------------------------------------ moOde version

  /**
   * The current instance was identified as moOde on one of its addresses: remember that address
   * (tried first next time) and the moOde version (X-Moode-Server-Ver).
   */
  function onVerified(event) {
    var item = find(currentId);
    if (!item || !event || addresses(item).indexOf(event.url) < 0) return;
    attempt = null; // connected: later errors are shown, not retried on the other address
    var version = String(event.version || '');
    var changed = false;
    if (item.url2 && item.lastUrl !== event.url) {
      item.lastUrl = event.url;
      changed = true;
    }
    if ((item.version || '') !== version) {
      if (version) item.version = version;
      else delete item.version; // moOde without the version header: unknown
      changed = true;
    }
    if (!changed) return;
    save().then(function () { if (screen === 'list') renderList(); }, function (err) { console.error(err); });
  }

  // ------------------------------------------------------------------ moOde Dashboard

  /**
   * A player was tapped in moOde's Dashboard: switch to it. It is matched against the saved
   * instances (same host/IP, or "<name>" / "<name>.local"), otherwise added to the list.
   */
  function onOpenInstance(event) {
    var result = normalizeUrl(event && event.url);
    if (result.error) return;
    var target = new URL(result.url);
    var name = String(event.name || '').trim();
    var item = store.items.filter(function (i) { return sameDevice(i, target, name); })[0];
    if (item) return connect(item.id);
    item = { id: newId(), name: name, url: result.url };
    store.items.push(item);
    save().then(function () { connect(item.id); }, alertError);
  }

  function sameDevice(item, target, name) {
    var n = name.toLowerCase();
    return addresses(item).some(function (url) {
      var host;
      try { host = new URL(url).hostname.toLowerCase(); } catch (e) { return false; }
      return host === target.hostname.toLowerCase() || (!!n && (host === n || host === n + '.local'));
    });
  }

  // ------------------------------------------------------------------ system Back (Android)

  function onBack() {
    if (screen === 'form' && form.from) return cancelForm();
    if (screen === 'list' && listReturn) return closeList();
    MoodeWebView.moveToBackground();
  }

  function alertError(err) {
    window.alert(t('form.saveFailed', { error: err && err.message || err }));
  }

  // ------------------------------------------------------------------ init

  function bind() {
    $('form').addEventListener('submit', submitForm);
    $('f-cancel').addEventListener('click', cancelForm);
    $('f-delete').addEventListener('click', deleteItem);
    $('list-add').addEventListener('click', function () { showForm(null, 'list'); });
    $('list-close').addEventListener('click', closeList);
    $('err-retry').addEventListener('click', function () { connect(currentId || store.primaryId); });
    $('err-edit').addEventListener('click', function () { showForm(currentId, 'error'); });
    $('err-list').addEventListener('click', function () { showList('error'); });
  }

  function start() {
    window.MoodeI18n.apply(document);
    bind();
    Promise.all([
      MoodeWebView.addListener('loadError', onLoadError),
      MoodeWebView.addListener('settingsRequested', function () { showList('moode'); }),
      MoodeWebView.addListener('backButton', onBack),
      MoodeWebView.addListener('openInstance', onOpenInstance),
      MoodeWebView.addListener('verified', onVerified),
      load()
    ]).then(function () {
      if (store.primaryId) connect(store.primaryId);
      else showForm(null, null);
    }, function (err) {
      console.error(err);
      showForm(null, null);
    });
  }

  start();
})();
