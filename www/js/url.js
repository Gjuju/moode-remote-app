/* URL validation / normalization for moOde instances. No dependency, also loadable in Node for tests. */
(function (root) {
  'use strict';

  var HOST_LABEL = '[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?';
  var HOSTNAME = new RegExp('^' + HOST_LABEL + '(\\.' + HOST_LABEL + ')*\\.?$', 'i');

  /**
   * Returns {url} (normalized href) or {error} (code, translated by the UI: url.error.<code>).
   * - adds http:// when no scheme is given
   * - accepts http and https only
   * - accepts IPv4, [IPv6], local names (moode, moode.local) and domain names, with optional port and path
   */
  function normalizeUrl(input) {
    var value = String(input == null ? '' : input).trim();
    if (!value) return { error: 'empty' };
    if (/\s/.test(value)) return { error: 'spaces' };

    if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(value)) {
      if (/^[a-z][a-z0-9+.-]*:(?!\d)/i.test(value)) {
        return { error: 'scheme' };
      }
      value = 'http://' + value;
    }

    var url;
    try {
      url = new URL(value);
    } catch (e) {
      return { error: 'invalid' };
    }

    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
      return { error: 'scheme' };
    }
    var host = url.hostname;
    var isIpv6 = host.charAt(0) === '[';
    if (!host || (!isIpv6 && !HOSTNAME.test(host))) {
      return { error: 'host' };
    }
    if (url.username || url.password) {
      return { error: 'credentials' };
    }
    url.hash = '';
    return { url: url.href };
  }

  var api = { normalizeUrl: normalizeUrl };
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.MoodeUrl = api;
})(this);
