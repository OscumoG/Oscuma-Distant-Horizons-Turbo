# Oscuma DH Turbo v0.2.8 — instalación y uso

Esta versión corresponde a **Minecraft 26.3**, **Java 25** y **Distant Horizons 3.4.0**, protocolo 17. El cliente utiliza el mod original de DH. El nombre interno sigue siendo **DHSupport**, y se conservan la configuración, las claves de servidor/mundo y la base existente.

**La v0.2.8 guarda los LODs generados en el mismo `data.sqlite`.** También solapa las lecturas de chunks existentes con concurrencia limitada y mantiene las solicitudes aceptadas esperando capacidad de generación, en vez de rechazarlas repetidamente cuando el límite adaptativo está ocupado.

## Actualizar desde v0.2.7 o una versión anterior

1. Detén el servidor de forma limpia y conserva una copia del JAR anterior y de la carpeta completa `plugins/DHSupport`.
2. Sustituye el JAR de DHSupport por `Oscuma-Distant-Horizons-Turbo-v0.2.8.jar`. Debe quedar **una sola implementación de DHSupport** en `plugins`.
3. Conserva `config.yml`, `data.sqlite` y las claves existentes. Si usas un `database_path` personalizado, conserva ese archivo y su ruta. No borres la base para instalar esta versión.
4. Integra los ajustes de abajo en el YAML existente, sin duplicar secciones `worlds`, y arranca el servidor.
5. Comprueba que carga v0.2.8, conecta un cliente compatible y consulta `/dhs status`. La línea **Turbo SQLite** muestra lecturas reutilizadas, guardados y errores desde el arranque.

La tabla adicional `turbo_lods` se crea automáticamente. No requiere una conversión manual del esquema ni elimina filas antiguas. Para una copia coherente, realiza el respaldo con el servidor detenido; los archivos WAL/SHM pueden formar parte del estado SQLite mientras está activo y no deben borrarse en uso.

La sustitución del JAR debe hacerse con un reinicio limpio. `/dhs reload` sirve para renovar ajustes/contextos de Turbo después de editar la configuración; no sustituye ese procedimiento de actualización del binario.

`OscumaTurboSmoke.jar` pertenece exclusivamente a servidores desechables de pruebas. No se instala en producción. Si la entrega incluye `SHA256SUMS`, verifica el JAR con `sha256sum` en Linux o `Get-FileHash -Algorithm SHA256` en PowerShell.

## Ajustes principales

La configuración distribuida mantiene Turbo desactivado globalmente. Este ejemplo lo activa en tres mundos y usa los valores de concurrencia de v0.2.8:

```yaml
database_path: "{datadir}/data.sqlite"
generate_new_chunks: false

turbo_enabled: false
turbo_coarse_lods: true
turbo_workers: 16
turbo_initial_workers: 4
turbo_pending: 32
turbo_snapshot_concurrency: 4
turbo_persist_lods: true

turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50

turbo_vegetation: approximate
turbo_structures: false

worlds:
  world:
    turbo_enabled: true
  world_nether:
    turbo_enabled: true
  world_the_end:
    turbo_enabled: true
```

Usa los nombres reales de tus mundos. Mantén los radios, límites de solicitudes, permisos y demás ajustes ya elegidos. No cambies las claves de mundo/servidor para activar la persistencia.

| Ajuste | Qué controla |
| --- | --- |
| `turbo_persist_lods: true` | Guarda predicciones y secciones mixtas en SQLite; es el valor predeterminado y admite override por mundo. Los LODs totalmente reales se guardan incluso si desactivas este ajuste. |
| `turbo_snapshot_concurrency: 4` | Máximo de capturas de chunks existentes en curso por sección admitida. Es global y se limita al rango 1–16. |
| `turbo_workers: 16` | Techo de workers, limitado a 1–32. No significa que los dieciséis generen siempre a la vez. |
| `turbo_initial_workers: 4` | Permisos iniciales de generación; el monitor los ajusta según la presión medida. |
| `turbo_pending: 32` | Límite de trabajos aceptados por la cola Turbo; conserva deduplicación. |

Las lecturas usan chunks ya existentes con generación desactivada y capturan snapshots en sus regiones propietarias. El límite de cuatro lecturas evita lanzar de golpe todas las capturas de todos los workers.

Los antiguos ajustes `turbo_disk_cache`, `turbo_disk_cache_entries`, `turbo_disk_cache_mib` y `turbo_disk_cache_hours` ya no controlan el almacenamiento usado por esta versión. El directorio antiguo `turbo-cache` no se importa a SQLite ni se necesita como almacenamiento activo. No es necesario borrarlo para actualizar.

La vegetación admite `off`, `approximate` y `replay`. La reproducción virtual usa aproximación cuando una característica necesita acceso no compatible al mundo real. `turbo_structures: true` habilita estructuras compatibles; las que requieren acceso no soportado se omiten. Estos ajustes pueden variar por mundo y cambian la identidad que se verifica al reutilizar predicciones.

## Qué se conserva en data.sqlite

| Datos | Tabla | Comportamiento |
| --- | --- | --- |
| LODs originales y nuevos totalmente reales, detalle 6 | `lods` | Conservan la prioridad y el formato original de DHS. |
| Predicciones y secciones mixtas, detalle 6 | `turbo_lods` | Se guardan con identidad de generación y procedencia de los chunks. |
| Predicciones de detalle 7 y 8 | `turbo_lods` | La clave incluye el nivel de detalle para evitar colisiones entre escalas. |

