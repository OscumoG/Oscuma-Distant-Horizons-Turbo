# Servidor objetivo y alcance de la validación

Verificación realizada el **5 de diciembre de 2026**, zona `America/Mexico_City`
(6 de diciembre de 2026 en UTC).

## Identificación del objetivo

El manifiesto privado de OscumaObservatory observado a
`2026-12-06T01:18:02.581Z` informa el servidor
`26.3-1045-8f1bc5c (MC: 26.3)` y DHSupport `0.15.0`.
La consulta fue de lectura: `operations_report(days=1)`.

El prefijo de commit se resuelve en el repositorio oficial de Canvas a
[`8f1bc5c1636ddb048b36061ff4a83759256bd1e2`](https://github.com/CraftCanvasMC/Canvas/commit/8f1bc5c1636ddb048b36061ff4a83759256bd1e2),
con el mensaje `Rewrite packet processing`. El archivo
[`gradle.properties` de ese commit](https://github.com/CraftCanvasMC/Canvas/blob/8f1bc5c1636ddb048b36061ff4a83759256bd1e2/gradle.properties)
declara:

| Campo | Valor |
| --- | --- |
| Proyecto | `io.canvasmc.canvas` |
| API | `26.3` |
| Minecraft | `26.3` |
| Canal | `STABLE` |
| Paper de origen | `d81ca50aeb956bccd912c124638f556b564ea8af` |

Esto identifica la revisión de código de Canvas correspondiente al identificador
observado. No establece el SHA-256 del JAR instalado ni demuestra que su
configuración o los paquetes de datos sean iguales a los del entorno de prueba.

## Obtención del binario exacto

La [documentación oficial de distribución de Canvas](https://docs.canvasmc.io/canvas/developers/rest-api/)
publica la API V2 y devuelve enlaces de descarga de su Jenkins. Se comprobaron
las rutas oficiales siguientes:

| Ruta consultada | Resultado desde el entorno de trabajo |
| --- | --- |
| <https://jenkins.canvasmc.io/job/Canvas/1045/> | HTTP 403, `error code: 1010` de Cloudflare |
| <https://jenkins.canvasmc.io/job/Canvas/1045/api/json> | HTTP 403, `error code: 1010` de Cloudflare |
| <https://canvasmc.io/api/v2/builds/all?project=canvas&channel=26.3> | HTTP 403, `error code: 1010` de Cloudflare |

La lectura autorizada de archivos de OscumaObservatory no expone el JAR raíz del
servidor. No se intentaron rutas fuera de su lista autorizada ni se modificaron
las solicitudes para eludir la protección de Cloudflare.

El código fuente exacto sí está disponible mediante GitHub y se compiló con
éxito como se detalla abajo. Esta reconstrucción permite probar la misma revisión
de Canvas, pero no sustituye una comparación del hash con el binario instalado.
La prueba contra el JAR oficial de Canvas **1045** permanece sin ejecutar
mientras ese artefacto no esté disponible por una vía autorizada.

## Reconstrucción de la revisión de Canvas

Se clonó el repositorio oficial y se seleccionó el commit completo
`8f1bc5c1636ddb048b36061ff4a83759256bd1e2` en modo detached. Su árbol Git es
`fb7bcf554dbb1540699f7c5f5597f4e364108066`; `git status --short` quedó vacío
después del build. El checkout de Paper también coincide con el `paperRef`
declarado arriba. No se modificó código fuente upstream.

El [README de esa revisión](https://github.com/CraftCanvasMC/Canvas/blob/8f1bc5c1636ddb048b36061ff4a83759256bd1e2/README.md)
describe la compilación con Java 25. Se ejecutaron dos invocaciones separadas,
primero para generar y parchear los proyectos y después para crear Paperclip:

```sh
git clone --filter=blob:none --no-checkout https://github.com/CraftCanvasMC/Canvas.git Canvas-target
cd Canvas-target
git checkout --detach 8f1bc5c1636ddb048b36061ff4a83759256bd1e2
git config user.name 'Oscuma Local Build'
git config user.email 'local-build@invalid'
unset BUILD_NUMBER
./gradlew --no-daemon --max-workers=2 --no-parallel applyAllPatches
./gradlew --no-daemon --max-workers=2 --no-parallel createPaperclipJar
```

El entorno usó **Temurin 25.0.5.1+2**, el wrapper **Gradle 9.8.0** y
**Weaver 2.5.2** fijados por el proyecto. En la ejecución local se desactivó la
caché de configuración y se usaron un directorio Gradle aislado y un init script
externo para limitar heap a 2 GiB en Gradle, decompilación y compilación; los JVM
se limitaron a dos procesadores. El proxy permitido se tomó del entorno de cada
ejecución. Estos ajustes de recursos no editaron el repositorio de Canvas.

Ambas etapas finalizaron con `BUILD SUCCESSFUL`. La última ejecución de patches
tardó 3 min 28 s y la compilación y empaquetado tardaron 2 min 42 s; las descargas
y preparación previas no están incluidas en esos tiempos.

| Artefacto reconstruido | Tamaño en bytes | SHA-256 |
| --- | ---: | --- |
| `canvas-paperclip-26.3.local-SNAPSHOT.jar` | 56.529.315 | `785000ff6a100dc330dbcc36996d619d48d19c97871b360777af33ddd825f77f` |
| `canvas-server-26.3.local-SNAPSHOT.jar` | 32.090.293 | `23bc496d63ce1ed13ff24b6035f78dc5c9230210788ee54c168236fabb8b8a05` |

El manifiesto del servidor contiene `Implementation-Version: 26.3-DEV-8f1bc5c`,
`Specification-Version: 26.3.local-SNAPSHOT`, `Git-Commit: 8f1bc5c` y
`Build-Number` vacío. No se asignó el número de build **1045** a esta
reconstrucción. Sin el artefacto oficial no se puede verificar igualdad de bytes,
metadatos de build ni todas las dependencias con el JAR instalado.

## Pruebas ejecutadas en la reconstrucción de Canvas

Se ejecutó el Paperclip anterior en servidores desechables ligados a loopback,
con Java 25, heap máximo de 3 GiB y cuatro procesadores visibles al JVM. El
servidor inició como `26.3-DEV-8f1bc5c (MC: 26.3)`, con el scheduler `AFFINITY`
predeterminado de Canvas. El SHA-256 del JAR parcheado que realmente se ejecutó
coincidió con `canvas-server-26.3.local-SNAPSHOT.jar` de la tabla anterior.

Los archivos de entrada se copiaron antes de iniciar para mantener el mismo
candidato durante las cuatro instancias de JVM:

| Entrada | SHA-256 |
| --- | --- |
| Plugin `0.2.0-rc.1` | `4d54d343a063ddae5ecaea3aac3e18ec48463c69e4f6e1143fd337cdc898d128` |
| Probe `OscumaTurboSmoke.jar` | `ad842065cc3b553253d74df4c91ab1c4cbf1eaa5f24829e108c2ac306e6044f9` |
| Configuración base antes de seleccionar cada modo | `68cc5b919092fa9d22b011defa1013bd05a9b11e782a1710794d0e779c62a3be` |

Se usó `scripts/run-folia-smoke.py`, cuyo argumento `--server` permite usar el
JAR de Canvas. Los tres modos finalizaron satisfactoriamente y todos los
procesos de servidor terminaron con código **0**:

| Modo | Resultado observado |
| --- | --- |
| `--vegetation replay --structures --dimensions` | Diez secciones con replay, cero fallback, 9.891 columnas de árboles y 3.430 de plantas; aldea y ruina cálida repetibles, cero fallos de estructuras. Cuatro secciones del Nether y tres del End; las comprobaciones de bastión, fortaleza y ciudad del End pasaron. Se observaron 7.466 columnas con cavernas, 1.359 runs de lava, 4.096 columnas flotantes y 8.192 columnas de vacío. Skylight correcto para cada dimensión; dos sustituciones por chunks reales y ensamblado determinista. |
| `--pressure` | MSPT medido de **58,29 ms**; pausa, acierto de caché durante la pausa, rechazo de solicitud fría y recuperación verificados con el scheduler de Canvas. |
| `--cache` | Primera JVM: una entrada persistida de 13.397 bytes. Segunda JVM: acierto en disco, bytes idénticos, ausencia de nuevo muestreo, invalidación y diferenciación por configuración verificadas. |

Los probes verificaron ausencia de generación y de persistencia de los LOD
sintéticos en SQLite antes de la generación real deliberada. El script también
comprobó la ausencia de las regiones reservadas como inexploradas después del
apagado; el modo de caché emitió `SMOKE_CACHE_TWO_PROCESSES_PASS`.

Estas pruebas corresponden al candidato y los hashes indicados, con la semilla
de prueba `9172317` y configuración controlada. Acreditan compatibilidad con
una reconstrucción de la revisión de Canvas observada, sin desplegar cambios
en OscumaCraft ni replicar todos sus plugins, configuraciones o paquetes de
datos.

## Runtime Folia que sí se ha ejecutado

El runtime disponible y verificado es **Folia 26.3, build 30**, revisión
`4e39ccd`, obtenido del [servicio oficial de PaperMC](https://fill.papermc.io/v3/projects/folia/versions/26.3/builds).

| Artefacto | SHA-256 |
| --- | --- |
| Distribución `folia-26.3-30.jar` | `a49e498c4973edbd1aaac2ca72da72e06ad8d423842f6a9595fab60e33f07cab` |
| Servidor Folia parcheado | `d8a6432bf9e1ffcd3c7b58ce9118d39f80a13edbfad55e178c2e53b9be3b0fac` |
| Servidor vanilla de entrada | `d052f14d7a173734fba553711e5b570162e2f2a313267ee31a21b975a679be64` |

La [ejecución de CI 47591911218](https://github.com/OscumoG/Oscuma-Distant-Horizons-Turbo/actions/runs/47591911218),
correspondiente a `f0cb2fbaef0fdb80e4aae9594b00a1b3639062b0`, completó compilación
y ambas pruebas de Folia. En el modo experimental se observaron diez secciones
con replay de vegetación, cero fallback, 9.891 columnas de árboles y 3.430 de
plantas. La prueba de estructuras observó una aldea de llanura, ruina oceánica
cálida y otros cinco tipos, con cero fallos de replay; confirmó ensamblado
repetible, sustitución por chunks reales y ausencia de archivos de región en la
zona que debía permanecer inexplorada.

Las pruebas más recientes de perfiles del Nether/End, MSPT y caché persistente
en la reconstrucción de Canvas se registran arriba con sus artefactos exactos.
Un resultado satisfactorio en Folia 30 acredita ese runtime; tampoco se debe
presentar como una prueba ejecutada en el binario oficial de Canvas 1045 ni como
validación de todos los plugins o paquetes de datos de OscumaCraft.


## Candidatos RC posteriores: validación reproducible

Desde RC.2, el workflow [port-build.yml](../.github/workflows/port-build.yml) incluye
`canvas-runtime`, `canvas-smoke` y `canvas-client`. El primer job consulta la API
oficial documentada para obtener únicamente Canvas 1045 del canal 26.3, comprobando
el commit declarado. Si el proveedor no permite la descarga, recompila la revisión
fijada con Java 25 y registra explícitamente `source: reconstructed`. No se
eluden los controles del proveedor ni se asigna a una reconstrucción el número de
build oficial. Se registra el SHA-256 de cada distribución, se verifica antes de
cada prueba y se exige que el servidor ejecutado anuncie la revisión esperada.

Los resultados de las nuevas ejecuciones se consultan en GitHub Actions. Una
reconstrucción exitosa no certifica los bytes del JAR instalado en OscumaCraft,
su configuración ni el conjunto de datapacks/plugins del servidor real.
