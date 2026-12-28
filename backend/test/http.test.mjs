import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { randomBytes, randomUUID } from 'node:crypto';
import { mkdir, readFile, readdir, rm, stat, unlink, writeFile } from 'node:fs/promises';
import https from 'node:https';
import net from 'node:net';
import { join } from 'node:path';
import { after, before, beforeEach, describe, it } from 'node:test';
import { promisify } from 'node:util';
import { SMTPServer } from 'smtp-server';
import { deliverOne, smtpSender } from '../dist/mail.js';
import { Repository } from '../dist/repository.js';
import { fixture, multipart, sha, until } from './fixtures.mjs';

describe('Contrato HTTPS, PostgreSQL 16 y volumen privado', { concurrency: false }, () => {
  let box, device;
  const backups = '/api/wa-backups', telemetry = '/api/wa-telemetry', manifest = '/api/wa-app/manifest';
  before(async () => { box = await fixture(); }, { timeout: 120_000 });
  after(async () => { if (box) await box.close(); });
  beforeEach(async () => {
    await box.pool.query('TRUNCATE backups,telemetry_events,devices');
    for (const entry of await readdir(box.storage.root)) await rm(join(box.storage.root, entry), { recursive: true, force: true });
    await box.storage.init(); await rm(box.manifestFile, { force: true });
    device = await box.device();
  });

  function upload(bytes, options, sender = device) {
    const form = multipart(bytes, options);
    return box.request('POST', backups, { ...sender.headers, 'Content-Type': form.type }, form.chunks);
  }
  function postEvent(event, extra = {}) {
    return box.request('POST', telemetry, { ...device.headers, 'Content-Type': 'application/json', ...extra }, JSON.stringify(event));
  }
  function problem(response, status, code) {
    assert.equal(response.status, status, JSON.stringify(response.body));
    assert.equal(response.body.error.code, code); assert.equal(typeof response.body.error.message, 'string');
    assert.deepEqual(Object.keys(response.body.error).sort(), ['code', 'message']);
    assert.equal(response.headers['cache-control'], 'no-store'); assert.match(response.headers['content-type'], /^application\/json/);
  }
  const count = async () => (await box.pool.query('SELECT count(*)::int AS count FROM backups')).rows[0].count;

  it('solo tres rutas; las tres autentican antes de consumir el cuerpo', async () => {
    for (const [method, path] of [['POST', backups], ['POST', telemetry], ['GET', manifest]]) {
      const missing = await box.request(method, path, {}); problem(missing, 401, 'UNAUTHORIZED'); assert.equal(missing.headers['www-authenticate'], 'Bearer');
      const { headers } = device;
      for (const invalid of [{ ...headers, 'X-Device-Id': [device.id, device.id] }, { ...headers, Authorization: [headers.Authorization, headers.Authorization] },
        { ...headers, Authorization: 'Bearer ' + randomBytes(32).toString('base64url') }, { ...headers, 'X-Device-Id': randomUUID() }]) {
        problem(await box.request(method, path, invalid), 401, 'UNAUTHORIZED');
      }
    }
    problem(await box.request('POST', '/api/wa-backup', device.headers), 404, 'NOT_FOUND');
    problem(await box.request('POST', backups, { ...device.headers, 'Content-Type': 'application/json' }, '{}'), 415, 'UNSUPPORTED_MEDIA_TYPE');
    await box.pool.query('UPDATE devices SET enabled=false WHERE device_id=$1', [device.id]);
    problem(await box.request('GET', manifest, device.headers), 401, 'UNAUTHORIZED');
    assert.deepEqual(await readdir(box.storage.incoming), []);
  });

  it('alta y rotación fuera de banda; una revocación durante el stream impide la publicación', async () => {
    const id = randomUUID(), first = randomBytes(32).toString('base64url'), second = randomBytes(32).toString('base64url');
    const headers = token => ({ 'X-Device-Id': id, Authorization: 'Bearer ' + token });
    assert.equal(box.deviceCommand('add', id, first), 0);
    assert.notEqual(box.deviceCommand('add', id, second), 0);
    problem(await box.request('GET', manifest, headers(first)), 404, 'MANIFEST_NOT_PUBLISHED');
    assert.equal(box.deviceCommand('rotate', id, second), 0);
    problem(await box.request('GET', manifest, headers(first)), 401, 'UNAUTHORIZED');
    const form = multipart(Buffer.from('abc'));
    const req = https.request({ ...box.address, method: 'POST', path: backups, headers: { ...headers(second), 'Content-Type': form.type } });
    const response = new Promise((ok, fail) => { req.once('error', fail); req.once('response', res => { res.resume(); ok(res.statusCode); }); });
    try {
      req.write(form.chunks[0]);
      await until(async () => (await readdir(box.storage.incoming)).length === 1);
      assert.equal(box.deviceCommand('disable', id), 0);
      assert.notEqual(box.deviceCommand('rotate', id, first), 0);
      for (const chunk of form.chunks.slice(1)) req.write(chunk);
      req.end(); assert.equal(await response, 401);
    } finally { req.destroy(); }
    assert.equal(await count(), 0); assert.deepEqual(await readdir(box.storage.incoming), []);
  });

  it('201/200 en carrera, mismo recibo al repetir, manifiesto exacto y custodia independiente por dispositivo', async () => {
    const bytes = randomBytes(170_000), filename = 'msgstore%20d%C3%ADa.db.crypt15';
    const results = await Promise.all([upload(bytes, { filename }), upload(bytes, { filename, order: ['size_bytes', 'sha256', 'file'] })]);
    assert.deepEqual(results.map(res => res.status).sort(), [200, 201]);
    const receipt = results[0].body; assert.deepEqual(results[1].body, receipt);
    assert.deepEqual(Object.keys(receipt).sort(), ['backup_id', 'received_at', 'sha256', 'size_bytes']);
    assert.equal(receipt.sha256, sha(bytes)); assert.equal(receipt.size_bytes, bytes.length);
    assert.equal(new Date(receipt.received_at).toISOString(), receipt.received_at);
    const repeated = await upload(bytes, { filename: 'msgstore-otro.crypt14' }); assert.equal(repeated.status, 200); assert.deepEqual(repeated.body, receipt);
    const rel = `${device.id}/${receipt.received_at.replace(/[-:.]/g, '')}_msgstore día.db.crypt15`;
    assert.deepEqual(await readFile(join(box.storage.root, rel)), bytes);
    assert.deepEqual(JSON.parse(await readFile(join(box.storage.root, rel + '.json'), 'utf8')),
      { ...receipt, filename: 'msgstore día.db.crypt15', device_id: device.id, storage_relpath: rel });
    assert.deepEqual((await box.pool.query('SELECT mail_state,mail_attempts FROM backups')).rows, [{ mail_state: 'pending', mail_attempts: 0 }]);
    const other = await upload(bytes, {}, await box.device()); assert.equal(other.status, 201); assert.notEqual(other.body.backup_id, receipt.backup_id);
    assert.equal(await count(), 2); assert.deepEqual(await readdir(box.storage.incoming), []);
  });

  it('streaming observable: hay bytes en disco antes del fin del cuerpo, pero aún no hay recibo ni fila', async () => {
    const bytes = randomBytes(160 * 1024), form = multipart(bytes);
    const [opening, part, ...rest] = form.chunks;
    const split = part.indexOf('\r\n\r\n') + 4 + 96 * 1024;
    const req = https.request({ ...box.address, method: 'POST', path: backups, headers: { ...device.headers, 'Content-Type': form.type } });
    let replied = false;
    const answer = new Promise((ok, fail) => {
      req.on('error', fail); req.on('response', res => { replied = true; const chunks = [];
        res.on('data', chunk => chunks.push(chunk)); res.on('error', fail);
        res.on('end', () => ok({ status: res.statusCode, body: JSON.parse(Buffer.concat(chunks).toString()) }));
      });
    });
    try {
      req.write(opening); req.write(part.subarray(0, split));
      await until(async () => {
        const [stage] = await readdir(box.storage.incoming);
        if (!stage) return false;
        try { return (await stat(join(box.storage.incoming, stage, 'payload'))).size > 0; }
        catch (error) { if (error.code === 'ENOENT') return false; throw error; }
      });
      assert.equal(replied, false); assert.equal(await count(), 0);
      req.write(part.subarray(split)); for (const chunk of rest) req.write(chunk); req.end();
      const result = await answer; assert.equal(result.status, 201); assert.equal(result.body.sha256, sha(bytes));
      assert.equal(result.body.size_bytes, bytes.length);
    } finally { req.destroy(); }
  });

  it('recalcula hash incluso para un duplicado declarado; rechaza tamaño distinto, nombres inseguros y multipart incompleto', async () => {
    const original = Buffer.from('abc'), bytes = Buffer.from('abd'); assert.equal((await upload(original)).status, 201);
    for (const [options, code] of [[{ hash: sha(original) }, 'HASH_MISMATCH'], [{ hash: 'no-es-hex' }, 'INVALID_MULTIPART'],
      [{ size: '4' }, 'SIZE_MISMATCH'], [{ filename: 'other/msgstore.db.crypt15' }, 'INVALID_FILENAME'],
      [{ filename: 'msgstore%2Ffile.crypt15' }, 'INVALID_FILENAME'], [{ order: ['file', 'sha256', 'sha256'] }, 'INVALID_MULTIPART'],
      [{ order: ['file', 'size_bytes'] }, 'INVALID_MULTIPART'], [{ incomplete: true }, 'INVALID_MULTIPART']]) {
      problem(await upload(bytes, options), 400, code);
    }
    problem(await upload(Buffer.alloc(0)), 400, 'SIZE_MISMATCH'); assert.equal(await count(), 1);
    assert.equal((await readdir(join(box.storage.root, device.id))).length, 2); assert.deepEqual(await readdir(box.storage.incoming), []);
  });

  it('límite inclusivo: acepta el último byte y responde 413 por exceso real o declarado, incluso sin Content-Length', async () => {
    const exact = randomBytes(box.max); assert.equal((await upload(exact)).status, 201);
    problem(await upload(Buffer.concat([exact, Buffer.from([1])]), { size: '1' }), 413, 'PAYLOAD_TOO_LARGE');
    problem(await upload(Buffer.from('a'), { size: '8589934593' }), 413, 'PAYLOAD_TOO_LARGE');
    problem(await upload(Buffer.from('a'), { hash: 'a'.repeat(65) }), 413, 'PAYLOAD_TOO_LARGE');
    assert.equal(await count(), 1); assert.deepEqual(await readdir(box.storage.incoming), []);
  });

  it('corte en tránsito y concurrencia acotada: libera ambos temporales sin filas', async () => {
    const prefix = '--partial\r\nContent-Disposition: form-data; name="file"; filename="msgstore.db.crypt15"\r\nContent-Type: application/octet-stream\r\n\r\n';
    const holds = Array.from({ length: 2 }, () => {
      const req = https.request({ ...box.address, method: 'POST', path: backups,
        headers: { ...device.headers, 'Content-Type': 'multipart/form-data; boundary=partial' } });
      req.on('error', () => {}); req.write(prefix + 'abc'); return req;
    });
    try {
      await until(async () => (await readdir(box.storage.incoming)).length === 2);
      const limited = await upload(Buffer.from('small')); problem(limited, 429, 'RATE_LIMITED'); assert.ok(Number(limited.headers['retry-after']) > 0);
    } finally { holds.forEach(req => req.destroy()); }
    await until(async () => !(await readdir(box.storage.incoming)).length); assert.equal(await count(), 0);
  });

  it('telemetría estricta: alta, repetición, conflicto y límite de 8 KiB', async () => {
    const event = { event_id: randomUUID(), occurred_at: '2026-12-28T13:00:00.001Z', app_version_code: 2, state: 'NO_CHANGES', reason: 'EMPTY' };
    const results = await Promise.all([postEvent(event), postEvent(event)]); assert.deepEqual(results.map(res => res.status).sort(), [200, 201]);
    for (const res of results) assert.deepEqual(res.body, { event_id: event.event_id });
    problem(await postEvent({ ...event, reason: 'UNCHANGED' }), 409, 'EVENT_ID_CONFLICT');
    for (const override of [{ reason: 'CONFIRMED' }, { state: 'NOT_SET' }, { app_version_code: '2' }, { extra: 'unexpected' }]) {
      problem(await postEvent({ ...event, ...override }), 400, 'INVALID_EVENT');
    }
    problem(await box.request('POST', telemetry, { ...device.headers, 'Content-Type': 'application/json' }, '{'), 400, 'INVALID_EVENT');
    problem(await postEvent(event, { 'Content-Encoding': 'gzip' }), 415, 'UNSUPPORTED_MEDIA_TYPE');
    problem(await postEvent({ ...event, extra: 'x'.repeat(8192) }), 413, 'PAYLOAD_TOO_LARGE');
    assert.equal((await box.pool.query('SELECT count(*)::int AS count FROM telemetry_events')).rows[0].count, 1);
  });

  it('manifiesto autenticado: 404 ausente, 200 exacto y 503 ante publicación inválida', async () => {
    const get = () => box.request('GET', manifest, device.headers);
    problem(await get(), 404, 'MANIFEST_NOT_PUBLISHED');
    const version = { versionCode: 2, versionName: '1.1.0', apkUrl: box.apkOrigin + '/app-2.apk', sha256: sha('synthetic-apk') };
    await writeFile(box.manifestFile, JSON.stringify(version)); const result = await get(); assert.equal(result.status, 200); assert.deepEqual(result.body, version);
    for (const invalid of [JSON.stringify({ ...version, extra: 'no' }), JSON.stringify({ ...version, apkUrl: 'https://other.invalid/app.apk' }), '{']) {
      await writeFile(box.manifestFile, invalid); problem(await get(), 503, 'UNAVAILABLE');
    }
  });

  it('fallo antes del commit: compensación; commit con resultado desconocido: conservar y repetir sin duplicar', async () => {
    await box.pool.query("ALTER TABLE backups ADD CONSTRAINT test_reject CHECK (filename <> 'msgstore-rollback.crypt15')");
    try { problem(await upload(Buffer.from('abc'), { filename: 'msgstore-rollback.crypt15' }), 503, 'UNAVAILABLE'); }
    finally { await box.pool.query('ALTER TABLE backups DROP CONSTRAINT test_reject'); }
    assert.equal(await count(), 0); assert.deepEqual(await readdir(join(box.storage.root, device.id)), []);
    const missingAck = new Repository({ connect: async () => {
      const client = await box.pool.connect();
      return { release: broken => client.release(broken), query: async (...args) => {
        const answer = await client.query(...args);
        if (args[0] === 'COMMIT') throw Error('Acuse SQL perdido después del commit real');
        return answer;
      } };
    } }, box.storage);
    await assert.rejects(missingAck.backup(device.identity, async path => {
      await writeFile(path, 'abc'); return { filename: 'msgstore.db.crypt15', sha256: sha('abc'), size_bytes: 3 };
    }), /Acuse SQL perdido/);
    await box.repo.reconcile(); const retry = await upload(Buffer.from('abc')); assert.equal(retry.status, 200); assert.equal(await count(), 1);
  });

  it('reconciliación separa huérfanos, protege una carga activa y nunca acusa datos ausentes o corruptos', async () => {
    const bytes = Buffer.from('abc'); assert.equal((await upload(bytes)).status, 201);
    const { storage_relpath } = (await box.pool.query('SELECT storage_relpath FROM backups')).rows[0];
    const path = join(box.storage.root, storage_relpath);
    const orphan = join(box.storage.root, device.id, 'unconfirmed.crypt15'); await writeFile(orphan, 'orphan');
    const live = randomUUID(), abandoned = randomUUID(); const lease = await box.pool.connect();
    try {
      await lease.query('SELECT pg_advisory_lock(hashtextextended($1,0))', ['wa:stage:' + live]);
      for (const name of [live, abandoned]) await mkdir(join(box.storage.incoming, name));
      await box.repo.reconcile(); assert.deepEqual(await readdir(box.storage.incoming), [live]);
      assert.equal((await readdir(join(box.storage.root, '.quarantine'))).length, 1);
      await assert.rejects(readFile(orphan), { code: 'ENOENT' });
    } finally { lease.release(true); }
    await writeFile(path, 'abd'); problem(await upload(bytes), 503, 'UNAVAILABLE'); await assert.rejects(box.repo.reconcile());
    await writeFile(path, bytes); await unlink(path + '.json'); problem(await upload(bytes), 503, 'UNAVAILABLE');
  });

  it('entrega positiva de Nodemailer por TLS a un buzón sintético, sin archivo ni bearer', async () => {
    let message, recipient;
    const sink = new SMTPServer({ secure: true, key: await readFile(join(box.dir, 'key.pem')), cert: await readFile(join(box.dir, 'cert.pem')),
      authOptional: true, disabledCommands: ['AUTH'], disableReverseLookup: true,
      onData(stream, session, done) {
        const chunks = []; stream.on('data', chunk => chunks.push(chunk)); stream.once('error', done);
        stream.once('end', () => { message = Buffer.concat(chunks).toString(); recipient = session.envelope.rcptTo[0].address; done(); });
      } });
    await new Promise((ok, fail) => { sink.once('error', fail); sink.listen(0, '127.0.0.1', ok); });
    try {
      const backup = await upload(Buffer.from('fixture-mail-content')); assert.equal(backup.status, 201);
      const sender = `import {smtpSender} from ${JSON.stringify(new URL('../dist/mail.js', import.meta.url).href)};
        await smtpSender({SMTP_HOST:'127.0.0.1',SMTP_PORT:Number(process.argv[1]),SMTP_SECURE:true,SMTP_USER:'',SMTP_PASSWORD:'',
          MAIL_FROM:'backup@example.invalid',MAIL_TO:'operator@example.invalid'})(process.argv[2]);`;
      await deliverOne(box.runtime, async id => {
        await promisify(execFile)(process.execPath, ['--input-type=module', '-e', sender, String(sink.server.address().port), id],
          { env: { ...process.env, NODE_EXTRA_CA_CERTS: join(box.dir, 'cert.pem') }, timeout: 12_000 });
      });
      assert.equal((await box.pool.query('SELECT mail_state FROM backups')).rows[0].mail_state, 'sent');
      assert.equal(recipient, 'operator@example.invalid'); assert.match(message, /Content-Type: text\/plain/i);
      assert.ok(message.replace(/=\r?\n/g, '').includes(backup.body.backup_id));
      assert.doesNotMatch(message, /attachment|fixture-mail-content|msgstore/i); assert.ok(!message.includes(device.headers.Authorization.slice(7)));
    } finally { await new Promise(ok => sink.close(ok)); }
  });

  it('SMTP fuera de HTTP: caída real del transporte, lease exclusivo, reintento y terminación al quinto intento', async () => {
    const bytes = Buffer.from('abc'); const original = await upload(bytes); assert.equal(original.status, 201);
    const offline = net.createServer(socket => socket.destroy());
    await new Promise(ok => offline.listen(0, '127.0.0.1', ok));
    try {
      const send = smtpSender({ SMTP_HOST: '127.0.0.1', SMTP_PORT: offline.address().port, SMTP_SECURE: true, SMTP_USER: '', SMTP_PASSWORD: '',
        MAIL_FROM: 'backup@example.invalid', MAIL_TO: 'test@example.invalid' });
      await deliverOne(box.runtime, send);
    } finally { await new Promise(ok => offline.close(ok)); }
    const state = async () => (await box.pool.query('SELECT mail_state,mail_attempts FROM backups WHERE backup_id=$1', [original.body.backup_id])).rows[0];
    assert.deepEqual(await state(), { mail_state: 'pending', mail_attempts: 1 });
    await box.pool.query('UPDATE backups SET mail_due_at=now()');
    const accepted = Promise.withResolvers(), blocked = Promise.withResolvers();
    const sending = deliverOne(box.runtime, async id => { accepted.resolve(id); await blocked.promise; throw Error('Resultado tardío'); });
    try {
      assert.equal(await accepted.promise, original.body.backup_id);
      assert.equal(await deliverOne(box.runtime, () => assert.fail('No reclamar dos veces')), false);
      const retry = await upload(bytes); assert.equal(retry.status, 200); assert.deepEqual(retry.body, original.body);
      await box.pool.query('UPDATE backups SET mail_due_at=now() WHERE backup_id=$1', [original.body.backup_id]);
      assert.equal(await deliverOne(box.runtime, async () => {}), true);
    } finally { blocked.resolve(); await sending; }
    assert.deepEqual(await state(), { mail_state: 'sent', mail_attempts: 3 });
    const second = await upload(Buffer.from('otro')); assert.equal(second.status, 201);
    for (let attempt = 0; attempt < 5; attempt++) {
      await box.pool.query('UPDATE backups SET mail_due_at=now() WHERE backup_id=$1', [second.body.backup_id]);
      assert.equal(await deliverOne(box.runtime, async () => { throw Error('offline'); }), true);
    }
    assert.equal((await box.pool.query('SELECT mail_state FROM backups WHERE backup_id=$1', [second.body.backup_id])).rows[0].mail_state, 'failed');
    assert.equal(await deliverOne(box.runtime, () => assert.fail('No sexto envío')), false);
  });
});