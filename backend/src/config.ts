import { resolve } from 'node:path';
import { z } from 'zod';
import { httpsUrl } from './contract.js';

const port = z.coerce.number().int().min(1).max(65535);
const path = z.string().min(1).transform(value => resolve(value));
export const databaseUrl = z.url({ protocol: /^postgres(?:ql)?$/ });
const settings = z.object({
  DATABASE_URL: databaseUrl, STORAGE_DIR: path, TLS_CERT_FILE: path, TLS_KEY_FILE: path, APP_MANIFEST_FILE: path,
  HOST: z.string().min(1).default('127.0.0.1'), PORT: port.default(8443),
  APK_ORIGIN: z.string().refine(value => {
    const url = httpsUrl(value);
    return url && (value === url.origin || value === url.origin + '/');
  }).transform(value => new URL(value).origin),
  SMTP_HOST: z.string().min(1), SMTP_PORT: port, SMTP_SECURE: z.enum(['true', 'false']).transform(value => value === 'true'),
  SMTP_USER: z.string().default(''), SMTP_PASSWORD: z.string().default(''), MAIL_FROM: z.email(), MAIL_TO: z.email()
}).refine(value => Boolean(value.SMTP_USER) === Boolean(value.SMTP_PASSWORD), { path: ['SMTP_USER'] });

export type Settings = z.output<typeof settings>;
export function loadSettings(env: NodeJS.ProcessEnv): Settings {
  const result = settings.safeParse(env);
  if (!result.success) throw Error('Revisar configuración: ' + result.error.issues.map(issue => issue.path.join('.')).join(', '));
  return result.data;
}