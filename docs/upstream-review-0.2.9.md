# Revisión de Pocky-l/dhturbo para v0.2.9

Revisión de lectura realizada el 7 de diciembre de 2026 mediante el conector GitHub. Esta revisión no modifica el candidato de rendimiento ni incorpora un mod de cliente.

## Revisión fijada y procedencia

El repositorio indicado es [Pocky-l/dhturbo](https://github.com/Pocky-l/dhturbo). Su rama predeterminada `main` corresponde a Minecraft 1.21.1; la comparación pertinente para este plugin usa la rama **`26.3`**, fijada al commit **`b752ba3166d25d1733fa11e0f53688b4d97b9a3f`**. Ese commit es del 7 de diciembre de 2026. Su [gradle.properties](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/gradle.properties) declara **1.6.4**, Minecraft 26.3 y Distant Horizons 3.4.0-26.3.

La procedencia conservada en [el historial local](validation-history-0.1.md) identifica el archivo fuente original como Turbo **1.6.1**, con SHA-256 `f8efd5d42efddad6edb187f4da0f87d5d5c0f46d381a19e2aca2c7989fa9b922`. Ese ZIP carecía de metadatos Git: no se le atribuye retrospectivamente un commit exacto. Como referencia pública comparable, upstream tiene el commit de release `fa3d3c74d4931120847379817a994cbbd300a251`, titulado `Release 1.6.1+26.3`.

La [comparación pública entre ese release y el commit revisado](https://github.com/Pocky-l/dhturbo/compare/fa3d3c74d4931120847379817a994cbbd300a251...b752ba3166d25d1733fa11e0f53688b4d97b9a3f) contiene siete commits y **ninguna modificación dentro de `common/src/main/java/com/pockyl/dhturbo/surface/`**. Los cambios posteriores se concentran en compatibilidad con DH 3.4, hooks de renderizado, la cola del cliente y el tamaño inicial de las vistas previas. No hay un kernel de ruido nuevo en esas versiones que falte por copiar al plugin.

El [changelog fijado](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/CHANGELOG.md) distingue:

- **1.6.2:** compatibilidad con DH 3.4.
- **1.6.3:** vista previa inicial uno o dos niveles más gruesa, evitando columnas iniciales excesivamente grandes.
- **1.6.4:** reparación del cliente multijugador cuando también está instalado el mod Turbo. Su [mixin específico](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/mixin/RemoteFullDataSourceProviderMixin.java) corrige el cast de la cola de descarga de DH 3.4 cuando ha sido envuelta por `ClientTurboQueue`. El plugin Folia no instala esa envoltura en el cliente.

## Qué código de generación ya está incorporado

Se compararon los blobs Git de los archivos locales con el árbol remoto fijado. Los siguientes archivos locales son idénticos byte por byte a los actuales de la rama 26.3:

| Archivo | Blob Git idéntico |
| --- | --- |
| `SurfaceTile.java` | `7b96458e2bb66355a7b0e6ffc9e0eae8b3029e1f` |
| `CaveStripper.java` | `cb698f794bcc0ffaf20ffe5b62b5f5d9ea489cf0` |
| `FakeTrees.java` | `03a23e14b5f4cff026844e55e169baa829cc79eb` |
| `ConventionTags.java` | `85f132b91e3be48869f841d66ae21a9699316742` |

El [SurfaceSampler actual de upstream](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/surface/SurfaceSampler.java) también coincide con el local tras dos sustituciones comprobadas de texto: el import del punto de entrada del mod y el identificador del probe, que aquí usa `oscuma_dhturbo`. La búsqueda de superficie, el cableado de ruido y los samplers no difieren por una optimización upstream pendiente.

El resto del port tiene adaptaciones necesarias para Paper/Folia. Por ejemplo, [VanillaSurface upstream](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/surface/VanillaSurface.java) accede directamente a material rules que aquí pasan por `PaperMaterialAccess`; el port también conserva la política de bedrock de Paper y el aislamiento de estructuras. V0.2.9 añade la caché de offsets de biome zoom y la reutilización de metadatos de estados de bloque, comprobadas frente al runtime real.

La identidad de esos archivos no implica que ambos productos construyan exactamente las mismas escenas. El adaptador `TurboSurfaceEngine` reemplaza a `ColumnBuilder` y conserva las políticas de v0.2.8 para margen, stride, vegetación y perfiles. Por ejemplo, [ColumnBuilder upstream](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/surface/ColumnBuilder.java) alinea el margen con la rejilla de celdas y elige stride/interpolación según `spacing` y `full_resolution`. Cambiar esas políticas modificaría terreno y exige una evaluación de fidelidad independiente; no es una actualización mecánica del kernel.

## Arquitectura: qué se adapta y qué requiere otro cliente

| Mecanismo upstream | Situación en el plugin |
| --- | --- |
| Generar terreno desde el ruido sin crear chunks jugables | Ya incorporado. Se mantienen las reglas de materiales, el muestreo detached y los perfiles verticales de Nether/End. |
| Coste acotado en columnas al cubrir áreas mayores | Secciones de 4096 columnas en detalles 6, 7 y 8. Los niveles 7 y 8 solo se admiten en huellas completamente predictivas; terreno real o condiciones incompatibles obligan a dividir. |
| Preparar antes de la petición del usuario | V0.2.9 prepara LODs durables por movimiento y mediante planes de área 8 → 7 → 6. Comparte caché, deduplicación y prioridades con las solicitudes normales. |
| Reutilizar representaciones de bloque y bioma | V0.2.9 reutiliza metadatos inmutables y evita objetos intermedios del encoder. Upstream tiene sus propias cachés de wrappers para la API de DH. |
| Un tile repartido entre varios workers | Upstream usa `ForkJoinPool` y bandas internas. El plugin emplea concurrencia entre secciones en su cola acotada; las esperas de IO y admisión no retienen workers. No se afirma equivalencia entre ambos planificadores. |
| Horizonte progresivo con control de los padres visibles, vecinos y cola de renderizado | Depende de mixins dentro del cliente DH. El plugin responde al detalle solicitado por el cliente estándar y prepara ese detalle por adelantado. |
| Persistencia mediante la API de DH | Upstream entrega columnas directamente a data sources de DH. El plugin debe además serializar, transportar y guardar sus filas en el `data.sqlite` del servidor; sus lecturas y commits agrupados son integración propia. |

Fuentes primarias de esta comparación: [TurboWorldGenerator](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/dh/TurboWorldGenerator.java), [LodTileWriter](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/dh/LodTileWriter.java), [WorkerPool](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/dh/WorkerPool.java) y [ColumnBuilder](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/surface/ColumnBuilder.java).

### Por qué “horizon first” no se copia como una opción de servidor

[HorizonFill](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/dh/HorizonFill.java) limita el desplazamiento inicial a dos niveles, observa cuándo una pasada tiene suficientes secciones listas y prioriza un punto por delante de la mirada. Su integración efectiva está en [LodQuadTreeMixin](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/mixin/LodQuadTreeMixin.java), cuya detección de terreno no visto exige `DhClientServerLevel`. Ese código modifica el árbol y la política de peticiones del cliente local.

El plugin mantiene DH estándar y el protocolo 17. Su preparación progresiva reduce el trabajo pendiente del servidor cuando llegan peticiones; no garantiza que un padre enviado sin solicitud satisfaga una petición de hijo ni controla cuándo el cliente reconstruye su malla. La distinción está documentada y verificada con las clases originales de DH 3.4 en [PROTOCOL-3.4.md](../testbed/PROTOCOL-3.4.md).

### La diferencia SURFACE / FEATURES ya está tratada

`LodTileWriter` upstream marca las columnas finales como `FEATURES` y sus previews como `NOISE`, para satisfacer su plan de generación dentro de DH. El plugin conserva el formato V1 y anuncia **`SURFACE_ONLY`** en la sesión Turbo, también al cambiar de dimensión. El decoder oficial 3.4 convierte los pasos antiguos `FEATURES` o posteriores a `SURFACE`; cambiar solo la etiqueta del payload no resolvería esa diferencia. El plan anunciado evita exigir una segunda pasada de chunks a las respuestas predictivas. Véanse la sección correspondiente de [PROTOCOL-3.4.md](../testbed/PROTOCOL-3.4.md) y las pruebas de interoperabilidad del repositorio.

## Oportunidades concretas de seguimiento

Estas son oportunidades derivadas de la lectura, no ganancias medidas ni cambios incluidos a última hora en v0.2.9.

1. **Paralelismo dentro de una sección cuando hay pocas solicitudes simultáneas.** El primer prototipo acotado sería únicamente `SurfaceTile.Lattice.sampleCorners`: llama a `realDensity`, lee alturas ya terminadas y escribe rangos disjuntos de densidades. La primera fase `Lattice.sample`, que intercala `surfaceHeight` y `biome` en orden serpentino, seguiría serial; también las reglas de materiales y la codificación. Así no se cambiarían kernel, stride, configuración, orden de biomas ni agrupación de bandas. Con el tile de 72 columnas de la configuración aproximada actual (64 más un margen de cuatro por lado) y paso 4 hay 19 filas de muestras repartidas en cinco bandas existentes. Esto proporciona tareas que podrían aprovechar workers libres cuando solo hay cuatro solicitudes y un presupuesto de 16, pero no prueba una ganancia concreta.
2. **Preparación selectiva de estructuras cuando están habilitadas.** [StructurePrefetch upstream](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/common/src/main/java/com/pockyl/dhturbo/surface/StructurePrefetch.java) prepara áreas de 256 bloques en las mismas cachés que consume la generación. El prefetch actual del plugin prepara el LOD completo. Preparar solo estructuras podría ahorrar trabajo descartado para usuarios que activen esa opción, pero requiere medir su peso real, reutilizar las mismas claves, evitar duplicados y compartir los límites de carga de Folia. Con estructuras desactivadas no ofrece esa mejora.
3. **Separar la espera del servidor de la descarga y el renderizado del cliente.** La integración directa de upstream y sus hooks de malla pueden ahorrar trabajo que no aparece en un benchmark del plugin. La comprobación siguiente debe correlacionar solicitudes, respuestas, caché cliente y tiempo de malla con el cliente estándar. El contador de chunks/s del cliente no equivale a secciones/s del servidor ni a chunks jugables generados.

El prototipo de corners debe utilizar **el mismo pool y el mismo presupuesto global**, con ayudantes opcionales que solo toman un permiso disponible al empezar. No reservarían permisos mientras esperan en cola y tendrían menor prioridad que nuevas peticiones foreground. El worker que dirige la sección seguiría ejecutando bandas disponibles; una tarea auxiliar todavía encolada no puede ser una dependencia que lo bloquee. Si no hay permisos o el servidor reduce el límite, la fase conserva su ejecución serial. Harían falta un pequeño grupo de tareas con reparto atómico, cancelación y liberación equilibrada de permisos, además de la inyección de ese ejecutor únicamente en la fase de corners; no basta con sustituir el executor por `ForkJoinPool`.

En Folia/Moonrise el desempate de `Climate.RTree` depende de su historial por hilo. La validación de v0.2.9 detectó esa dependencia y reemplazó una precarga especulativa por una caché de offsets que conserva el historial. Por ello, dividir todo el muestreo entre hilos no forma parte de esta propuesta. Separar también alturas y biomas perdería además la reutilización actual de sus ruidos 2D por columna y requeriría otra evaluación de CPU.

Antes de implementar ese seguimiento se necesita medir el tiempo exclusivo de corners: el JFR disponible no cuantifica esa fracción por separado. Si solo una fracción del trabajo es paralelizable, las fases restantes seguirán limitando la latencia. La validación propuesta combina equivalencia de todas las columnas y del historial de biomas, cierre/cancelación sin fugas, presupuesto de carga respetado y A/B con 1, 4 y 16 solicitudes simultáneas sobre CPU realmente disponible. Debe comprobarse tanto la mejora con pocos requests como la ausencia de regresión cuando ya hay suficientes secciones para ocupar el pool. No se aplicó este prototipo al candidato de v0.2.9.

Las opciones upstream `share_worldgen`, `exact_radius_server`, el refinado mediante generación real y los mixins de cliente son decisiones de producto distintas. Esta revisión conserva el objetivo del plugin: generar y persistir LODs desde el servidor, dar prioridad al terreno real existente y funcionar con el cliente DH estándar.

## Licencia y alcance de la evidencia

El [LICENSE fijado de upstream](https://github.com/Pocky-l/dhturbo/blob/b752ba3166d25d1733fa11e0f53688b4d97b9a3f/LICENSE) es MIT, con copyright de Pocky de 2026. El archivo local [licenses/Turbo-MIT.txt](../licenses/Turbo-MIT.txt) es byte-idéntico, con blob Git `100065fc715861a2ae13737a6c73e1df802ec043`. La atribución del port y la licencia original de los componentes DHS siguen en el repositorio.

La lectura de código y las comparaciones de blobs sí se realizaron. No se ejecutó ni se midió el mod upstream en esta revisión. Sus cifras publicadas de velocidad o precisión pertenecen a sus propias versiones, configuración, hardware y pipeline; no se presentan como resultados del plugin. Los resultados A/B del candidato de v0.2.9, la equivalencia de columnas y la persistencia se documentan por separado con sus pruebas ejecutadas.
