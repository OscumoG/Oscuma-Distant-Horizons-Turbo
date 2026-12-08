# Rendimiento y validación de v0.2.9

La mejora más grande de esta entrega aparece cuando hay suficientes solicitudes pendientes para solapar las esperas: en la prueba controlada de **128 secciones con una ventana de 64**, v0.2.9 completó la generación y persistencia inicial **1,86 veces más rápido**, y recuperó las mismas secciones de SQLite caliente **15,00 veces más rápido** que el JAR entregado de v0.2.8. Con una ventana de sólo cuatro solicitudes, la mejora inicial observada fue **8,6 %** y la recuperación SQLite permaneció prácticamente igual.

Son resultados de **una pasada por versión y configuración**, con una semilla y un entorno concretos. No son una promesa de rendimiento en producción ni una medición de los «chunks/s» de la interfaz de Distant Horizons. Los datos crudos se conservan en [evidence-0.2.9](evidence-0.2.9/).

## Artefactos y entorno

| Elemento | Identidad |
|---|---|
| v0.2.8 de referencia | SHA256 `610ff60dd6a7759993cef4debdfc70dff66c175f17b44f3d9d3cd914a79a11e5` |
| **v0.2.9 entregada** | **SHA256 `73de585476e12e904785ceb4fa366c2ea84d6eba1a22e0762ed154b354710969`**, 838856 bytes |
| Servidor | Folia `26.3-30-4e39ccd`, Minecraft 26.3 |
| Launcher Folia (`server_sha256` en los JSON) | SHA256 `a49e498c4973edbd1aaac2ca72da72e06ad8d423842f6a9595fab60e33f07cab` |
| Folia parcheado | SHA256 `d8a6432bf9e1ffcd3c7b58ce9118d39f80a13edbfad55e178c2e53b9be3b0fac` |
| JVM | JDK 25.0.5.1+2, `-Xms1G -Xmx3G`, `-XX:ActiveProcessorCount=4` |
| Mundo | Overworld vanilla, semilla `9172317`, sin jugadores, datapacks adicionales ni plugins de generación |
| Codec oficial de interoperabilidad | DH 3.4.0, protocolo 17; JAR SHA256 `7da6d9e7c1847bac113d9cf3fb94abbc1957fee03f8b26b74a50f6667be64462` |

`ActiveProcessorCount=4` anuncia cuatro procesadores a la JVM; no fija afinidad ni reserva cuatro núcleos físicos del host compartido. Las ejecuciones de rendimiento fueron secuenciales y no coincidieron con otras pruebas intensivas del equipo.

En todos los casos Turbo: persistencia habilitada, vegetación `approximate`, estructuras deshabilitadas, generación de chunks nuevos deshabilitada y **borde vanilla vivo habilitado**. El limitador adaptativo de carga se deshabilitó sólo en estos fixtures para comparar el código con la misma admisión. El perfil entregado mantiene su protección de carga. No se usó el atajo opcional de borde fijo para obtener estas cifras.

## Qué se mide

Cada solicitud pide una sección de **detalle 6**: 64 × 64 bloques, 4096 columnas y una huella de 16 chunks. Eso no significa que se hayan generado 16 chunks jugables. Los fixtures Turbo verifican que no aparecen archivos de región en la zona predicha.

Las solicitudes entran por `DhSupport.getLod`, la ruta del servidor utilizada para obtener LODs. Se mide hasta completar la respuesta del servidor; en generación incluye la confirmación de persistencia SQLite. No incluye transporte de red, descompresión y procesamiento en el cliente, ni renderizado. Se envían lotes completos de cuatro o 64 solicitudes y se espera a que termine cada lote antes de enviar el siguiente.

Las tres fases son:

1. **Inicial (`cold`)**: 128 secciones ausentes tanto en memoria como en SQLite. Son las posiciones de sección `(4096 + 16 × i, 4096)`, con `i` de 0 a 127.
2. **RAM (`repeat`)**: repetición inmediata de esas posiciones, comprobando bytes, beacons y timestamps.
3. **SQLite (`sqlite`)**: se recrean los contextos Turbo para vaciar su caché de memoria y se vuelven a pedir esas posiciones. Se exigen 128 hits persistentes, cero escrituras nuevas y los mismos bytes y timestamps. La conexión y la caché del sistema operativo están calientes: **no es una prueba de lectura física en frío del disco**.

El arranque del servidor, el cálculo inicial de la huella del mundo y una solicitud de calentamiento en `(4096, 4224)` quedan fuera del cronómetro. Antes de la fase SQLite también se calcula la identidad fuera del intervalo. Una solicitud de calentamiento permite cierta inicialización/JIT, pero no garantiza un estado JIT completamente estable. Estas cifras no representan el tiempo desde arrancar el servidor hasta recibir el primer LOD.

`cpu_ms` es tiempo de CPU del proceso, agregado entre sus hilos. `p50_ms` y `p95_ms` son latencias de solicitudes individuales desde su envío, incluyendo la espera dentro del lote. Las sumas por fase del diagnóstico también se agregan entre solicitudes concurrentes; **no se deben sumar para obtener tiempo de pared**.

## Comparación A: 128 secciones, ventana de cuatro

Misma configuración efectiva en ambas versiones: máximo de 16 workers, admisión inicial de cuatro, `turbo_pending: 32`. La carga de prueba mantiene sólo cuatro solicitudes pendientes.

| Fase | v0.2.8: tiempo total | v0.2.9: tiempo total | v0.2.8: secciones/s | v0.2.9: secciones/s | CPU v0.2.8 → v0.2.9 |
|---|---:|---:|---:|---:|---:|
| Inicial y persistencia | 3613,43 ms | 3327,75 ms | 35,423 | 38,464 | 11460 → 9240 ms |
| Repetición RAM | 8,96 ms | 3,25 ms | 14282,061 | 39393,415 | 30 → 10 ms |
| Recuperación SQLite caliente | 1590,77 ms | 1600,23 ms | 80,464 | 79,989 | 300 → 370 ms |

La generación inicial mejora **8,6 % en rendimiento** y consume **19,4 % menos CPU** en esta pasada. Su p95 baja de 153,50 a 139,87 ms. SQLite no mejora con esta ventana: p50 ronda 50 ms en ambas versiones porque la consulta del borde vanilla se agenda en el hilo propietario. Sólo cuatro solicitudes a la vez dejan poco espacio para amortizar esa espera.

Los intervalos RAM son demasiado cortos para presentar su cociente como una aceleración estable. Las diferencias pequeñas de CPU o milisegundos en estas fases también tienen baja resolución.

Evidencia: [v0.2.8, 128×4](evidence-0.2.9/baseline-v028-128x4.json), [v0.2.9 final, 128×4](evidence-0.2.9/final-v029-128x4.json). La configuración efectiva tiene SHA256 `c834dee640e5cd2d195c7b2b4140c33765d9b554b0abadc279790d644e5def4e` en ambas. El JAR del probe incorporó posteriormente diagnósticos de otra prueba; las dos clases `TurboBenchmarkSmoke` son byte a byte idénticas entre estas ejecuciones.

## Comparación B: 128 secciones, ventana de 64

Ésta es otra configuración, comparada **contra sí misma en ambas versiones**: cuatro workers, admisión inicial de cuatro y `turbo_pending: 128`. El probe mantiene 64 solicitudes pendientes por lote. Así se observa el efecto de liberar workers durante las esperas de borde, consultas y persistencia, sin aumentar el número de workers entre versiones.

| Fase | v0.2.8: tiempo total | v0.2.9: tiempo total | v0.2.8: secciones/s | v0.2.9: secciones/s | CPU v0.2.8 → v0.2.9 |
|---|---:|---:|---:|---:|---:|
| Inicial y persistencia | 3269,75 ms | 1761,69 ms | 39,147 | 72,657 | 12890 → 9610 ms |
| Repetición RAM | 4,85 ms | 3,04 ms | 26371,710 | 42072,989 | 20 → 10 ms |
| Recuperación SQLite caliente | 1583,66 ms | 105,58 ms | 80,825 | 1212,367 | 670 → 240 ms |

