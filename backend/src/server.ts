import { readFile } from 'node:fs/promises';
import { createServer } from 'node:https';
import dotenv from 'dotenv';
import { loadSettings } from './config.js';
import { checkVersion, openPool } from './database.js';
import { createApp } from './http.js';
import { smtpSender, startMailer } from './mail.js';
import { Repository } from './repository.js';
import { Storage } from './storage.js';

dotenv.config({ quiet: true });
async function main(): Promise<void> {
  if (process.versions.node !== '22.24.0') throw Error('Runtime incorrecto');
  const config = loadSettings(process.env);
  const pool = openPool(config.DATABASE_URL);
  let stage = 'PostgreSQL';
  try {
    await checkVersion(pool);
    stage = 'custodia: esquema, volumen privado o reconciliación';
    const repo = new Repository(pool, new Storage(config.STORAGE_DIR));
    await repo.reconcile();
    stage = 'TLS y escucha';
    const app = createApp(repo, { manifestFile: config.APP_MANIFEST_FILE, apkOrigin: config.APK_ORIGIN });
    const server = createServer({ cert: await readFile(config.TLS_CERT_FILE), key: await readFile(config.TLS_KEY_FILE),
      minVersion: 'TLSv1.2', maxHeaderSize: 16_384, headersTimeout: 30_000, requestTimeout: 4 * 3_600_000 }, app);
    server.setTimeout(60_000, socket => socket.destroy());
    await new Promise<void>((resolve, reject) => { server.once('error', reject); server.listen(config.PORT, config.HOST, resolve); });
    const stopMail = startMailer(pool, smtpSender(config));
    let closing = false;
    const close = async () => {
      if (closing) return;
      closing = true;
      const force = setTimeout(() => server.closeAllConnections(), 15_000).unref();
      try { await Promise.all([stopMail(), new Promise<void>(resolve => server.close(() => resolve()))]); }
      finally { clearTimeout(force); await pool.end(); }
    };
    process.once('SIGINT', close); process.once('SIGTERM', close);
    console.log('API HTTPS disponible.');
  } catch { await pool.end(); throw Error(`Fallo de inicio: ${stage}.`); }
}
main().catch((error: Error) => { console.error(error.message); process.exitCode = 1; });