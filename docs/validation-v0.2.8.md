# Validación de v0.2.8

Registro de las comprobaciones locales ejecutadas para esta versión. Los smokes usan servidores Folia desechables en loopback y llaman al servicio real de LODs mediante el plugin de pruebas; no representan una conexión de un cliente DH.

## Artefactos y compilación

| Artefacto | SHA-256 |
|---|---|
| JAR final `Oscuma-Distant-Horizons-Turbo-v0.2.8.jar` | `610ff60dd6a7759993cef4debdfc70dff66c175f17b44f3d9d3cd914a79a11e5` |
| Candidato anterior usado en las nueve suites y el smoke SQLite | `251237fbfa47ca13ec52b60a5279387a8ab3865f552a1627b7207a652c4e4b22` |
| JAR exacto de referencia `Oscuma-Distant-Horizons-Turbo-v0.2.7.jar` | `58e85fce27210e7af63438d9a9d823f86ad97c9bc7be48f94438b6ec90123c20` |
| Runtime Folia `versions/26.3/folia-26.3.jar` | `d8a6432bf9e1ffcd3c7b58ce9118d39f80a13edbfad55e178c2e53b9be3b0fac` |

El JAR final mide **757.755 bytes**. Se compilaron las **107 fuentes Java y 190 clases del proyecto** con Temurin **25.0.5.1+2**, contra las bibliotecas reales de **Folia 26.3-30-4e39ccd / Minecraft 26.3**. El procedimiento está en `scripts/build-offline.py`; no usa stubs del servidor ni clases antiguas del plugin como sustituto de la compilación. Del JAR de referencia se recuperan únicamente dependencias externas ya reubicadas. Hubo tres advertencias de deprecación preexistentes.

La fuente de partida fue v0.2.6, commit `9eda6b0`; los cambios de v0.2.7 se reconstruyeron consultando el JAR exacto identificado arriba, incluyendo prioridad de workers y manejo del borde del mundo. Esto identifica la referencia usada, sin afirmar identidad binaria entre versiones.

La comparación por entrada ZIP entre el candidato anterior y el JAR final encontró **una única diferencia: `config.yml`**. Todas las clases y demás entradas son idénticas. Por ello se distingue a continuación qué artefacto se ejecutó en cada comprobación.

## Pruebas ejecutadas

### Nueve suites standalone

`scripts/test-offline.py` compiló y ejecutó estas nueve suites contra el candidato `251237…`, con Java 25, `-Xverify:all` y assertions activadas. **Las nueve pasaron**:

1. `AsyncBatchTest`
2. `HybridLodBuilderTest`
3. `LegacyLodBoundsTest`
4. `RemoteWorldBorderTest`
5. `SectionWorkQueueTest`
6. `TurboChunkPolicyTest`
7. `TurboDiskCacheTest`
8. `TurboLoadGateTest`
9. `TurboSqlitePersistenceTest`

La suite SQLite completó **111 assertions** con **SQLite JDBC 3.49.1.0 real**. Incluye reinicio, predicciones y datos mixtos/coarse, identidad de generación, invalidación selectiva, concurrencia con escrituras en curso, precedencia de filas históricas, rollback, errores de base de datos y drenaje al cerrar. `TurboDiskCacheTest` conserva cobertura de la implementación antigua; la persistencia activa de v0.2.8 usa SQLite.

### SQLite: dos procesos de servidor

`TurboSqliteSmoke`, con `oscuma.turbo.sqlite_phase=write` y después `read`, pasó en **dos JVM distintas** usando el mismo mundo y `data.sqlite`, sobre el candidato `251237…`. Ambas terminaron limpiamente con código 0.

| Comprobación | Resultado observado |
|---|---|
| Escritura inicial | Cinco LODs guardados: hoja sintética, coarse 7, coarse 8, hoja mixta y hoja completamente real. |
| Reinicio | Bytes, timestamps y beacons iguales; cuatro lecturas desde `turbo_lods` y una desde `lods`; cero escrituras y cero muestreo durante esas cinco lecturas. |
| Invalidación posterior | La sección mixta se reconstruyó y guardó; los datos reales históricos se conservaron. |
| Terreno sintético | Todos los chunks bajo los tres fixtures puramente sintéticos permanecieron `NOT_GENERATED`. |
| Base tras cierre | `PRAGMA integrity_check = ok`; una fila en `lods` y cuatro en `turbo_lods`. |

Los chunks reales de los fixtures mixto y completamente real se generaron deliberadamente durante la preparación del test. No se atribuye esa preparación al servicio de predicción. El guard de carga estuvo desactivado para aislar la persistencia de la contención del entorno de pruebas; sus transiciones se comprobaron en `TurboLoadGateTest`.

### Caché SQLite: cuatro procesos sobre el JAR final

`scripts/run-folia-smoke.py --cache`, con `TurboCacheSmoke`, ejecutó las cuatro fases sobre el JAR final `610ff6…`. **Todas pasaron**, con cuatro apagados limpios y código final 0:

| Fase | Resultado observado |
|---|---|
| `write` | Una escritura SQLite completada para la sección sintética. |
| `read` | Bytes iguales tras reinicio y lectura SQLite sin muestreo. `touchLod` y el cambio de settings exigieron reconstruir y guardar. |
| `pack-write` | El resource manager confirmó el datapack activo; la nueva identidad produjo un miss y escritura. |
| `pack-change` | Cambiar el contenido manteniendo el mismo pack ID, `file/oscuma-cache-identity`, produjo un nuevo miss y escritura. |

Después del último cierre: `PRAGMA integrity_check = ok`, **cero filas en `lods`**, **una fila en `turbo_lods`**, `data.sqlite` de **45.056 bytes**, **cero archivos `.tdc`** y **ningún archivo de región en las coordenadas sintéticas**. El runner conserva las comprobaciones de ausencia de regiones después del apagado. `--server-runtime` permite repetirlo copiando únicamente `libraries` y `versions` de un runtime de pruebas; `--server-cache` reutiliza los archivos de Paperclip.

## Compilado, pero no ejecutado en esta validación

Todas las fuentes de `src/smokeTest/java` se compilaron contra el JAR final. La nueva assertion del smoke general que exige guardar una sección completamente real en `lods` y compara sus bytes se compiló, pero ese smoke general no se volvió a ejecutar. El comportamiento equivalente sí se verificó mediante `TurboSqliteSmoke`, como se describe arriba. Tampoco se repitieron aquí los modos generales de dimensiones, estructuras, presión o benchmark.

## Límites de la evidencia

- **No se ejecutó `DhProtocolInteropTest` con un cliente oficial de DH**: el artefacto necesario no estaba disponible. No se verificaron renderizado, merging ni comportamiento de reintento en un cliente conectado.
- **No se ejecutó un benchmark sobre Canvas de producción**, ni se midió una mejora porcentual de rendimiento en OscumaCraft. Los resultados de Folia prueban los comportamientos indicados, no equivalencia de rendimiento entre entornos.
- No se atribuye a esta validación un resultado de CI remoto ni un despliegue de producción. Los logs y recibos locales se conservaron como evidencia de la sesión; no forman parte del repositorio.
