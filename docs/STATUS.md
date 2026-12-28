# Estado del monorepo

**Actualizado:** 2026-12-28. **Fase 0 aprobada. Fase 1 implementada; cierre pendiente de evidencia en GitHub Actions.** El titular autorizó el esqueleto, el workflow y los dos ajustes de D-08. Fase 2 y Fase 3 no están autorizadas.

## Checklist y compuertas

- [x] **Fase 0: documentación y memoria.** Especificación funcional, arquitectura, contrato HTTP/SQL, procedimiento de firma, estado y dos guías de agentes sincronizadas. No se generaron fuentes, workflow, APK ni credenciales.
- [ ] **Fase 1: esqueleto Android y CI/CD.** Implementación y validación local terminadas. La casilla de cierre queda abierta hasta verificar un run real en Actions con el APK firmado y su `.sha256`.
- [ ] **Fase 2: lógica Android.** Requiere cierre de Fase 1 y nueva aprobación. Implementar SAF, verificación de estabilidad, hash, trabajo periódico/manual, foreground, OkHttp y diagnóstico. Salida: pruebas con ficheros sintéticos, red interrumpida, concesión revocada y límites de Android 14/15. Actualizar memoria y pedir paso a Fase 3.
- [ ] **Fase 3: backend y cierre del ciclo.** Requiere cierre de Fase 2 y nueva aprobación. Implementar los tres endpoints, autenticación, DDL, configuración de ejemplo, PostgreSQL con Compose, almacenamiento por dispositivo y correo asíncrono. Salida: demostrar idempotencia, integridad, manejo de fallos y recorrido Android-servidor; registrar evidencias o bloqueos y cerrar el ciclo inicial.

**Fuera del ciclo:** Fase 4 opcional para panel Angular. No se planifica código de Messenger ni de WhatsApp Business.

## Dónde retomar

| Referencia | Qué decide |
| --- | --- |
| [SPEC.md](SPEC.md) | RF-01 a RF-14, aceptación, estados de salud y límites de privacidad. |
| [ARCHITECTURE.md](ARCHITECTURE.md) | Componentes previstos, versiones fijas y fuentes, permisos, restricciones del SO, CI y orden de confirmación. |
| [API_CONTRACT.md](API_CONTRACT.md) | Formato exacto de las peticiones, recibos y errores, manifiestos y DDL de las tres tablas. |
| [SETUP_KEYSTORE.md](SETUP_KEYSTORE.md) | Procedimiento manual de Codespaces para crear, custodiar y verificar el JKS y dar de alta los cuatro Actions Secrets. |
| [AGENTS.md](../AGENTS.md) y [.github/copilot-instructions.md](../.github/copilot-instructions.md) | Reglas de ejecución y de relevo; mismo contenido esencial con enlaces relativos a cada ubicación. |

## Registro de decisiones

| ID | Decisión y motivo |
| --- | --- |
| D-01 | Solo WhatsApp personal y archivos ya cifrados. No root ni claves de WhatsApp: ambos extremos registran el SHA-256 de los bytes opacos. No se promete restauración de chats. |
| D-02 | SAF con consentimiento y concesión persistente de lectura. `BackupSourceProvider` aísla el origen; que el fabricante no exponga el árbol no autoriza pedir `MANAGE_EXTERNAL_STORAGE`. |
| D-03 | Dos muestras separadas por 5 s y verificación posterior de conteo/metadatos. Deduplicación local solo de hashes confirmados para ese destino y restricción remota única por dispositivo/hash; `200` por repetición devuelve el recibo original. |
| D-04 | WorkManager cada 6 h con red, más ejecución manual serializada. El umbral es estricto: más de 50 000 000 bytes. En API 35 la cuota del FGS es acumulada, no un presupuesto nuevo cada 6 h. |
| D-05 | Archivo y manifiesto privados antes del acuse; PostgreSQL registra custodia. El correo se reclama desde la fila confirmada y no condiciona la respuesta HTTP. La telemetría es independiente y se reenvía con el mismo ID. |
| D-06 | Solo Bash/Git Bash; prohibidos CMD y PowerShell. Sin Android Studio ni JDK local. Gradle instalado por `gradle/actions/setup-gradle@v4` en Actions, sin dependencia del JAR de wrapper. |
| D-07 | Sideload con `dev.appmovilback.backup`, firma persistente y `versionCode` creciente. Distinguir la huella del certificado, el hash de cada APK y el de cada respaldo. Un artefacto de CI no es una URL estable para el manifiesto. |
| D-08 | Cambio autorizado el 2026-12-28 antes de crear archivos de Fase 1: `androidx.work:work-runtime-ktx:2.10.0` estable incluye la corrección de `onTimeout` de `dataSync`; Node.js `22.24.0` fija la línea 22 LTS mantenida para el futuro backend. Sustituyen WorkManager 2.9.1 y la línea 20 de Node, respectivamente. La prueba de cuota en API 35 sigue siendo obligatoria en Fase 2. |

