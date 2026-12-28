# Arquitectura del respaldo personal

**Decisión central:** WhatsApp produce el archivo; Android obtiene una instantánea legible con permiso del titular; el backend confirma la custodia de esos mismos bytes. Ningún componente necesita conocer la clave de WhatsApp. [SPEC.md](SPEC.md) define qué se acepta y [API_CONTRACT.md](API_CONTRACT.md) define cómo se intercambia y persiste.

## Estructura objetivo

```text
/                                    Fase que introduce cada superficie
  AGENTS.md                          0: instrucciones desde la raíz
  .github/copilot-instructions.md     0: mismas reglas para Copilot
  docs/                              0: SPEC, ARCHITECTURE, API_CONTRACT, SETUP_KEYSTORE, STATUS
  android-app/                       1: raíz Gradle Kotlin DSL
    settings.gradle.kts, build.gradle.kts
    app/build.gradle.kts
    app/src/main/                    1: manifest, MainActivity Kotlin, layout XML y ViewBinding
                                     2: permisos, scanner, hashing, worker, cliente y diagnóstico
  .github/workflows/android-release.yml  1: compilar y firmar en Actions
  backend/                           3: Express y TypeScript estricto
    src/                             3: autenticación, ingesta, telemetría, versión y correo
    sql/001_init.sql                 3: materialización del DDL contractual
    .env.example, docker-compose.yml 3: configuración sin secretos y PostgreSQL de desarrollo
```

En Fase 1 solo se materializan la app y el workflow. La pantalla inicial muestra el nombre y la versión real instalada (`versionName` y `versionCode`) y permite abrir los detalles de la aplicación en los ajustes de Android. No solicita permisos, no programa trabajos ni contacta con el backend. No hay módulo web. Angular solo se consideraría en una Fase 4 opcional, fuera del ciclo.

## Stack fijado

| Área | Versión o selección para este ciclo |
| --- | --- |
| Android | Kotlin nativo, `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, AGP `8.7.2`, Kotlin `2.0.21`, Gradle `8.9`, JDK Temurin `17` en CI y JVM target `17`. `applicationId`: `dev.appmovilback.backup`, distinto de `com.whatsapp`. |
| UI XML | `androidx.core:core-ktx:1.15.0`, `androidx.appcompat:appcompat:1.7.0`, `com.google.android.material:material:1.12.0`; ViewBinding de AGP. Sin wrappers web. |
| Trabajo, SAF y estado | `androidx.work:work-runtime-ktx:2.10.0`, `androidx.documentfile:documentfile:1.0.1`, `androidx.datastore:datastore-preferences:1.1.1`. |
| Red Android | `com.squareup.okhttp3:okhttp:4.12.0`. TLS normal del sistema; sin excepciones de confianza. |
| Servicio | Node.js `22.24.0` (Node.js 22 LTS), TypeScript `5.9.3` con `strict`, Express `4.22.3`, PostgreSQL `16.16`. |
| Dependencias directas del servidor | `pg@8.23.1`, `busboy@1.6.0`, `nodemailer@11.4.1`, `zod@4.6.7`, `dotenv@17.2.3`, `helmet@8.1.0`. |
| CI | `ubuntu-latest`, `actions/checkout@v4`, `actions/setup-java@v4`, `gradle/actions/setup-gradle@v4`, `actions/upload-artifact@v4`, según el requisito. El runner y los tags mayores no son imágenes inmutables. |

Fuentes de los pins: [compatibilidad AGP](https://developer.android.com/build/releases/past-releases/agp-8-7-0-release-notes), [Core](https://developer.android.com/jetpack/androidx/releases/core#1.15.0), [AppCompat](https://developer.android.com/jetpack/androidx/releases/appcompat#1.7.0), [Material](https://github.com/material-components/material-components-android/releases/tag/1.12.0), [Node 22](https://nodejs.org/dist/v22.24.0/), [PostgreSQL](https://www.postgresql.org/versions.json) y registros publicados de [Express](https://registry.npmjs.org/express/4.22.3), [TypeScript](https://registry.npmjs.org/typescript/5.9.3), [pg](https://registry.npmjs.org/pg/8.23.1), [Busboy](https://registry.npmjs.org/busboy/1.6.0), [Nodemailer](https://registry.npmjs.org/nodemailer/11.4.1), [Zod](https://registry.npmjs.org/zod/4.6.7), [dotenv](https://registry.npmjs.org/dotenv/17.2.3) y [Helmet](https://registry.npmjs.org/helmet/8.1.0). La publicación de una versión no demuestra que el conjunto compile: la resolución Gradle se valida en Actions en Fase 1; en Fase 3 se comprueban `engines`, tipos, avisos de seguridad y transitivas con lockfile y se fija la imagen PostgreSQL por digest verificado. Sin rangos dinámicos ni cambios silenciosos.

**Soporte del runtime:** Node.js 22 está en mantenimiento LTS hasta el **2027-04-30** según el [calendario oficial](https://github.com/nodejs/Release/blob/main/schedule.json). El pin es para el backend de Fase 3; no se instala Node para compilar Android ni se modifica el runtime interno de las acciones de GitHub.

## Flujo de datos

```text
Titular -> destino HTTPS + credencial del dispositivo + selector SAF
  -> concesión persistente de lectura -> URI y metadatos privados en DataStore