La generación inicial es **1,86×** más rápida en rendimiento (**+85,6 %**, tiempo total **−46,1 %**) y usa **25,4 % menos CPU**. Su p95 baja de 1618,88 a 994,43 ms. La recuperación persistente es **15,00×** más rápida, con p95 de **783,25 → 60,54 ms** y p50 de **405,68 → 44,41 ms**. En ambas versiones se comprobaron los 128 hits, bytes y timestamps idénticos y ausencia de regeneración.

El diagnóstico final muestra que las 128 consultas de predicción se agruparon en 17 lecturas SQL durante la recuperación, además de cinco consultas agrupadas para las 128 comprobaciones de datos reales. Hubo cero admisiones de generación, cero muestreos, cero codificaciones y cero escrituras en esa fase. El borde vanilla siguió consultándose 128 veces: ahora muchas esperas pueden transcurrir simultáneamente sin retener los cuatro workers de cálculo.

No se obtiene esta ganancia simplemente cambiando el número mostrado por el cliente: la prueba envía solicitudes internas ya admitidas. El tráfico real también depende de la ventana que el cliente mantenga ocupada, su carga de CPU, la red y la actividad del servidor.

Evidencia: [v0.2.8, 128×64](evidence-0.2.9/baseline-v028-128x64-w4.json), [v0.2.9 final, 128×64](evidence-0.2.9/final-v029-128x64-w4.json). Coinciden tanto el probe SHA256 `2a3481eceb256780c9f7a93dfdcac8f2ad08f6f7482d86eb43fb9ed06888f97e` como la configuración efectiva SHA256 `51b3e5b8c9597af3d2288cc8cf7413b35b03e11025b142576d79fa46ee1667e2`.

## Coste de compresión y conservación del contenido

El preset XZ predeterminado cambia de 3 a 1. En las 128 secciones de prueba, los payloads pasan de 841700 a 930744 bytes: **10,6 % más bytes**, a cambio de menor coste de codificación. El formato V1/XZ y el contenido decodificado se conservan. Una conexión limitada por ancho de banda podría obtener menos beneficio; el preset sigue siendo configurable.

Se compararon las 129 secciones persistidas —128 medidas más una de calentamiento— del JAR final contra v0.2.8 **en cada una de las dos ventanas, cuatro y 64**: **528384 columnas iguales por comparación** después de resolver IDs de mapping, biomas, estados de bloque, alturas, luces, pasos de generación y beacons. Ambas obtuvieron el mismo hash semántico `3ad9c7595514d0d31cf1d7088f932f73e1667d1c46e414afc347e12f329d0173`. El comparador excluye UUIDs de mundos independientes, timestamps y los bytes de compresión; el test de recuperación dentro del mismo mundo sí exige bytes y timestamps idénticos.

También pasó una comparación con dos secciones mixtas, con un chunk real cada una, en las posiciones `(4320,4096)` y `(4528,4096)`. Este control detectó y permitió corregir un cambio en el historial de consultas al selector de biomas antes de congelar el generador. Se conservan el orden de consultas y los desempates vanilla. La equivalencia mixta y el smoke de preparación se ejecutaron sobre candidate3; las clases de generación, codificación, planner y controlador de preparación son idénticas en el JAR final. Los últimos cambios afectaron a la identidad persistente y a sus alias de lectura.

Equivalencia con las predicciones de v0.2.8 no significa exactitud de esas predicciones frente a todos los detalles de un chunk generado con features completas.

## Persistencia, reinicio y preparación progresiva

