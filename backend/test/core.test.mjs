import test from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { decodeFilename, eventSchema, manifestSchema, MAX_BYTES, readIdentity, verifyIdentity } from '../dist/contract.js';

test('nombres de Android: decodificar una vez, sin normalizar ni extraer basename', () => {
  assert.equal(decodeFilename('msgstore%20d%C3%ADa%25%2A.db.crypt15'), 'msgstore día%*.db.crypt15');
  assert.equal(decodeFilename('msgstore%252F.db.crypt14'), 'msgstore%2F.db.crypt14');
  assert.equal(decodeFilename('msgstore' + 'x'.repeat(144) + '.crypt15').length, 160);
  for (const wire of ['msgstore%2Fdb.crypt15', 'msgstore%5Cdb.crypt15', 'msgstore%00.crypt14', 'msgstore%FF.crypt14',
    'msgstore%xx.crypt14', 'other/msgstore.db.crypt15', 'msgstore' + 'x'.repeat(145) + '.crypt15', 'msgstore.db.crypt12']) {
    assert.throws(() => decodeFilename(wire), { code: 'INVALID_FILENAME' });
  }
});

test('autenticación canónica, un solo header y comparación del digest de los caracteres del token', () => {
  const device = randomUUID(), auth = 'Bearer ' + 'A'.repeat(43);
  const read = (ids, tokens) => readIdentity({ headersDistinct: { 'x-device-id': ids, authorization: tokens } });
  const identity = read([device], [auth]);
  assert.doesNotThrow(() => verifyIdentity(identity, { enabled: true, token_sha256: identity.digest }));
  for (const row of [undefined, { enabled: false, token_sha256: identity.digest }, { enabled: true, token_sha256: Buffer.alloc(32) }]) {
    assert.throws(() => verifyIdentity(identity, row), { code: 'UNAUTHORIZED' });
  }
  for (const args of [[[device, device], [auth]], [[device], [auth, auth]], [[device], [auth.slice(0, -1) + 'B']]]) {
    assert.throws(() => read(...args), { code: 'UNAUTHORIZED' });
  }
});

test('DDL coincide con el contrato, límite inclusivo y pares de evento válidos', async () => {
  const contract = await readFile(new URL('../../docs/API_CONTRACT.md', import.meta.url), 'utf8');
  const ddl = await readFile(new URL('../sql/001_init.sql', import.meta.url), 'utf8');
  assert.equal(ddl.replaceAll('\r\n', '\n').trim(), contract.replaceAll('\r\n', '\n').match(/```sql\n([\s\S]*?)```/)[1].trim());
  assert.equal(MAX_BYTES, 8589934592);
  const event = { event_id: randomUUID(), occurred_at: new Date().toISOString(), app_version_code: 2, state: 'OK', reason: 'CONFIRMED' };
  assert.ok(eventSchema.safeParse(event).success);
  for (const override of [{ reason: 'UNSTABLE' }, { app_version_code: '2' }, { token: null }, { occurred_at: 'yesterday' }]) {
    assert.equal(eventSchema.safeParse({ ...event, ...override }).success, false);
  }
});

test('origen aprobado, sin credenciales ni redirección implícita de confianza', () => {
  const schema = manifestSchema('https://release.example.invalid');
  const manifest = { versionCode: 2, versionName: '1.1.0', sha256: 'a'.repeat(64), apkUrl: 'https://release.example.invalid/app.apk' };
  assert.ok(schema.safeParse(manifest).success);
  for (const url of ['http://release.example.invalid/app.apk', 'https://elsewhere.invalid/app.apk', 'https://user@release.example.invalid/app.apk']) {
    assert.equal(schema.safeParse({ ...manifest, apkUrl: url }).success, false);
  }
});