WorkManager (cada 6 h / acción manual, red conectada, un trabajo a la vez)
  -> BackupSourceProvider -> candidatos msgstore de la carpeta elegida
  -> dos muestras separadas 5 s -> si no hay estabilidad: posponer ese candidato
  -> para >50 MB: solicitar foreground dataSync antes de la copia larga
  -> temporal privado + conteo + comprobación final del origen -> SHA-256
     -> hash ya confirmado: limpiar, sin POST de archivo
     -> hash nuevo: OkHttp multipart -> HTTPS -> autenticar dispositivo
        -> busboy -> temporal privado + conteo + SHA-256 independiente
        -> verificar -> publicar binario + manifiesto JSON -> commit PostgreSQL
        -> recibo 201/200 -> confirmar hash en DataStore -> limpiar
        -> solo fila nueva confirmada: envío SMTP asíncrono independiente
Resultado local -> POST /api/wa-telemetry (ID estable si se reenvía)
Consulta de versión -> GET /api/wa-app/manifest -> comparar versionCode
  -> descarga explícita -> comprobar SHA-256 del APK -> sideload por el titular
```

## Cliente y acceso al origen

En Fase 2 la actualización por sideload ocupa el `versionCode` 2. Guardar un destino exige un origen HTTPS sin credenciales, ruta, consulta ni fragmento, un UUID canónico y el token del contrato. Cambiar de servidor/dispositivo requiere volver a elegir el árbol; cambiar solo la credencial recupera la operación tras un 401 sin heredar datos de otra identidad. Se ofrece desconectar y detener la programación. En el selector estándar se admiten las carpetas Databases de WhatsApp personal moderna y heredada; para otros proveedores el titular confirma explícitamente la carpeta. La pista del selector no se usa como ruta de lectura.

Para RF-13, el titular configura el origen HTTPS de distribución (por defecto, el de la API). La app comprueba el manifiesto por petición explícita y descarga sin credenciales ni redirecciones solo tras confirmación. Verifica una copia privada antes de permitir exportarla con el selector de archivos para sideload manual; no pide permiso de instalación. Se limita el APK a 256 MiB independientemente del límite para respaldos. En API 35 se reserva conservadoramente tiempo de foreground por intento, global a la app, y se difiere antes de las 6 h; manda siempre la cuota real del SO.

Para no imponer un límite de unos pocos minutos a archivos de varios GiB, separar inactividad HTTP (45 s en lectura o escritura) de duración total de transferencia (hasta 4 h). En API 35, reservar bloques de 20 min antes del foreground y renovarlos a los 19 min si sigue activo, hasta 15 bloques en una ventana conservadora de 24 h más un bloque. Si no queda crédito, cortar la operación cancelable sin confirmar. Una muerte del proceso no devuelve crédito especulativamente.

Pruebas: fixtures opacas en JVM para estabilidad, deduplicación, limpieza y prioridad de estados; pruebas Android con credenciales y certificados exclusivamente sintéticos para contrato HTTPS y persistencia. El paso debug de Actions ejecuta los tests JVM antes de la firma. Los casos que necesitan proveedor del dispositivo, arranque en segundo plano, permiso revocado o cuota reducida se verifican en Android 14/15, nunca mediante compilación local.

En cada job API 34/35, ejecutar `:app:testDebugUnitTest` en un paso propio y comprobar su informe antes de levantar el AVD. En el runner Linux verificar acceso de lectura/escritura a `/dev/kvm` y aceleración utilizable, iniciar ADB y arrancar en frío sin ventana, audio, animación ni guardado de snapshot, con `swiftshader_indirect`. Dar hasta 12 minutos al serial del AVD para completar el arranque y responder al gestor de paquetes. Una salida prematura del proceso falla de inmediato; el vencimiento del plazo devuelve `124`. Ante fallo desde el lanzamiento, mostrar el log de stdout/stderr del emulador en Actions y terminar el proceso propio sin ocultar el código de salida. Solo después del arranque ejecutar `:app:connectedDebugAndroidTest`.

Para revisar una rama sin publicar una release, el workflow manual permite seleccionar `platform_checks`. En ese modo se omite la firma de release, se ejecuta una matriz API 34/35 sin Secrets y se conservan los XML de pruebas; los APK instalados en los AVD usan la firma debug ordinaria. En una release de `main`, la misma matriz debe pasar **para ese mismo commit** antes de la firma, pero solo se publican el APK de release y su `.sha256`. Solo en AVD desechables sin WhatsApp ni inscripción previa, se prepara una carpeta de prueba en el almacenamiento compartido y se usa el selector real. En API 34 se comprueba la revocación; en API 35 se acorta la cuota del SO, se lleva la app a segundo plano durante la transferencia grande y se exige el resultado de parada, la limpieza del temporal y que el proceso siga vivo. Los tests HTTPS usan loopback; no se confía en certificados de prueba en producción.

- **`SafPermissionManager`:** usar Activity Result API para `ACTION_OPEN_DOCUMENT_TREE`; `DocumentsContract.EXTRA_INITIAL_URI` es una pista, no una concesión. Sugerir `Android/media/com.whatsapp/WhatsApp/Databases`, nunca directorios privados de la aplicación. Confirmar con el titular que el árbol corresponde a WhatsApp personal. Probar una lectura antes de sustituir la URI, persistir únicamente el acceso de lectura otorgado y liberar el permiso anterior tras guardar el nuevo. No asumir que todos los fabricantes muestran la carpeta.
- **`BackupSourceProvider`:** contrato de solo lectura: comprobar acceso, enumerar hijos con ID opaco, consultar tamaño/fecha por ID y abrir un stream cerrable. Distinguir acceso denegado, archivo desaparecido, metadatos desconocidos y fallo de proveedor. El escáner no conoce URI ni rutas físicas. Implementación inicial: `DocumentFile.fromTreeUri` + `ContentResolver`; una lista vacía o un cero devueltos por un helper no prueban acceso válido. Usar una consulta que permita distinguir error de cursor vacío. `MANAGE_EXTERNAL_STORAGE` sería otro proveedor, solo con nueva especificación, consentimiento y aprobación explícita: **no se declara, solicita ni activa automáticamente**.
- **`BackupScanner`, `HashUtils`:** orden estable por nombre e ID; dos lecturas del mismo ID, tamaño positivo y fecha conocida e invariable. Copia con nombre temporal generado por la app, conteo y comprobación final; hash en bloques de 64 KiB. No usar fechas o nombres como sustitutos de contenido. Ante varios archivos usar el índice de hashes de RF-06; depurarlo solo después de una enumeración completa válida.
- **`BackupWorker`, `ApiClient`:** trabajos únicos por modalidad más exclusión mutua compartida en el único proceso de la app. Cada snapshot se procesa y limpia antes del siguiente. Usar cuerpo OkHttp que lea el archivo por bloques, timeouts finitos y cancelación de la llamada al cancelar la corutina. `Result.retry()` con backoff exponencial desde 30 s para fallos transitorios; un error permanente queda visible y no desencadena reintentos inmediatos. Eliminar solo temporales propios en `finally` y al recuperar huérfanos bajo el mismo bloqueo.
- El disparador periódico y el botón manual solicitan la misma transferencia puntual única. Así la cancelación desde la notificación detiene ese intento, no el calendario periódico. Un `413` se recuerda por destino y hash **como rechazo, nunca como confirmación**. No volver a enviar esos bytes en ese destino mientras siga vigente la configuración; si el operador corrige el límite puede guardar de nuevo el destino. Un archivo rechazado no impide intentar los demás candidatos válidos.
- **Diagnóstico:** `MainActivity` observa metadatos locales, no vuelve a escanear al dibujar. La credencial se protege con Android Keystore (clave de **esta** app); no se guarda en claro en DataStore, recursos, copias automáticas ni WorkManager. DataStore conserva URI, último nombre, `last_confirmed_sha256`, índice por destino y último resultado. Con red intermitente, conservar hasta 64 eventos pendientes por destino; al desbordar, descartar el más antiguo y registrar el contador local de descartes. Nunca repetir una subida por el solo fallo de telemetría.

## Foreground en Android 14 y 15

| Condición | Comportamiento requerido |
| --- | --- |
| Manifiesto fusionado | Declarar `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS` y `RECEIVE_BOOT_COMPLETED`. Fusionar `androidx.work.impl.foreground.SystemForegroundService` con `tools:node="merge"` y `android:foregroundServiceType="dataSync"`. No crear un segundo servicio para la transferencia. |
| Archivo mayor de 50 000 000 bytes | El `CoroutineWorker` llama a `setForeground(ForegroundInfo(...))`. Desde API 29, incluir `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC`; en API 26 a 28 usar la variante sin tipo. Crear canal desde API 26 y notificación con progreso y cancelación. Exactamente 50 MB no supera el umbral. |
| API 33+ y notificaciones | Pedir `POST_NOTIFICATIONS` en contexto. Si se deniega, sigue siendo obligatorio suministrar la notificación del FGS; el sistema modifica su visibilidad. No confundir con pérdida de permiso SAF. |
| API 34, target 35 | Se exige coherencia entre tipo, permiso específico y `ForegroundInfo`. WorkManager no concede una excepción general a las restricciones de inicio en segundo plano. Ante inicio no permitido, parar, conservar acuses y diferir a una ventana permitida o a una ejecución solicitada por el titular. |
| API 35, target 35 | El presupuesto de `dataSync` en segundo plano es **6 h acumuladas por app en 24 h**, no 6 h por trabajo. Es independiente del intervalo del planificador. Al agotarse, el SO llama a `Service.onTimeout(int, int)`; el servicio debe detenerse con `stopSelf()` en segundos. `BOOT_COMPLETED` no puede arrancar directamente un FGS `dataSync`; dejar que WorkManager reprograme. |

**Cierre por cuota:** `onTimeout` pertenece al servicio de WorkManager, no al `CoroutineWorker`. La [versión estable 2.10.0](https://developer.android.com/jetpack/androidx/releases/work#2.10.0) incluye la [corrección del cierre del FGS](https://developer.android.com/jetpack/androidx/releases/work#2.10.0-alpha03). Limitar el tiempo de E/S y diferir antes de agotar el presupuesto acumulado. **Gate de Fase 2:** probar cuota reducida, cancelación, limpieza y ausencia de fallo del proceso en API 35. Referencias: [tipos en Android 14](https://developer.android.com/about/versions/14/changes/fgs-types-required) y [restricciones en Android 15](https://developer.android.com/about/versions/15/behavior-changes-15#datasync-timeout).

## Ingesta y correo

1. Express autentica antes de aceptar binarios. Helmet protege headers; Zod valida configuración y JSON; SQL parametrizado con `pg`. El volumen `STORAGE_DIR` es privado, no servido por HTTP y no escribible por terceros. Crear temporales con nombres propios y permisos restrictivos. Configurar límites de bytes y tiempos tanto en proxy como en Node para que la subida en streaming sea posible.
2. Terminar y verificar el stream antes de abrir la transacción corta de publicación. Serializar por dispositivo bloqueando su fila en PostgreSQL; comprobar de nuevo dispositivo habilitado y existencia de la copia. Si ya está íntegra, descartar solo el temporal propio y devolver el recibo original. Si hay una fila con ficheros ausentes, no emitir un `200`: señalar indisponibilidad y reconciliar.
3. Para una copia nueva, reservar una ruta sin sobrescritura, preparar y sincronizar binario y manifiesto, publicarlos en el mismo volumen, sincronizar su directorio y confirmar la fila con correo `pending`. Solo entonces devolver `201`. `UNIQUE (device_id, sha256)` arbitra duplicados incluso con varios procesos.
4. Disco y PostgreSQL **no** forman una transacción atómica. En fallo confirmado antes del commit, revertir y limpiar solo archivos propios. En caída o resultado del commit desconocido, no borrar especulativamente: reconciliar en arranque bajo el mismo bloqueo, contrastando fila, manifiesto, hash y tamaño; aislar huérfanos sin acuse, alertar sobre filas incompletas y no notificar copias sin confirmar.
5. Un consumidor reclama filas `pending` vencidas o `sending` con concesión expirada mediante `FOR UPDATE SKIP LOCKED`. Marca `sending`, incrementa `mail_attempts` y usa `mail_due_at` como vencimiento; hace SMTP fuera de la transacción y actualiza solo su intento. Resultado `sent`, reintento diferido o `failed` tras cinco intentos. Un respaldo tiene un solo trabajo lógico; SMTP no garantiza entrega exactamente una vez si el proceso cae después de que el servidor de correo acepte el mensaje.

En Fase 3, `.env.example` dará **nombres y ejemplos no secretos** para conexión PostgreSQL, `STORAGE_DIR`, SMTP/remitente/destinatario y ubicación del manifiesto de actualización. Docker Compose expondrá PostgreSQL de desarrollo solo en loopback, con volumen persistente. El operador definirá retención, respaldo conjunto de volumen/base y restauración probada antes de custodiar datos reales.

El proceso Node termina TLS directamente y no confía en `X-Forwarded-Proto`. Producción requiere un volumen POSIX privado con enlaces duros y `fsync` de directorios; el arranque falla si no puede garantizarlo. La migración inicial es explícita y transaccional, una vez por base vacía. Para altas, rotaciones y bajas el operador usa una herramienta local con un rol separado, nunca una cuarta ruta: el UUID es público, el token entra por stdin y solo se conserva su digest. Una rotación no rehabilita dispositivos deshabilitados. El correo usa TLS implícito o STARTTLS obligatorio. No hay semillas, certificados ni contraseñas de demostración en producción.

Los tests de contrato usan conexiones HTTPS con certificado sintético verificado, un esquema aleatorio en PostgreSQL 16.16 y un volumen temporal. Pueden usar binarios aislados o una base de pruebas dedicada en loopback; nunca toman `DATABASE_URL` operacional como fallback. En Windows, solo el arnés sustituye el `fsync` de directorio que el sistema no ofrece a Node. No confundir esos resultados con una prueba de resistencia a pérdida de alimentación en el volumen de producción.

## Compilación y distribución en la nube

1. En Fase 1 crear el workflow con `workflow_dispatch` y `push` a `main` filtrado por `android-app/**`. Firmar únicamente una revisión confiable de `main`, también en dispatch manual. Permiso mínimo `contents: read`; nunca exponer Secrets en builds de contribuciones no confiables.
2. Runner `ubuntu-latest`: `actions/checkout@v4`, `actions/setup-java@v4` con Temurin 17, SDK de Android 35 en el runner y `gradle/actions/setup-gradle@v4` con `gradle-version: '8.9'`. La acción instala esa distribución y pone `gradle` en `PATH`: **no se invoca `./gradlew` ni se depende de `gradle-wrapper.jar`**. Todos los pasos de shell usan Bash.
3. Decodificar `ANDROID_KEYSTORE_BASE64` con permisos privados en `RUNNER_TEMP`. Pasar `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` por entorno a `signingConfigs`. En `debug` se permite la firma debug ordinaria; si falta cualquier dato de release, fallar sin generar ni publicar una release debug o sin firmar. No guardar secretos en cachés, propiedades versionadas, argumentos o logs.
4. En `android-app/` ejecutar **solo en Actions** `gradle assembleRelease`. Comprobar el APK con `apksigner verify --print-certs` de Build Tools `34.0.0` (predeterminado de AGP 8.7) y exigir un único firmante cuyo SHA-256 coincida con la huella custodiada ([SETUP_KEYSTORE.md](SETUP_KEYSTORE.md)). El titular configura la huella como variable pública de Actions `ANDROID_SIGNER_SHA256` (64 dígitos hexadecimales sin separadores), no como quinto Secret. Su ausencia o discrepancia impide publicar. Generar y comprobar el `.sha256` del **APK firmado**, subir exclusivamente APK y `.sha256` mediante `actions/upload-artifact@v4` y retirar el JKS temporal incluso tras error.
5. Para distribuir, el operador publica el APK verificado en una URL HTTPS estable y activa después el manifiesto definido en el contrato. El sideload es manual: misma clave, mismo `applicationId`, `versionCode` creciente. Una actualización conserva los datos de app por diseño; no promete que Android o el titular no revoquen posteriormente la concesión SAF.