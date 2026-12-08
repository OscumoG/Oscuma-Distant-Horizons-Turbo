# Validación de la corrección v0.2.10

Esta validación se centra en los dos fallos descritos en [el diagnóstico](diagnostico-0.2.10.md): la repetición de padres gruesos que deberían dividirse y el agotamiento del presupuesto de huella con grandes conjuntos de estructuras. No se realizó un nuevo benchmark de velocidad ni se modificó el mundo de producción.

## Artefacto y pruebas finales

JAR v0.2.10: **SHA256 `aae17f621018ba021c3804de88da23e8d7b878c4ae7a05cee34a02b66283a79d`**, **841273 bytes**. La compilación usa Java 25.0.5.1+2 y el runtime real Folia `26.3-30-4e39ccd`. Los fixtures se ejecutan en servidores nuevos o copias cerradas, ligados únicamente a loopback, con `-XX:ActiveProcessorCount=4` y heap `-Xms512M -Xmx2G`.

Las **17 suites standalone** pasan contra ese artefacto, incluyendo:

- **1600 casos de clasificación gruesa** en posiciones de detalle 7 y 8. `GENERATED`, `OUTDATED` y estados desconocidos producen `SplitRequired`; `NOT_GENERATED` y `PARTIAL` conservan su ruta predictiva. Los splits repetidos no entran en la caché de negativas protegidas, y las hojas de detalle 6 mantienen sus protecciones.
- **57 aserciones de huella**: vectores de framing contrastados con los JAR exactos v0.2.8/v0.2.9, cambios de recursos y overrides, más de 128 MiB procesados en streaming, presupuesto independiente de NBT retenida, límite por recurso, interrupción y vencimiento de plazo.
- **611 aserciones SQLite reales**: alias, precedencia de datos reales, persistencia mixta/gruesa, reapertura, invalidaciones, carreras, rollback, lotes y cierre.
- Codec oficial **DH 3.4.0/protocolo 17**, sin modificar. Comprueba que el tipo 3 se decodifica como `SectionRequiresSplittingException` y el tipo 2 como `RequestRejectedException`, además del resto de mensajes y las 4096 columnas de los LODs de prueba.
- Las regresiones existentes de biomas, encoder, colas, prioridad, admisión y planner.

La rama del cliente oficial que divide en cuatro hijos se revisó en su código. No se fabricaron chunks MCA antiguos para forzar `OUTDATED`, ni se ejecutó un cliente gráfico; la comprobación de ese caso combina la política de producción, la excepción transportada y la rama del cliente documentada en el diagnóstico.

## Reproducción con estructuras reales

Se encontró localmente el archivo de referencia **Dungeons and Taverns v6.1.0**, SHA256 `eeaff932d07f32c957df0ee5e5ac6378c9361ce32366858872590abe22b90785`. No se dispone de una copia completa de la pila de datapacks de producción. Los ZIP `OscumaCraft-Recursos` revisados contienen assets de cliente, no datos de generación; el archivo de servidor adjuntado anteriormente contiene logs.

El script [make-fingerprint-fixture.py](../scripts/make-fingerprint-fixture.py) copia **las 5420 estructuras NBT**, byte a byte, a un namespace aislado. Omite funciones, tags y definiciones de worldgen del pack para evitar activar sus estructuras o introducir incompatibilidades ajenas a la huella. El `pack.mcmeta` usa el formato del runtime, **121.0**. Así se prueba el volumen real de NBT sin modificar el generador vanilla del fixture.

El inventario verifica los tamaños descomprimiendo con un buffer acotado:

| Dato del fixture | Valor |
|---|---:|
| Plantillas originales | 5420 |
| Bytes NBT descomprimidos | 410090727, aproximadamente 391,1 MiB |
| Bytes de archivos NBT gzip | 34005624 |
| Mayor plantilla individual descomprimida | 4240801 bytes |
| Funciones o definiciones de generación activas añadidas | 0 |
| SHA256 del ZIP usado | `32459663134547780e2ca8f10e516a3542a8baf579481b05421b615d55ac40fd` |

Con el JAR entregado **v0.2.9**, SHA256 `73de585476e12e904785ceb4fa366c2ea84d6eba1a22e0762ed154b354710969`, el fixture reproduce exactamente:

```text
Turbo SQLite predictions unavailable for oscuma-turbo-smoke:
Generation fingerprint size budget exhausted; real terrain is still saved
```

La huella falla a los 3127,93 ms. Una petición de LOD todavía devuelve la predicción temporal, pero registra **cero guardados SQLite**. Antes de fallar, el repositorio de plantillas del mundo crece de **7 a 1579 entradas**, porque el cálculo antiguo llamaba a la carga que también llena esa caché. Es una reproducción funcional del aviso, no una inferencia basada solamente en el tamaño del ZIP. [Resultado original](evidence-0.2.10/baseline-v029-fingerprint.json).

## Huella completa, memoria y reinicio

