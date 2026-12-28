import { readFile } from 'node:fs/promises';
import dotenv from 'dotenv';
import { databaseUrl } from './config.js';
import { checkVersion, openPool } from './database.js';

dotenv.config({ quiet: true });
async function migrate(): Promise<void> {
  const pool = openPool(databaseUrl.parse(process.env.DATABASE_URL));
  try {
    await checkVersion(pool);
    const sql = await readFile(new URL('../sql/001_init.sql', import.meta.url), 'utf8');
    await pool.query(`BEGIN;\n${sql}\nCOMMIT;`);
    console.log('001_init aplicada.');
  } finally { await pool.end(); }
}
migrate().catch(() => { console.error('No se aplicó 001_init. Verificar conexión, versión, permisos y si ya fue aplicada.'); process.exitCode = 1; });