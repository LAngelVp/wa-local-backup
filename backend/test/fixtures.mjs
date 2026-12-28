import assert from 'node:assert/strict';
import { execFile, spawn, spawnSync } from 'node:child_process';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { mkdtemp, open, readFile, rm, writeFile } from 'node:fs/promises';
import https from 'node:https';
import net from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { Pool } from 'pg';
import { checkVersion } from '../dist/database.js';
import { createApp } from '../dist/http.js';
import { Repository } from '../dist/repository.js';
import { Storage } from '../dist/storage.js';

const execute = promisify(execFile);
export const sha = bytes => createHash('sha256').update(bytes).digest('hex');
export async function until(check, timeout = 8000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) { if (await check()) return; await delay(25); }
  throw Error('Se agotó la espera de la fixture.');
}

async function unusedPort() {
  const socket = net.createServer();
  await new Promise((ok, fail) => socket.once('error', fail).listen(0, '127.0.0.1', ok));
  const port = socket.address().port;
  await new Promise(ok => socket.close(ok));
  return port;
}

async function database(dir, cleanups) {
  let url = process.env.WA_TEST_DATABASE_URL;
  if (url) {
    const parsed = new URL(url);
    assert.ok(['postgres:', 'postgresql:'].includes(parsed.protocol) && parsed.hostname === '127.0.0.1' &&
      parsed.pathname === '/wa_test' && !parsed.search && !parsed.hash, 'Solo se acepta la base de pruebas wa_test en loopback.');
  } else {
    assert.ok(process.env.WA_PG_BIN, 'Definir WA_PG_BIN (binarios PG 16.16) o WA_TEST_DATABASE_URL; nunca se usa DATABASE_URL.');
    const binary = name => join(process.env.WA_PG_BIN, name + (process.platform === 'win32' ? '.exe' : ''));
    const password = randomBytes(32).toString('hex'), port = await unusedPort(), data = join(dir, 'pgdata');
    const passfile = join(dir, 'bootstrap');
    await writeFile(passfile, password + '\n', { mode: 0o600 });
    try { await execute(binary('initdb'), ['-D', data, '-U', 'wa_fixture', '--pwfile', passfile, '-A', 'scram-sha-256', '--no-locale', '-E', 'UTF8'], { timeout: 90_000 }); }
    finally { await rm(passfile, { force: true }); }
    const log = await open(join(dir, 'postgres.log'), 'wx', 0o600);
    const child = spawn(binary('postgres'), ['-D', data, '-p', String(port), '-h', '127.0.0.1'], { stdio: ['ignore', log.fd, log.fd], windowsHide: true });
    await log.close();
    const exited = new Promise((ok, fail) => { child.once('error', fail); child.once('exit', ok); });
    cleanups.push(async () => {
      if (child.exitCode === null && child.signalCode === null) await execute(binary('pg_ctl'), ['-D', data, '-m', 'fast', '-w', '-t', '20', 'stop']);
      await exited;
    });
    url = `postgresql://wa_fixture:${password}@127.0.0.1:${port}/postgres`;
    await until(async () => {
      if (child.exitCode !== null) throw Error('PostgreSQL desechable terminó antes de aceptar conexiones.');
      const probe = new Pool({ connectionString: url, connectionTimeoutMillis: 1000 });
      try { const result = await probe.query('SHOW data_directory'); return resolve(result.rows[0].data_directory) === resolve(data); }
      catch { return false; } finally { await probe.end(); }
    }, 30_000);
  }
  const admin = new Pool({ connectionString: url });
  cleanups.push(() => admin.end());
  await checkVersion(admin);
  const schema = 'wa_test_' + randomBytes(16).toString('hex');
  await admin.query(`CREATE SCHEMA ${schema}`);
  cleanups.push(() => admin.query(`DROP SCHEMA ${schema} CASCADE`));
  const pool = new Pool({ connectionString: url, options: `-c search_path=${schema}`, max: 12 });
  cleanups.push(() => pool.end());
  const scoped = new URL(url);
  scoped.searchParams.set('options', `-c search_path=${schema}`);
  const env = { ...process.env, DATABASE_URL: scoped.href };
  await execute(process.execPath, [fileURLToPath(new URL('../dist/migrate.js', import.meta.url))], { env });
  function deviceCommand(action, id, input = '') {
    const result = spawnSync(process.execPath, [fileURLToPath(new URL('../dist/device.js', import.meta.url)), action, id],
      { env, input, encoding: 'utf8', timeout: 12_000 });
    if (result.error) throw result.error;
    if (input) assert.ok(!(result.stdout + result.stderr).includes(input));
    return result.status;
  }
  let runtime = pool;
  if (!process.env.WA_TEST_DATABASE_URL) {
    await pool.query(`CREATE ROLE wa_api; GRANT USAGE ON SCHEMA ${schema} TO wa_api`);
    await pool.query(await readFile(new URL('../sql/runtime_grants.sql', import.meta.url), 'utf8'));
    runtime = new Pool({ connectionString: url, options: `-c search_path=${schema} -c role=wa_api`, max: 12 });
    cleanups.push(() => runtime.end());
    assert.equal((await runtime.query('SELECT current_user')).rows[0].current_user, 'wa_api');
  }
  return { pool, runtime, deviceCommand };
}

