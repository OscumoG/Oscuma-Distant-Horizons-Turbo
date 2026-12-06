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

El código fuente exacto sí se puede consultar mediante GitHub. Compilar esa
revisión permitiría validar código equivalente, pero no sustituiría una
comparación del hash con el binario instalado. La prueba contra el JAR oficial
de Canvas **1045** permanece sin ejecutar mientras ese artefacto no esté
disponible por una vía autorizada.

## Runtime que sí se ha ejecutado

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

Las pruebas posteriores de esta rama añaden fixtures directas, perfiles del
Nether/End y control de MSPT. Sus resultados deben registrarse con el commit y
runtime que realmente se ejecutaron. Un resultado satisfactorio en Folia 30
acredita ese runtime; no se debe presentar como una prueba ejecutada en Canvas
1045 ni como validación de todos los plugins o paquetes de datos de OscumaCraft.