Pasaron las **15 suites standalone**, incluyendo 600 aserciones sobre SQLite real, 1293 casos del planner y 1537180 comparaciones de biomas con el código vanilla. La interoperabilidad usa el codec sin modificar del JAR oficial DH 3.4.0/protocolo 17; comprueba las 4096 columnas de cada fixture, configuración, peticiones, respuestas, mensajes divididos, actualizaciones parciales, beacons y cancelación.

Los gates de persistencia del JAR final fueron:

| Prueba | Resultado |
|---|---|
| Upgrade de la DB original de v0.2.8 | Cuatro predicciones —detalle 6, 7, 8 y una mixta— recuperadas de SQLite, más una fila real por la ruta histórica; cero muestreo y escrituras, bytes y timestamps idénticos |
| Mundo nuevo escrito por v0.2.9 y nuevo proceso JVM | Misma recuperación exacta; las filas sobreviven al apagado y reinicio |
| Invalidación explícita posterior | Se reconstruye la predicción mixta afectada y se retiene el dato real histórico |
| Plantilla fallback vanilla | NBT idéntica a una `StructureTemplate` nueva vacía; huella v3 idéntica antes y después de que aparezca en memoria |
| Preparación progresiva 8 → 7 → 6 | Tres secciones guardadas, recuperables desde SQLite con los mismos bytes y timestamps y sin chunks jugables sintéticos |
| Pausa, prioridad y parada de preparación | Pausado no admite solicitudes nuevas; una petición foreground termina antes del plan extenso; detener drena lo aceptado y no admite trabajo nuevo; reanudar no reinicia el plan manual detenido |

El upgrade se probó con la DB anterior a cualquier migración, cuya identidad era `f1ca6cec32db46df8765be5f8a9324f7f11c737e270007c141cf98f9d2195ba1`. La huella antigua dependía de una plantilla fallback vacía creada sólo en memoria durante worldgen. La corrección excluye del hash actual únicamente extras sin fuente cuya NBT sea exactamente la de una plantilla vacía; mantiene los recursos y los overrides reales. Los alias de compatibilidad reproducen exactamente el algoritmo anterior para el JAR v0.2.8 identificado arriba, con y sin el fallback concreto observado. No se ignora la huella ni se acepta cualquier caché por UUID.

El fallback observado fue `minecraft:ancient_city/walls/intact_horizontal_wall_stairs_5`, con NBT `{DataVersion:5023,blocks:[],entities:[],palette:[],size:[0,0,0]}`. La huella v3 del fixture nuevo permaneció `0b432fdf4e0ee0e3f1310474ea8b03be800df2ecbb1b07376d04bf3904030d32` antes y después de crearlo. [Resumen verificable de validación](evidence-0.2.9/validation.json).

## Qué se comprobó del protocolo y del DH original

El plan anunciado para Turbo es `SURFACE_ONLY`, ordinal 1 del protocolo 17. El lector oficial convierte los datos V1 a paso `SURFACE`; anunciar un plan que exigiese una segunda fase de chunks completos podría provocar refinamientos repetidos del detalle 6. Se comprobaron las ramas de solicitudes y respuestas del cliente oficial. La preparación gruesa queda acotada a detalles 8, 7 y 6; no se sustituye una petición de hijo por un padre no solicitado. Véase [la auditoría de protocolo](../testbed/PROTOCOL-3.4.md).

Como referencia separada se ejecutó la ruta **legacy de DHS en el servidor** con Turbo desactivado y generación real habilitada: 32 secciones, ventana de cuatro, 36312,18 ms, 0,881 secciones/s y 68530 ms de CPU. Esa ruta crea chunks y features reales, y produjo archivos de región; Turbo calcula LODs aproximados sin crear esos chunks. Por ello no se usa su cociente como una aceleración de calidad equivalente, y **no es un benchmark del generador del cliente oficial DH**.