export async function fixture() {
  const dir = await mkdtemp(join(tmpdir(), 'wa-test-'));
  const cleanups = [() => rm(dir, { recursive: true, force: true, maxRetries: 5 })];
  async function close() { for (const cleanup of cleanups.reverse()) await cleanup(); }
  try {
    const { pool, runtime, deviceCommand } = await database(dir, cleanups);
    const key = join(dir, 'key.pem'), cert = join(dir, 'cert.pem');
    await execute('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-sha256', '-noenc', '-days', '1', '-subj', '/CN=localhost',
      '-addext', 'subjectAltName=IP:127.0.0.1', '-keyout', key, '-out', cert]);
    const ca = await readFile(cert);
    const storage = new Storage(join(dir, 'storage'), process.platform === 'win32' ? async () => {} : undefined);
    const repo = new Repository(runtime, storage);
    await repo.reconcile();
    const manifestFile = join(dir, 'version.json'), apkOrigin = 'https://releases.example.invalid', max = 256 * 1024;
    const app = createApp(repo, { manifestFile, apkOrigin, maxBytes: max, concurrentUploads: 2 });
    const server = https.createServer({ cert: ca, key: await readFile(key) }, app);
    await new Promise((ok, fail) => server.once('error', fail).listen(0, '127.0.0.1', ok));
    cleanups.push(() => new Promise(ok => { server.close(ok); server.closeAllConnections(); }));
    async function device() {
      const id = randomUUID(), token = randomBytes(32).toString('base64url');
      const digest = Buffer.from(sha(token), 'hex');
      await pool.query('INSERT INTO devices(device_id,token_sha256) VALUES ($1,$2)', [id, digest]);
      return { id, identity: { device: id, digest }, headers: { 'X-Device-Id': id, Authorization: 'Bearer ' + token } };
    }
    const address = { host: '127.0.0.1', port: server.address().port, ca, agent: false };
    function request(method, path, headers = {}, body) {
      return new Promise((ok, fail) => {
        const req = https.request({ ...address, method, path, headers }, res => {
          const parts = [];
          res.on('data', chunk => parts.push(chunk)); res.once('error', fail);
          res.on('end', () => { try { ok({ status: res.statusCode, headers: res.headers, body: JSON.parse(Buffer.concat(parts).toString('utf8')) }); } catch (error) { fail(error); } });
        });
        req.on('error', fail); req.setTimeout(8000, () => req.destroy(Error('Petición de prueba agotada')));
        if (Array.isArray(body)) { for (const chunk of body) req.write(chunk); req.end(); } else req.end(body);
      });
    }
    return { dir, pool, runtime, deviceCommand, storage, repo, device, address, request, close, manifestFile, apkOrigin, max };
  } catch (error) { await close(); throw error; }
}

export function multipart(bytes, options = {}) {
  const boundary = 'wa-' + randomUUID();
  const parts = { file: Buffer.concat([Buffer.from(`Content-Disposition: form-data; name="file"; filename="${options.filename ?? 'msgstore.db.crypt15'}"\r\nContent-Type: application/octet-stream\r\n\r\n`), bytes]),
    sha256: Buffer.from(`Content-Disposition: form-data; name="sha256"\r\n\r\n${options.hash ?? sha(bytes)}`),
    size_bytes: Buffer.from(`Content-Disposition: form-data; name="size_bytes"\r\n\r\n${options.size ?? bytes.length}`) };
  const chunks = (options.order ?? ['file', 'sha256', 'size_bytes']).flatMap(name => [Buffer.from(`--${boundary}\r\n`), parts[name], Buffer.from('\r\n')]);
  if (!options.incomplete) chunks.push(Buffer.from(`--${boundary}--\r\n`));
  return { chunks, type: `multipart/form-data; boundary=${boundary}` };
}