La corrección separa el contenido recorrido de la memoria retenida: hasta **2 GiB de bytes procesados**, **128 MiB de NBT extra retenida**, límite de **128 MiB por plantilla**, máximo de **32768 IDs** y un plazo absoluto de **120 segundos**, cancelable por interrupción. El plazo es un techo de cálculo; no reserva RAM ni obliga a esperar dos minutos. La comprobación se hace una vez por contexto/reinicio, fuera de los ticks.

Las plantillas que todavía no estaban en el repositorio se leen mediante `tryLoad`, que utiliza las fuentes del mundo sin insertarlas en la caché global. Las entradas ya cacheadas y los overrides siguen respetándose; la huella sigue incluyendo los recursos y su precedencia.

El smoke del artefacto final procesa el fixture completo y exige que el tamaño del repositorio **no aumente**. Después solicita una sola sección de detalle 6 y comprueba su commit. Se apaga el servidor limpiamente, arranca otra JVM con el mismo mundo y comprueba:

- La misma huella completa.
- Un hit SQLite, **cero escrituras nuevas y cero muestreos de terreno**.
- Bytes, beacons y timestamp idénticos al LOD anterior al apagado.
- Ningún chunk jugable ni archivo de región creado en la zona predicha.

Ambas fases pasaron con el JAR final:

| Fase | Plantillas del fixture | Entradas en caché antes → después | Escrituras / hits SQLite | Cálculo de huella |
|---|---:|---:|---:|---:|
| Escritura inicial | 5420 | 7 → 7 | 1 / 0 | 18,66 s |
| Segunda JVM, recuperación | 5420 | 0 → 0 | 0 / 1 | 18,16 s |

Los tiempos y el heap muestreado de cada fase se conservan en [el resultado final](evidence-0.2.10/final-v0210-fingerprint.json). El muestreo de heap es orientativo: no mide RSS ni todas las asignaciones transitorias. La comprobación de memoria relevante para la regresión es que recorrer miles de plantillas no las añade al repositorio del mundo. Estos tiempos de cálculo de identidad no son una medida de generación de LODs por segundo.

## Conservación de la caché de v0.2.9

Se tomó una copia cerrada del mundo y `data.sqlite` que había producido el JAR exacto v0.2.9, con **129 predicciones existentes**. Se solicitó una única sección con v0.2.10, usando su alias de compatibilidad con esa versión.

La prueba final pasó con **un hit, cero escrituras y cero muestreos**: bytes, beacons y timestamp coinciden con la fila anterior, y `compatibleV029()` coincide con su huella almacenada. Tras apagar se compararon **todas las columnas de las 129 filas**, incluidos blobs, máscaras, huellas y timestamps: **quedaron idénticas**. Se conserva una copia de la DB anterior al test.

La compatibilidad identifica el JAR v0.2.9 concreto; no omite la huella ni acepta cualquier fila que comparta UUID. Los dos alias v0.2.8 existentes siguen cubiertos por los vectores y las pruebas SQLite. [Resumen de validación y upgrade](evidence-0.2.10/validation.json).

## Reproducción de los gates

Se necesitan el ZIP de referencia con el SHA indicado, Java 25, el runtime Folia utilizado, los dos JAR del plugin y el probe generado por `buildSmokePlugin` o por el classpath offline del repositorio. Los NBT del pack no se incluyen en la distribución del plugin ni en el repositorio de código.

```bash
python3 scripts/make-fingerprint-fixture.py \
  --source "$DHT_DNT_ZIP" \
  --runtime-jar "$DHT_RUNTIME/versions/26.3/folia-26.3.jar" \
  --output "$DHT_FIXTURE"

python3 scripts/test-offline.py \
  --artifact "$DHT_FINAL" --jdk "$DHT_JDK" --dh-client-jar "$DHT_CLIENT"

env JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=4" PATH="$DHT_JDK/bin:$PATH" \
python3 scripts/run-folia-smoke.py \
  --server "$DHT_RUNTIME/folia.jar" --server-runtime "$DHT_RUNTIME" \
  --server-cache "$DHT_RUNTIME/cache" --plugin "$DHT_FINAL" --probe "$DHT_PROBE" \
  --config "$DHT_CONFIG" --work "$DHT_NEW_TEST_DIRECTORY" \
  --fingerprint persistence --datapack "$DHT_FIXTURE" --port 25588
```

`--fingerprint persistence` realiza escritura y lectura en dos JVM automáticamente. Para reproducir la avería anterior se usa el JAR v0.2.9, otro directorio nuevo y `--fingerprint baseline`; el éxito de ese test significa que encontró el fallo antiguo esperado. El runner aplica persistencia habilitada, generación jugable deshabilitada y liga el servidor a loopback. El probe también exige el nombre de mundo desechable antes de actuar.

La lectura puntual de upgrade usa `scripts/run-existing-smoke.py --phase upgrade-read` sobre una copia ya preparada del fixture vanilla v0.2.9, con su prueba de bytes extraída de SQLite. Es una prueba interna del repositorio; no debe ejecutarse sobre la instalación del usuario.

Los JSON de [evidence-0.2.10](evidence-0.2.10/) conservan hashes y resultados. Los contadores y el HUD de producción requieren una comprobación posterior con el mismo intervalo y configuración del cliente; estos gates no permiten prometer una cifra de chunks/s.
