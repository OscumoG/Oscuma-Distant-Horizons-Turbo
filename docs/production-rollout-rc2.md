# Despliegue controlado de Oscuma DH Turbo 0.2.0-rc.2

Este procedimiento está dirigido al administrador de OscumaCraft. No ejecuta cambios en producción y no sustituye una copia de seguridad. El servidor observado el 5 de diciembre de 2026 es Canvas `26.3-1045-8f1bc5c` con DHSupport 0.15.0. No se ha podido leer la configuración efectiva de DHSupport mediante la interfaz autorizada de OscumaObservatory.

## Identificar exactamente el candidato

- Artefacto: [Oscuma DH Turbo RC.2](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47599061295/artifacts/15966392052).
- SHA-256 del JAR (no del ZIP): `cd5100c4a525623322beb62f2bcaf6535080ca396f3c44ec7d2f81808edff702`.
- Minecraft 26.3, Java 25, cliente oficial DH 3.4.0, protocolo 17.
- El nombre Bukkit sigue siendo `DHSupport`. No instalarlo junto a otra implementación de DHSupport.
- [CI de referencia](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47598501628): cinco pruebas de Folia y cinco de Canvas reconstruido aprobadas. El JAR distribuido tiene los mismos bytes que el de esa ejecución.
- [CI con corrección de los índices de logs](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47599061295): consultar los resultados finales del cliente y del runtime. La reconstrucción de Canvas tiene la revisión correcta pero no acredita la identidad del binario oficial 1045.

## Validación del JAR oficial 1045 sin acceder al mundo existente

La distribución oficial devuelve HTTP 403 desde CI. Cuando el administrador disponga del JAR, copiarlo a un equipo o entorno de pruebas separado. No ejecutar el testbed en el directorio del servidor real. No usar el JAR reconstruido para afirmar que se comprobó el binario oficial.

En un checkout limpio de la rama, con Java 25 y Python 3, descargar de la **misma** ejecución de Actions los artefactos `oscuma-turbo-candidate` y `turbo-smoke-probe`. Descomprimirlos por separado. Establecer rutas absolutas a copias del JAR del servidor, del candidato y de OscumaTurboSmoke.jar. El probe es exclusivamente de prueba, nunca se instala en producción. Los scripts aceptan la EULA para instancias desechables: ejecutarlos solo si se aceptan los términos de Minecraft.

```bash
set -euo pipefail
SERVER_JAR=/ruta/aislada/canvas-1045.jar
PLUGIN_JAR=/ruta/aislada/Oscuma-Distant-Horizons-Turbo-0.2.0-rc.2.jar
PROBE_JAR=/ruta/aislada/OscumaTurboSmoke.jar
WORK="$(mktemp -d)"
sha256sum "$SERVER_JAR" "$PLUGIN_JAR" | tee "$WORK/inputs.sha256"
echo "cd5100c4a525623322beb62f2bcaf6535080ca396f3c44ec7d2f81808edff702  $PLUGIN_JAR" | sha256sum -c -
for mode in terrain replay pressure cache legacy; do
  extra=()
  case "$mode" in
    terrain) extra=(--dimensions);;
    replay) extra=(--vegetation replay --structures --dimensions);;
    pressure) extra=(--pressure);;
    cache) extra=(--cache);;
    legacy) extra=(--legacy);;
  esac
  python3 scripts/run-folia-smoke.py --server "$SERVER_JAR" --plugin "$PLUGIN_JAR" \
    --probe "$PROBE_JAR" --config src/main/resources/config.yml \
    --work "$WORK/$mode" "${extra[@]}"
  for log in "$WORK/$mode"/smoke*console.log; do
    grep -F "26.3-1045-8f1bc5c" "$log" >/dev/null
  done
done
sha256sum -c "$WORK/inputs.sha256"
```

Para el cliente original, usar un checkout desechable, Java 25, Xvfb/Mesa y las dependencias descritas en [el workflow](../.github/workflows/port-build.yml). `testbed/test.sh` recrea su propio directorio de prueba, no apuntarlo a datos reales ni permitir conexiones externas:

```bash
bash testbed/setup.sh
export SERVER_JAR PLUGIN_JAR
export LIVE_PROBE_JAR="$PROBE_JAR"
export TEST_JAVA="$JAVA_HOME/bin/java"
export TURBO_TEST=1 KEEP_RUN=1 CAPTURE_CLIENT=1
export GRAPHICS_PROBE=1 LIBGL_ALWAYS_SOFTWARE=1 SDL_VIDEO_DRIVER=x11
export SDL_VIDEO_FORCE_EGL=1 ALSOFT_DRIVERS=null
xvfb-run -a -s '-screen 0 1280x720x24' bash testbed/test.sh
grep -F "26.3-1045-8f1bc5c" testbed/run/test-turbo/server.out
```