**Las filas persistidas no tienen caducidad por tiempo.** Reiniciar el servidor o expulsar una entrada de la caché RAM no elimina su resultado SQLite. La caché RAM sigue limitada a 256 secciones, 32 MiB y cinco minutos; sus límites no son los del archivo persistente.

Antes de reutilizar una predicción se comprueban su identidad de generación y los estados actuales de sus chunks. Los cambios de terreno invalidan los datos afectados y sus ancestros de detalle grueso. Cuando aparece terreno real, este pasa a tener prioridad. Una predicción nunca reemplaza una fila histórica real con datos inferiores.

Un acierto válido reutiliza los bytes ya codificados y su timestamp, sin volver a muestrear ni comprimir el terreno. Un cambio de generador, materiales, recursos o configuración relevante impide reutilizar datos de otra identidad. Si un plugin modifica registros o plantillas en memoria sin un evento de recarga de recursos, recarga también los contextos de Turbo.

Si no puede obtenerse una identidad fiable, el plugin avisa y mantiene esas predicciones en RAM; el terreno totalmente real se sigue guardando. SQLite usa WAL, sincronización `FULL`, espera de bloqueo de cinco segundos y cierre ordenado de su cola. Un error de escritura no se contabiliza como guardado correcto.

Lo que la versión anterior solo conservaba en RAM no tiene un archivo del que recuperarse después de parar. Esas secciones se calculan cuando vuelven a solicitarse y, desde v0.2.8, quedan guardadas. Los LODs ya presentes en el `data.sqlite` original siguen disponibles.

## Qué comprobar después de arrancar

| Comprobación | Resultado esperado |
| --- | --- |
| `/dhs status` | Informa del límite de generación, presión y contadores Turbo SQLite; los contadores se reinician con el proceso. |
| Primera solicitud sin datos guardados | Genera el LOD y termina su guardado antes de devolver el resultado persistente. |
| Solicitud posterior o tras reinicio | Reutiliza SQLite si identidad y fuentes siguen siendo válidas. La cifra de reutilización Turbo cuenta `turbo_lods`, no las lecturas ordinarias de `lods`. |
| Terreno distante sintético | Produce datos visuales sin crear chunks jugables para esa petición. |
| Cambios de bloques o aparición de chunks reales | Invalidan predicciones afectadas y permiten una reconstrucción válida. |
| Presión de ticks | Desde 40 MSPT reduce la admisión; desde 50 la pausa. Recupera un permiso cada tres muestras saludables. |

La medición combina la región global con una muestra rotativa de regiones de jugadores. No mide todas las regiones simultáneamente. Una CPU o scheduler bajo presión también reduce el trabajo; una señal de monitor obsoleta pausa nuevas generaciones.

Las tareas ya aceptadas esperan capacidad de forma cancelable en sus workers, sin bloquear ticks regionales ni hacer un bucle ocupado. Las lecturas válidas de datos guardados no necesitan un permiso de generación. La cola sigue siendo acotada, y una cola llena puede devolver una respuesta de reintento al cliente.

## Verificación y límites de esta entrega

Para v0.2.8 pasaron **nueve suites standalone**, incluidas **111 aserciones con SQLite real**. Además se ejecutó un servidor **Folia 26.3 en dos JVM consecutivas**, con el mismo mundo desechable y la misma base:

- La primera ejecución guardó cinco secciones: un leaf sintético, detalles gruesos 7 y 8, un leaf mixto y uno totalmente real.
- La segunda obtuvo cuatro aciertos en `turbo_lods` y uno en `lods`, con bytes, balizas y timestamps idénticos, sin nuevo muestreo ni escrituras para esas solicitudes sin cambios.
- La invalidación del mixto forzó su reconstrucción persistente y conservó el dato real histórico.
- Las peticiones sintéticas no crearon chunks jugables. Los chunks reales usados por las pruebas se prepararon expresamente como fixtures.

Se conservaron los cambios de v0.2.7 de prioridad nativa Linux, tratamiento de estados protegidos/antiguos y manejo de límites/unidades del worldborder.

**No se ejecutó un cliente gráfico DH 3.4 para esta entrega ni se midió la velocidad de producción.** Los resultados previos de CI, cliente y Canvas son históricos; no se atribuyen automáticamente a v0.2.8. Las pruebas actuales demuestran persistencia y reutilización tras reinicio, no un multiplicador garantizado de velocidad. Consulta el [README](../README.md), las [pruebas SQLite](../src/standaloneTest/java/oscuma/dhturbo/TurboSqlitePersistenceTest.java) y la [prueba de dos procesos](../src/smokeTest/java/oscuma/dhturbo/smoke/TurboSqliteSmoke.java).

Los entornos con `NoiseBasedChunkGenerator` compatible pueden usar la predicción, incluidos mundos de datapacks. Los generadores Bukkit personalizados quedan fuera de su alcance. Las aproximaciones visuales no certifican que todos los plugins de generación o forks produzcan después exactamente el mismo terreno.

## Volver a la versión anterior

Detén el servidor, restaura el JAR previo y arranca conservando las claves y la carpeta de DHSupport. La tabla original `lods` sigue presente y las versiones anteriores pueden utilizar sus filas; esas versiones no aprovecharán la tabla adicional `turbo_lods`. Conserva el respaldo completo realizado antes de actualizar. No necesitas borrar `data.sqlite` para volver atrás.
