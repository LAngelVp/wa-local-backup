import dotenv from 'dotenv';
import { z } from 'zod';
import { databaseUrl } from './config.js';
import { tokenDigest, UUID } from './contract.js';
import { checkVersion, openPool } from './database.js';

dotenv.config({ quiet: true });
async function device(): Promise<void> {
  const [action, id] = z.tuple([z.enum(['add', 'rotate', 'disable']), z.string().regex(UUID)]).parse(process.argv.slice(2));
  let digest: Buffer | undefined;
  if (action !== 'disable') {
    if (process.stdin.isTTY) throw Error('Se requiere stdin privado');
    let length = 0;
    const chunks: Buffer[] = [];
    for await (const chunk of process.stdin) {
      length += chunk.length;
      if (length > 45) throw Error('Token inválido');
      chunks.push(chunk);
    }
    digest = tokenDigest(Buffer.concat(chunks).toString('utf8').replace(/\r?\n$/, ''));
  }
  const pool = openPool(databaseUrl.parse(process.env.DATABASE_URL));
  try {
    await checkVersion(pool);
    const result = action === 'add' ? await pool.query('INSERT INTO devices(device_id,token_sha256) VALUES ($1,$2)', [id, digest]) :
      action === 'rotate' ? await pool.query('UPDATE devices SET token_sha256=$2 WHERE device_id=$1 AND enabled', [id, digest]) :
      await pool.query('UPDATE devices SET enabled=false WHERE device_id=$1', [id]);
    if (result.rowCount !== 1) throw Error('Sin cambios');
    console.log('Operación sobre dispositivo completada.');
  } finally { await pool.end(); }
}
device().catch(() => { console.error('Operación no aplicada. Revisar acción, UUID, token por stdin y acceso administrativo a PostgreSQL.'); process.exitCode = 1; });