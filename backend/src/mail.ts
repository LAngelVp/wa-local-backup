import nodemailer from 'nodemailer';
import type { Pool } from 'pg';
import type { Settings } from './config.js';

interface MailJob { backup_id: string; mail_attempts: number; mail_state: string }
export type Sender = (backupId: string) => Promise<void>;
export function smtpSender(config: Settings): Sender {
  const transport = nodemailer.createTransport({
    host: config.SMTP_HOST, port: config.SMTP_PORT, secure: config.SMTP_SECURE, requireTLS: !config.SMTP_SECURE,
    ...(config.SMTP_USER ? { auth: { user: config.SMTP_USER, pass: config.SMTP_PASSWORD } } : {}),
    connectionTimeout: 10_000, greetingTimeout: 10_000, socketTimeout: 30_000,
    disableFileAccess: true, disableUrlAccess: true
  });
  return async id => {
    await transport.sendMail({ from: config.MAIL_FROM, to: config.MAIL_TO, subject: 'Prueba de respaldo personal',
      text: `El servidor confirmó el respaldo ${id}. No se adjuntan archivos.` });
  };
}

export async function deliverOne(pool: Pool, send: Sender): Promise<boolean> {
  const claimed = await pool.query<MailJob>(`WITH candidate AS (
    SELECT backup_id FROM backups WHERE mail_state IN ('pending','sending') AND mail_due_at <= now()
    ORDER BY mail_due_at,backup_id LIMIT 1 FOR UPDATE SKIP LOCKED
  ) UPDATE backups AS b SET mail_state=CASE WHEN mail_attempts>=5 THEN 'failed' ELSE 'sending' END,
    mail_attempts=LEAST(mail_attempts+1,5), mail_due_at=now()+interval '2 minutes'
    FROM candidate WHERE b.backup_id=candidate.backup_id RETURNING b.backup_id,b.mail_attempts,b.mail_state`);
  const job = claimed.rows[0];
  if (!job) return false;
  if (job.mail_state === 'failed') return true;
  let state = 'sent';
  try { await send(job.backup_id); } catch { state = job.mail_attempts >= 5 ? 'failed' : 'pending'; }
  await pool.query(`UPDATE backups SET mail_state=$3,mail_due_at=now()+make_interval(secs=>$4)
    WHERE backup_id=$1 AND mail_state='sending' AND mail_attempts=$2`,
  [job.backup_id, job.mail_attempts, state, 30 * 2 ** (job.mail_attempts - 1)]);
  return true;
}

export function startMailer(pool: Pool, send: Sender): () => Promise<void> {
  let stopped = false, running: Promise<void> = Promise.resolve(), timer: NodeJS.Timeout;
  const tick = () => {
    running = (async () => {
      let worked = false;
      try { worked = await deliverOne(pool, send); } catch { console.error('Correo: pendiente de reintento de persistencia.'); }
      if (!stopped) timer = setTimeout(tick, worked ? 0 : 2000);
    })();
  };
  tick();
  return async () => { stopped = true; clearTimeout(timer); await running; };
}