import { Pool } from 'pg';

export function openPool(url: string): Pool {
  const pool = new Pool({ connectionString: url, max: 12, connectionTimeoutMillis: 10_000, application_name: 'wa-ingest' });
  pool.on('error', () => console.error('PostgreSQL: conexión inactiva perdida.'));
  return pool;
}

export async function checkVersion(pool: Pool): Promise<void> {
  const result = await pool.query<{ server_version_num: string }>('SHOW server_version_num');
  if (result.rows[0]?.server_version_num !== '160016') throw Error('Se requiere PostgreSQL 16.16.');
}