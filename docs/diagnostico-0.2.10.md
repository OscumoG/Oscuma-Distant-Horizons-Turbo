# Diagnóstico de la caída de progreso tras v0.2.9

Revisión del 7 de diciembre de 2026, hora de Ciudad de México. El incidente se observó con el JAR v0.2.9 entregado, SHA-256 `73de585476e12e904785ceb4fa366c2ea84d6eba1a22e0762ed154b354710969`. El usuario informó que el contador del cliente pasó de aproximadamente 232 a 24 chunks/s.

## Lo que mostró producción

La muestra de `/dhs status` de las **21:51:40 del 7 de diciembre** —03:51:40 UTC del 8 de diciembre— registró:

| Dato | Valor |
| --- | ---: |
| Admisión Turbo | 0 / 16 |
| Secciones pendientes / trabajadores ocupados | 0 / 0 |
| CPU del proceso / MSPT medido / retraso del scheduler | 12,5 % / 30,44 ms / 1,3 ms |
| Solicitudes acumuladas de detalle 6 / 7 / 8 | 72 / 2883 / 1333 |
| Secciones generadas | 29 |
| Rechazos protegidos / reutilizaciones de su caché negativa | 61 / 3686 |
| Negativas todavía en caché | 11 |
| Aciertos RAM / lecturas reutilizadas de `turbo_lods` | 0 / 0 |
| Guardados SQLite / errores de escritura reportados | 29 / 0 |

Esta muestra no presenta saturación del muestreo: los trabajadores estaban libres y casi todas las peticiones eran gruesas, de detalles 7 y 8. Los contadores son acumulados desde el arranque; «61 rechazos» no significa necesariamente 61 posiciones distintas, porque una misma posición puede comprobarse de nuevo al expirar su negativa.

También se registró a las 03:48:09 UTC: `Generation fingerprint size budget exhausted`. Esa excepción deshabilita la persistencia de predicciones en el contexto afectado y deja su caché temporal en RAM; el guardado de terreno completamente real continúa. Es un problema independiente del bucle de solicitudes gruesas. Los 29 guardados globales y cero errores SQL no prueban que las predicciones de ese mundo estuvieran siendo persistidas. La corrección de la huella debe validarse con los recursos reales del mundo y con una reapertura de SQLite.

## Error concreto: un padre protegido se rechazaba en lugar de dividirse

En v0.2.9, `TurboSectionService.checkCoarseSources` ejecutaba primero `TurboChunkPolicy.requireSupported(state)` y después comprobaba si debía dividir la sección. Un estado `OUTDATED` o desconocido lanzaba `ProtectedChunkException` antes de llegar a la división. `LodHandler` convertía esa excepción en `RequestRejectedException`, tipo 2 del protocolo.

El cliente oficial tiene dos comportamientos diferentes:

- Ante un rechazo, `AbstractFullDataNetworkRequestQueue` completa la petición excepcionalmente. `LodQuadTree.startQueuedRetrievalTasks` vuelve a añadir **la misma posición** a las pendientes.
- Ante `SectionRequiresSplittingException`, tipo 3, el resultado es `REQUIRES_SPLITTING`. `LodQuadTree` encola sus cuatro hijos.

Por eso un solo chunk protegido dentro de una sección grande podía mantener al cliente repitiendo el padre sin alcanzar los hijos sanos. La caché negativa del servidor evitaba repetir las comprobaciones durante 30 segundos, pero seguía devolviendo el mismo rechazo a cada petición de red. Reducía trabajo del servidor sin permitir avanzar al cliente. Esta ruta explica las miles de negativas gruesas y los trabajadores libres observados; no requiere suponer que el ruido se volviera diez veces más caro.

### Cambio de v0.2.10

La comprobación gruesa ahora llama a `requirePredictableCoarseSources`: **todo estado no predictivo exige dividir**. La política de la hoja de detalle 6 permanece igual.

| Fuente | Detalle 7 u 8 | Detalle 6 |
| --- | --- | --- |
| `NOT_GENERATED` | Predicción permitida | Predicción permitida |
| `PARTIAL` | Predicción visual permitida | Predicción visual permitida |
| `GENERATED` | Dividir para usar los hijos reales | Snapshot del chunk completo, sin generación |
| `OUTDATED` o clasificación desconocida | Dividir para aislar las hojas protegidas | Rechazo protegido; no cargar, actualizar ni predecir esa fuente |

Los LODs históricos autoritativos siguen teniendo prioridad. Este cambio modifica la respuesta de control; no modifica ruido, materiales, calidad, datapacks ni archivos de chunks. Una hoja realmente protegida puede seguir siendo solicitada por el cliente: el arreglo evita que esa hoja bloquee también a sus hermanos mediante el padre grueso.

