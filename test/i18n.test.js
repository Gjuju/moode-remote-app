// Run with: npm test
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { STRINGS, detectLanguage, t } = require('../www/js/i18n.js');

// Every language has exactly the same keys.
const reference = Object.keys(STRINGS.en).sort();
for (const [lang, strings] of Object.entries(STRINGS)) {
  assert.deepEqual(Object.keys(strings).sort(), reference, 'keys of ' + lang);
}

// Every key used by the page and the scripts exists.
const www = path.join(__dirname, '..', 'www');
const sources = fs.readFileSync(path.join(www, 'index.html'), 'utf8') + fs.readFileSync(path.join(www, 'js/app.js'), 'utf8');
const used = new Set();
for (const m of sources.matchAll(/data-i18n(?:-placeholder|-aria-label)?="([^"]+)"/g)) used.add(m[1]);
for (const m of sources.matchAll(/\bt\('([a-z.]+)'/gi)) if (!m[1].endsWith('.')) used.add(m[1]); // prefixes are checked below
for (const key of used) assert.ok(STRINGS.en[key], 'missing key: ' + key);
for (const code of ['empty', 'spaces', 'scheme', 'invalid', 'host', 'credentials']) {
  assert.ok(STRINGS.en['url.error.' + code], 'missing url.error.' + code);
}

// Language detection: French devices get French, everything else English.
assert.equal(detectLanguage(['fr-FR', 'en-US']), 'fr');
assert.equal(detectLanguage(['de-DE', 'fr-FR']), 'fr');
assert.equal(detectLanguage(['de-DE']), 'en');
assert.equal(detectLanguage([]), 'en');

// Default language (Node has no navigator) and placeholders.
assert.equal(t('error.http.text', { status: 502 }), 'The server is reachable but could not display the page (HTTP 502).');
console.log('i18n tests: OK (' + used.size + ' keys used)');
