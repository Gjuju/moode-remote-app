// Run with: npm test
'use strict';
const assert = require('node:assert/strict');
const { normalizeUrl } = require('../www/js/url.js');

const ok = {
  '192.168.1.10': 'http://192.168.1.10/',
  'moode': 'http://moode/',
  'moode.local': 'http://moode.local/',
  '  moode.local  ': 'http://moode.local/',
  'moode:8080': 'http://moode:8080/',
  'HTTP://MOODE.LOCAL/#x': 'http://moode.local/',
  'https://moode.example.dyndns.org:8443/': 'https://moode.example.dyndns.org:8443/',
  'http://moode.local/index.php?x=1': 'http://moode.local/index.php?x=1',
  '[fe80::1]': 'http://[fe80::1]/'
};
for (const [input, expected] of Object.entries(ok)) {
  assert.deepEqual(normalizeUrl(input), { url: expected }, input);
}

for (const input of ['', '   ', 'ftp://moode', 'mailto:a@b.c', 'http://foo bar', 'http://999.1.1.1',
  'http://user:pw@moode', 'http://-bad-.local', 'javascript:alert(1)']) {
  assert.ok(normalizeUrl(input).error, 'should reject: ' + JSON.stringify(input));
}
console.log('url tests: OK');