No existe en esta lista de excepciones del protocolo 17 un campo `retry-after` ni una respuesta «olvidar permanentemente esta posición». El tipo 1, fuera de alcance, vuelve a encolar la solicitud; el tipo 0, límite de solicitudes, también la vuelve a encolar y además agota los tokens disponibles del limitador del cliente. Cambiar un rechazo protegido por esos tipos no resuelve el caso. Tampoco sería correcto contestar con terreno inventado o un LOD vacío marcado como terminado.

## Por qué el HUD necesita una comprobación separada

El fallo anterior es real. Además, los chunks/s del cliente no son un conteo de entregas del servidor por segundo. En el JAR oficial 3.4:

1. `RemoteWorldRetrievalQueue.submitRetrievalTask` inicia el cronómetro **al encolar**, antes de enviar la petición.
2. Al completarla, divide ese tiempo total por la huella en chunks de la sección y lo incorpora a una media móvil de hasta 1000 muestras.
3. `AbstractLodRequestState.getEstimatedChunksPerSecond` calcula `1000 × hilos configurados del cliente / media de milisegundos por chunk`. `PriorityTaskPicker.Executor.getPoolSize` devuelve la opción `numberOfThreads` del cliente.

La huella es de 16, 64 o 256 chunks para detalles 6, 7 y 8 respectivamente; los tres contienen 4096 columnas. Una cola más antigua, un cambio de detalle o del preset de hilos puede modificar mucho el HUD sin la misma variación en entregas reales. La cola de recuperación admite hasta `20 × numberOfThreads` posiciones, y la cola de red aplica tanto solicitudes por segundo como simultaneidad al límite negociado. Su valor por defecto en DH 3.4 es 20; elevar solamente el techo del servidor no eleva un límite menor del cliente.

Para comprobar la corrección se deben comparar dos muestras de `/dhs status` y `/dhs status <jugador>` con el mismo intervalo: cambios en peticiones por detalle, negativos, guardados y payloads enviados. El contador enviado al jugador incluye actualizaciones y no distingue detalles; sirve como comprobación de entregas, sin convertirlo directamente a chunks jugables. El objetivo inmediato es que los padres protegidos se dividan, aparezcan solicitudes útiles de sus hijos y las predicciones vuelvan a reutilizarse desde SQLite.

## Evidencia y límites

Se inspeccionó y descompiló el **JAR oficial DH 3.4.0 para 26.3**, SHA-256 `7da6d9e7c1847bac113d9cf3fb94abbc1957fee03f8b26b74a50f6667be64462`, con URL y SHA-512 fijados en [versions.env](../testbed/versions.env). Las siguientes referencias primarias corresponden al commit de core `121e6ca29bd771fe03a603d120b74b68c3f20ba9`, fijado por esa release:

- [AbstractFullDataNetworkRequestQueue](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/multiplayer/client/AbstractFullDataNetworkRequestQueue.java): tipos de respuesta, reencolado y límites.
- [LodQuadTree](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/render/QuadTree/LodQuadTree.java): rechazo excepcional frente a división en cuatro hijos.
- [ExceptionMessage](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/network/messages/requests/ExceptionMessage.java): cuatro excepciones y su formato.
- [RemoteWorldRetrievalQueue](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/generation/queues/RemoteWorldRetrievalQueue.java), [AbstractLodRequestState](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/generation/queues/AbstractLodRequestState.java), [PriorityTaskPicker](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/util/threading/PriorityTaskPicker.java) y [GeneratedFullDataSourceProvider](https://gitlab.com/jeseibel/distant-horizons-core/-/blob/121e6ca29bd771fe03a603d120b74b68c3f20ba9/core/src/main/java/com/seibel/distanthorizons/core/file/fullDatafile/GeneratedFullDataSourceProvider.java): fórmula del HUD y capacidad de la cola.

La regresión nueva [TurboCoarseSourcePolicyTest](../src/standaloneTest/java/oscuma/dhturbo/TurboCoarseSourcePolicyTest.java) pasó **1600 combinaciones** de fuente y posición en huellas de detalle 7/8, usando Java 25 y las dependencias reales de Folia. Comprueba también que las hojas siguen protegidas y que los splits repetidos no contaminan la caché de rechazos protegidos. `TurboChunkPolicyTest` pasó sin cambiar la política original. La prueba de protocolo existente conserva los mapeos `SplitRequired → tipo 3` y `ProtectedChunkException → tipo 2`.

Estas comprobaciones no son una medición de velocidad en producción ni una prueba de renderizado gráfico. La ausencia del bucle y la persistencia efectiva deben confirmarse con las pruebas de integración y las muestras posteriores a instalar la corrección.

La reproducción acotada del aviso de presupuesto, los gates de reinicio y conservación de SQLite y sus comandos se documentan en [Validación de v0.2.10](validacion-0.2.10.md).