El HUD del cliente usa su propio tiempo por solicitud y la huella de chunks solicitada. No se pueden comparar directamente las secciones/s de este documento con los 9 o 91 chunks/s observados en el cliente. Tampoco se ejecutó un cliente gráfico, ni se midieron FPS, latencia de red, vuelo de jugadores o el mundo de producción con sus datapacks. El MSPT muestreado es el del scheduler global de este servidor vacío; no demuestra ausencia de impacto en regiones con jugadores.

## Reproducción

Las herramientas del repositorio están en [scripts](../scripts/); las pruebas de servidor en [src/smokeTest](../src/smokeTest/). Usar directorios nuevos de prueba, el JAR v0.2.8 con el SHA indicado, el JAR final y el mismo runtime. El runner rechaza reutilizar un directorio de benchmark y escucha sólo en loopback.

La compilación offline usada para el artefacto requiere el runtime y las dependencias locales indicadas:

```bash
python3 scripts/build-offline.py \
  --base-jar "$DHT_V027" --server-dir "$DHT_RUNTIME" \
  --jdk "$DHT_JDK" --annotations-jar "$DHT_ANNOTATIONS" \
  --version v0.2.9 --output "$DHT_FINAL"

python3 scripts/test-offline.py \
  --artifact "$DHT_FINAL" --jdk "$DHT_JDK" --dh-client-jar "$DHT_CLIENT"

./gradlew buildSmokePlugin
```

`DHT_V027` identifica el JAR base de dependencias SHA256 `58e85fce27210e7af63438d9a9d823f86ad97c9bc7be48f94438b6ec90123c20`; las anotaciones usadas tienen SHA256 `be7b57089aa37adf54b9723ec20c8b9481bd61d142e2f68f1a225b7da56653e0`. El probe puede compilarse también con el classpath que `build-offline.py` deja en `build/offline/compile-classpath.txt`, relocalizando sus fuentes con el mismo helper; fue el método offline utilizado en esta sesión. Nunca se incluye el probe en el plugin entregado.

Extraer `config.yml` del JAR v0.2.8 para `bench/base.yml`. Para `bench/window64.yml` cambiar únicamente `turbo_workers: 4`, `turbo_initial_workers: 4`, `turbo_pending: 128`, `client_lod_request_concurrency_limit: 64`, `login_data_sync_rc_limit: 128` y hacer explícito `use_vanilla_world_border: true`. El runner aplica los overrides de prueba descritos arriba y guarda el hash de la configuración efectiva.

Ejecutar este comando **por separado** con `DHT_PLUGIN` apuntando al baseline y después al final; usar `DHT_WORK` y puerto distintos. Para la comparación A usar `bench/base.yml` y `--concurrency 4`; para B usar `bench/window64.yml` y `--concurrency 64`:

```bash
env JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=4" PATH="$DHT_JDK/bin:$PATH" \
python3 scripts/run-folia-smoke.py \
  --server "$DHT_RUNTIME/folia.jar" --server-runtime "$DHT_RUNTIME" \
  --server-cache "$DHT_RUNTIME/cache" \
  --plugin "$DHT_PLUGIN" --probe "$DHT_PROBE" \
  --config bench/window64.yml --work "$DHT_WORK" \
  --benchmark turbo --sections 128 --concurrency 64 --port 25581
```

Cada ejecución escribe `benchmark.json`. Para comprobar contenido después del apagado:

```bash
python3 scripts/compare-benchmark-lods.py \
  "$DHT_BASE_WORK/plugins/DHSupport/data.sqlite" \
  "$DHT_FINAL_WORK/plugins/DHSupport/data.sqlite"
```

El smoke de preparación usa el mismo runner con `--prefetch` en lugar de `--benchmark ...`. Para las pruebas de persistencia, sobre una **copia desechable** del fixture loopback, `scripts/run-existing-smoke.py --work ... --jdk ... --phase sqlite-write --fingerprint-fixture` escribe y verifica las plantillas; una segunda ejecución con `--phase sqlite-read` comprueba recuperación y posterior invalidación. Para upgrade se conserva el mundo y la DB producidos por v0.2.8 y se reemplaza sólo el plugin antes de la fase de lectura.
