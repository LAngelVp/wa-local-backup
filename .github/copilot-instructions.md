# Guía de agentes: respaldo personal de WhatsApp

Este monorepo conserva en un backend propio los `msgstore*.crypt14` y `msgstore*.crypt15` de WhatsApp personal en Android. Solo con consentimiento, sin root, sin extraer claves, sin descifrar ni modificar el original. SHA-256 verifica los bytes de extremo a extremo. WhatsApp Business y Messenger quedan fuera; Angular es una Fase 4 opcional, fuera del ciclo 0 a 3.

## Procedimiento obligatorio

1. **En cada tarea, leer primero [docs/STATUS.md](../docs/STATUS.md)**. Identificar fase, autorización, decisiones pendientes y último resultado comprobado. No inferir aprobación por tener una especificación o una fase anterior completada.
2. **SDD:** ningún código, prueba, migración, workflow ni cambio de comportamiento sin especificación previa en `docs/`. Consultar [docs/SPEC.md](../docs/SPEC.md), [docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md) y [docs/API_CONTRACT.md](../docs/API_CONTRACT.md). Si hay contradicción con un requisito fijado, documentar la propuesta y pedir aprobación antes de alterarlo.
3. Trabajar solo en la fase autorizada. **En cada tarea, actualizar `docs/STATUS.md`** con cambios, comprobaciones realmente ejecutadas, límites, bloqueos y próximo paso. Al cerrar cada fase, sincronizar `AGENTS.md`, `.github/copilot-instructions.md` y `docs/STATUS.md`; detenerse y pedir confirmación expresa antes de la siguiente.
4. **Punto de relevo:** Fases 0 a 2 cerradas y aprobadas; el titular confirmó la matriz API 34/35 y el artefacto firmado `v1.1.0` en `main`. Fase 3 implementada y validada localmente (17/17 pruebas con PostgreSQL 16.16), pendiente de revisión del titular. Sin push ni despliegue. La ruta contractual es `POST /api/wa-backups`. Angular sigue fuera del ciclo.

## Entorno y stack

- **Solo Bash/Git Bash; prohibidos CMD y PowerShell** en comandos, ejemplos, validaciones y scripts. No hay Android Studio ni Java/JDK locales. Toda compilación y firma del APK se hace en GitHub Actions. Codespaces solo prepara la identidad según [docs/SETUP_KEYSTORE.md](../docs/SETUP_KEYSTORE.md); no pedir secretos en chat.
- Android 100 % Kotlin nativo, Gradle Kotlin DSL, XML + ViewBinding. `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35`, AGP `8.7.2`, Kotlin `2.0.21`, Gradle `8.9`, Temurin/JVM target `17`. No Ionic, Capacitor ni wrappers web.
- `core-ktx:1.15.0`, `appcompat:1.7.0`, `material:1.12.0`, `work-runtime-ktx:2.10.0`, `documentfile:1.0.1`, `okhttp:4.12.0`, `datastore-preferences:1.1.1`. SAF es el único proveedor autorizado. El pin estable de WorkManager incluye la corrección de `dataSync`; probar el cierre por cuota en API 35 en Fase 2.
- Backend: Node.js `22.24.0` (Node.js 22 LTS), TypeScript `5.9.3` estricto, Express `4.22.3`, PostgreSQL `16.16`. `pg@8.23.1`, `busboy@1.6.0`, `nodemailer@11.4.1`, `zod@4.6.7`, `dotenv@17.2.3`, `helmet@8.1.0`. No inventar versiones ni usar APIs deprecadas.
- Actions: `ubuntu-latest`, `actions/checkout@v4`, `actions/setup-java@v4`, `gradle/actions/setup-gradle@v4` y `actions/upload-artifact@v4`; invocar Gradle instalado en el runner sin depender de `gradle-wrapper.jar`. Sideload con el mismo `applicationId`, keystore persistente y `versionCode` creciente. Exigir cuatro Secrets y la huella pública `ANDROID_SIGNER_SHA256` de la bóveda; nunca sustituir por firma debug.

## Convenciones

- Kotlin: clases en `PascalCase`, funciones y propiedades en `lowerCamelCase`, corutinas cancelables, E/S fuera del hilo principal y recursos cerrados. No reconstruir rutas SAF ni elevar permisos como fallback. Nunca cargar el archivo completo en memoria.
- TypeScript: validar entradas con Zod, separar HTTP, ingesta y persistencia, usar SQL parametrizado y propagar errores asíncronos al middleware de Express 4. Respetar nombres, tipos y códigos del contrato; no confirmar hasta verificar bytes y persistencia. Correo fuera del camino de respuesta.
- Documentación y diagnóstico para el titular en español; identificadores técnicos en inglés. No registrar tokens, contenido ni material de firma. Usar muestras sintéticas en pruebas y distinguir validación documental de evidencia real de ejecución.