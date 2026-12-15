import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

const nginx = readFileSync(new URL('../docker/nginx/default.conf.template', import.meta.url), 'utf8')

test('the WCS site log uses a fixed allowlist without query, referrer, cookie or bearer fields', () => {
  const format = nginx.match(/log_format wcs_access escape=json\s+([^;]+);/)[1]
  assert.deepEqual(format.match(/\$[a-z_0-9]+/g), [
    '$time_iso8601', '$remote_addr', '$request_method', '$uri', '$status', '$body_bytes_sent', '$request_time',
  ])
  assert.deepEqual(nginx.match(/^\s*access_log\s+[^;]+;/gm).map(s => s.trim()),
    ['access_log /var/log/nginx/access.log wcs_access;'])
})

test('the site proxy keeps administrative approvals off both user paths', () => {
  const matcher = new RegExp(nginx.match(/location ~ (\S+) \{\s+return 404;/)[1])
  for (const prefix of ['/api/', '/api/wcs/']) {
    for (const action of ['members', 'bind', 'disable', 'backchannel-logout']) {
      assert.ok(matcher.test(prefix + 'auth/sso/' + action))
    }
    for (const route of ['auth/options', 'auth/sso/start', 'auth/sso/complete', 'auth/sso/logout', 'auth/v2/login', 'login', 'system/token']) {
      assert.equal(matcher.test(prefix + route), false)
    }
  }
})