## Evidencia de Fase 0

- En Git Bash se comprobaron los 14 requisitos, las tres rutas, los tres ejemplos JSON (incluido el hash de muestra), las tres tablas y las claves de idempotencia documentadas. Se contrastaron el patrón de nombres y el ejemplo de transporte con espacios y UTF-8.
- Se comprobaron la lista documental de permisos y acciones, la correspondencia de versiones entre arquitectura y guías, y la equivalencia del texto de ambos archivos de agentes, salvo sus enlaces relativos.
- Se analizaron los seis bloques de la guía de firma con `bash -n` y los cuatro nombres de Secrets. **No** se ejecutaron esos bloques, no se creó un Codespace ni se configuraron Secrets. El registro no contiene credenciales.
- La validación es documental: no se resolvieron dependencias Gradle/npm, no se compiló ni firmó un APK, no se ejecutó el DDL, no se enviaron archivos ni correo y no se probó ningún dispositivo. La carpeta `.sf/` preexistente queda fuera del proyecto y no se modificó como parte de esta fase.

## Evidencia de Fase 1

- **Android:** [módulo Gradle](../android-app/app/build.gradle.kts), [manifiesto](../android-app/app/src/main/AndroidManifest.xml) y [MainActivity](../android-app/app/src/main/java/dev/appmovilback/backup/MainActivity.kt). La versión inicial de release es `1.0.0` (código `1`); debug usa `.debug` y firma independiente. La pantalla muestra la versión y abre los ajustes del sistema. No se implementó escáner, selección SAF, worker ni tráfico de red.
- **Pipeline:** [android-release.yml](../.github/workflows/android-release.yml) prepara SDK 35, Temurin 17 y Gradle 8.9, comprueba debug sin Secrets y firma release con un JKS temporal. Exige coincidencia con `ANDROID_SIGNER_SHA256`; los únicos archivos publicables son `app-release.apk` y `app-release.apk.sha256`.
- **Comprobado en Git Bash:** los dos pins precedieron a los archivos nuevos; las siete coordenadas de la app coinciden con la arquitectura. Se analizaron cinco XML, los seis permisos del manifiesto fuente, el launcher, el tipo del servicio y la correspondencia de IDs/recursos con ViewBinding. No es una prueba de AAPT, del manifiesto fusionado ni del renderizado en Android.
- **Comprobado para CI:** YAML estructurado, `actionlint 1.7.7` y `bash -n` de los cuatro pasos de shell. Con bytes e informes sintéticos se comprobaron limpieza del temporal, error de build simulado, rechazo de alias ausente, Base64 inválido y huella ausente/distinta/múltiple; también la comparación válida y el checksum. Estos ensayos no ejecutaron Gradle ni el verificador criptográfico de Android.
- **Pendiente:** este workspace no tiene repositorio Git ni remoto asociado. No hubo run de Actions, compilación local, APK de release, comprobación real del certificado ni instalación. No se crearon credenciales, no se configuraron Secrets y no se publicó nada.

## Próximo paso

1. Publicar estos archivos en `main` del repositorio GitHub autorizado y habilitar Actions. Configurar los cuatro Secrets y la **variable pública** `ANDROID_SIGNER_SHA256` según [SETUP_KEYSTORE.md](SETUP_KEYSTORE.md). No compartir sus valores en el chat.
2. Ejecutar **Actions > Release Android > Run workflow** desde `main`. Tras éxito, descargar el artefacto, extraer ambos archivos y comprobar la suma con `sha256sum --check app-release.apk.sha256` en Bash. Registrar aquí URL/ID del run, SHA del commit y checksum del APK verificado; solo entonces marcar el cierre de Fase 1.
3. Esperar confirmación expresa del titular antes de iniciar la Fase 2. Un run verde no constituye esa autorización.