Conservar los hashes, los logs y los JSON del cliente. Una prueba de cliente positiva exige datos persistidos para secciones distantes en las tres dimensiones y el marcador actualizado por push. Probar adicionalmente una instancia de preproducción aislada con los datapacks/plugins y ajustes reales de generación. Un resultado con datapacks de prueba no certifica las dimensiones personalizadas ni cada modelo de generación de OscumaCraft.

## Copia de seguridad y configuración inicial

1. Planificar una ventana de mantenimiento y disponer de una instantánea o copia de seguridad válida del mundo. Detener completamente Minecraft; no usar PlugMan ni sustituir el JAR durante un reload.
2. Copiar **fuera de plugins** el JAR anterior, toda la carpeta `plugins/DHSupport`, incluida la configuración y los datos SQLite con sus posibles archivos WAL/SHM, y cualquier base de datos situada en una ruta personalizada por `database_path`. Conservar la estructura de carpetas. Verificar que la copia es legible y, sobre una copia aislada, ejecutar `PRAGMA quick_check;` si la herramienta SQLite está disponible.
3. Conservar el nombre del servidor, `server_key`, `level_key_prefix`, las claves de mundos, UUID y `database_path`. No borrar datos ni generar una base de datos vacía. Revisar la configuración real antes de editar.
4. Retirar el JAR anterior de la carpeta plugins y colocar únicamente el candidato verificado. No añadir el probe. Fusionar los siguientes ajustes con los existentes, sin claves YAML duplicadas. Utilizar nombres reales de mundos. Empezar con Turbo desactivado en dimensiones no verificadas y habilitar primero el Overworld. Mantener la protección de carga.

```yaml
render_distance: 1024
generate_new_chunks: false
server_lod_request_concurrency_limit: 16
client_lod_request_concurrency_limit: 4
login_data_sync_rc_limit: 4
real_time_updates_enabled: true
real_time_update_radius: 128
check_for_updates: false
turbo_enabled: false
turbo_coarse_lods: true
turbo_workers: 2
turbo_pending: 16
turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50
turbo_vegetation: approximate
turbo_structures: false
turbo_disk_cache: false

worlds:
  world:
    turbo_enabled: true
    generate_new_chunks: false
    render_distance: 1024
  world_nether:
    turbo_enabled: false
    generate_new_chunks: false
    render_distance: 64
  world_the_end:
    turbo_enabled: false
    generate_new_chunks: false
    render_distance: 1024
```

Los nombres son ejemplos, no una configuración recuperada de producción. Revisar también overrides por mundo para que no permitan generar chunks inadvertidamente. La distancia es el límite negociado (1024 chunks de radio), no una promesa de que el cliente vaya a visualizar todo el radio inmediatamente. Conservar la opción de estructuras desactivada; replay y caché persistente son opt-in. El control por MSPT mide una muestra acotada de regiones y no es una garantía de rendimiento en todos los casos.

## Criterios de aceptación y rollback

Arrancar en mantenimiento, comprobar el nombre y versión de DHSupport, ausencia de errores de registro de mundos y acceso a los datos existentes. Con un cliente DH 3.4.0, comprobar primero una región conocida y otra inexplorada, comparando los archivos de región del entorno de pruebas y el comportamiento de actualización. Usar `/dhs status` para verificar cola, carga y pausas. Observar TPS/MSPT regionales, RAM, errores y actividad de disco con varios clientes antes de ampliar los mundos, la concurrencia o la distancia efectiva.

No abrir el servicio al público si hay errores de codec, pérdida de LOD histórico, creación de chunks atribuible a Turbo, pausas persistentes, errores del scheduler o aumento de presión incompatible con los objetivos del servidor. Los límites propuestos son deliberadamente conservadores y se ajustarán con las mediciones del entorno real.

Si falla la puesta en marcha: detener limpiamente el servidor; retirar el candidato y restaurar el JAR anterior y la copia coherente de su directorio de datos y configuración. Una restauración de la base de datos descarta los cambios de LOD posteriores a la copia; no restaurar el mundo salvo que se haya detectado un problema real que lo justifique. No mezclar WAL de distintos backups ni restaurar una base abierta. Verificar el arranque del plugin anterior antes de reabrir.

No se debe confundir **candidato apto para prueba de despliegue**, **compatibilidad verificada con la revisión reconstruida** y **producción validada con el binario y los datapacks reales**. La última exige los resultados del entorno objetivo.
