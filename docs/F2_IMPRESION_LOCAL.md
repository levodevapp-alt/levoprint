# LevoPrint F2 · Impresión local (red del local + USB) con detección automática

Rama `feat/offline-f2` · Plan: `levodev-modules/docs/PLAN_OFFLINE_E_IMPRESION.md` §4 y §6 F2.
Estado: **código y pruebas automáticas listas; falta la prueba con hardware real** (sección 5).

> **[LP-F2-FINAL · 28-nov] Estado real de F2.** El código de la rama `feat/offline-f2` (31-oct) **no se fusiona**:
> se rehízo sobre main como **LP-O02** (agente `.exe` 1.15.0, fusionado en main el 20-nov, `edf256f`;
> módulo SQL `impresion_local` APLICADO en KOMO, KIPU y KUTI el 20-nov; front `core/front/lib/impresora.js` +
> `LevoPrintLocal.vue` en el núcleo). El contrato vigente del servidor `:9120` es el de
> `docs/LP_O02_IMPRESION_LAN.md`; las secciones 1 a 10 de este archivo quedan como **historia del diseño**
> (rutas `/v1/impresoras`, `/v1/refrescar`, `TCP|USB_WIN|…`, `agente_asignar` y `estaciones.destino` NO existen en main).
> Lo que faltaba de F2 y se hace en `feat/lp-f2-final`: el **APK** (servidor `:9120`, diario y PIN, que LP-O02 dejó
> solo en el `.exe`) y las mejoras M1 a M7 (§11, contrato en §12).

## 1. Qué cambia

| Antes (1.7 / APK 1.4) | Ahora (1.8 / APK con F2) |
|---|---|
| Los papeles llegan **solo desde la nube**: sin internet en el local, no imprime | Además escucha en la **red del local** (`:9120`): la caja y el mozo mandan el papel directo, sin internet |
| Solo impresoras de red (TCP 9100) y Bluetooth (APK) | + **USB en Windows** (cola de impresión, RAW) y **USB por OTG en Android** |
| La IP de la impresora se escribía a mano en la consola | **Buscar impresoras**: USB, red (barrido del puerto 9100 + mDNS) y Bluetooth; se asigna a una estación con un toque |
| Si `marcar` fallaba, el papel podía salir dos veces | **Diario** de trabajos por `jobId` (7 días): el mismo papel nunca sale dos veces, venga por la LAN o por la nube |
| Una impresora atascada frenaba a todas | **Una cola por impresora**, con tope de tiempo |
| Estaciones solo en memoria | Estaciones guardadas en disco: **arranca e imprime sin internet** |

## 2. Contrato del servidor local (igual en el .exe y en el APK)

`http://<ip-del-equipo>:9120` · JSON · todo menos `hola` y `emparejar` exige `Authorization: Bearer <token>`.

| Ruta | Para qué |
|---|---|
| `GET /v1/hola` | Detección: `{levoprint, version}` (sin datos del negocio ni de qué app es) |
| `POST /v1/emparejar` `{pin, nombre}` | Da el token del equipo. El PIN (6 dígitos, 10 min, un uso) lo muestra LevoPrint |
| `GET /v1/estado` | Estaciones con su ruta (`via`), cola, si hay nube |
| `POST /v1/imprimir` `{jobId, tipo, payload, estacion}` | Imprime. `duplicado:true` si ese `jobId` ya salió |
| `GET /v1/impresoras` | Asistente "Buscar impresoras" |
| `POST /v1/prueba` `{transporte, destino}` o `{estacion}` | Papel de prueba |
| `POST /v1/refrescar` | Relee estaciones de la nube (tras asignar en la app) |
| `GET /v1/diario` | Últimos `jobId` y su estado |

**Seguridad**
- Solo IP de origen privada (192.168/16, 10/8, 172.16/12, loopback, link-local). `100.64/10` (datos móviles) no.
- `Host` debe ser IP literal, `localhost` o `*.local` (corta el DNS rebinding).
- CORS solo para `https://*.levodev.app` (+ `LEVO_ORIGENES` en desarrollo). Nunca `*`. Preflight con `Access-Control-Allow-Private-Network`.
- Token por equipo; en disco solo su sha256. **El token vence a los 30 días sin uso** (90 en el diseño original; 30 desde el Re-QA del 29-nov) y cada uso lo renueva. Freno: 5 PIN fallidos por IP → 60 s; tope global de 30 fallos por minuto que frena pero **no anula** el PIN (nadie de la red puede impedir emparejar).
- La ventana local del .exe (`127.0.0.1:9110`) ahora rechaza órdenes de otras páginas (exige JSON, sin `Origin` ajeno y `Host` 127.0.0.1/localhost).
- **LevoPrint no guarda ni recibe certificados, claves SOL ni llaves del cliente.** El comprobante se firma en la nube (LevoFact); el agente solo imprime papel.
- TCP solo hacia IPv4 privada del local (**sin** 127/8 ni 169.254/16) y puertos **9100–9109**, validado en UN punto (agente: `transportes.validarDestino`/`enviar`; APK: `Motor.validar`/`enviar`; base: `_il_destino_error`). La app nunca ve el error crudo de la red.
- **El puerto 9120 está cerrado por defecto.** Se abre al tocar "Activar impresión sin internet" (genera el PIN) o si ya hay equipos emparejados; sin PIN ni equipos se vuelve a cerrar. `LEVO_LAN=1` lo deja siempre abierto; `LEVO_LAN=0` nunca.
- Si la consola desactivó el LevoPrint (`AGENTE_INVALIDO`), todo menos `/v1/hola` responde **423**.
- **Riesgo aceptado: HTTP en claro dentro de la red del local.** Un equipo en la misma WiFi podría leer un papel o un token en tránsito. Mitigación: solo red privada, token por equipo que vence y se puede quitar, y los papeles no llevan secretos. HTTPS local exigiría instalar un certificado por PC a mano en cada navegador.

## 3. Transportes y "destino"

| Transporte | Destino | Dónde |
|---|---|---|
| `TCP` | `ip:puerto` (9100) | .exe y APK |
| `USB_WIN` | nombre de la impresora en Windows | .exe (cola de impresión RAW vía PowerShell + `winspool.drv`) |
| `USB_ANDROID` | `VID:PID` en hex (`04B8:0E15`) | APK (USB host / OTG) |
| `BT` | MAC | APK (SPP) |
| `BLE` | reservado | — |

Ruta de una estación: asignación hecha en ese equipo > `transporte/destino` de la nube > `impresora_ip` de siempre > (APK) interruptor Bluetooth viejo.

## 4. Cómo compilar

**.exe** (igual que antes, ahora con un paso más): `cd agente && node build-exe.mjs`.
- `empaquetar.mjs` junta `index.js` + `lib/*.js` en `dist/levoprint.bundle.js` (Node SEA solo acepta un archivo) y ese es el `main` de `sea-config.json`.
- CI (`build-exe.yml`) no cambia: corre `build-exe.mjs`. **Solo corre en `main`**: esta rama no publica nada.
- Pruebas: `cd agente && npm test` (40 pruebas: dorados, unidades, punta a punta). `npm run test:usb` (Windows, abre PowerShell). `npm run test:e2e-exe` corre la punta a punta contra el empaquetado.

**APK**: `gradle assembleRelease` como siempre (CI `build.yml`, solo en `main`).
- En esta PC compiló con Gradle 8.9 del caché, sin daemon y con poca memoria:
  `gradle --offline --no-daemon -Dorg.gradle.jvmargs=-Xmx900m -Pkotlin.compiler.execution.strategy=in-process :app:testDebugUnitTest`
  (requiere `local.properties` con `sdk.dir=C:/Users/ISO/AppData/Local/Android/Sdk`, que no se versiona).
- `versionCode` 7 / `versionName` 1.5.0 (subido en esta rama).
- **NO mergear esta rama a `main` sin el OK de Luis**: los workflows publican el .exe y el APK a todos los clientes al pushear `main`, y además entrarían canje-v3 y kuti.

## 5. Prueba con hardware REAL (obligatoria antes de venderlo)

Nada de esto se pudo probar aquí: no hay ticketera, ni Android, ni Bluetooth en esta PC.

### 5.1 PC Windows + ticketera USB (Epson TM-T20 o Xprinter 80 mm)
1. Conectar la ticketera por USB e instalar su driver. Si no hay driver: Panel de control → Agregar impresora → "Generic / Text Only" en el puerto `USB001`.
2. Abrir LevoPrint.exe (1.8). En la ventana: **Buscar impresoras** → debe aparecer "USB · <nombre>" marcada *ticketera*.
3. **Probar** → sale "PRUEBA LEVOPRINT OK" con corte.
4. Elegir la estación (Cocina) → **Asignar**. En la app (Estaciones) la estación debe mostrar la ruta nueva en ≤ 1 min.
5. Desde la app, una comanda normal (con internet) → sale por USB.
6. Repetir con la impresora de red: Buscar → "Impresora de red 192.168.x.x" → Probar → Asignar.
7. Antivirus: verificar que no bloquee el puerto 9120 ni el PowerShell del helper (si pasa: excluir la carpeta de LevoPrint).

### 5.2 Internet caído, LAN viva (el caso D'Amour)
1. PC con LevoPrint 1.8 + tablet/celular Android con Chrome en la misma WiFi.
2. En la app (Chrome Android), Estaciones → **Imprimir sin internet** → escribir la dirección que muestra LevoPrint y el PIN (botón "Emparejar un equipo" de la ventana) → **Emparejar este equipo**.
3. **Chrome pedirá "Acceso a la red local": tocar Permitir.** Anotar la versión de Chrome Android. Si NO aparece el permiso y falla: la ruta local no sirve en esa versión (ver 6).
4. Desenchufar el cable de internet del router (la WiFi sigue). Mandar una prueba / una comanda.
5. Debe salir **un** papel. Volver a enchufar el internet: **no** debe salir de nuevo cuando la nube entregue el trabajo.
6. Con datos móviles en el celular y la WiFi del local sin internet (escenario E1): verificar que Android mantiene la WiFi para la LAN.

### 5.3 Android con ticketera USB (OTG)
1. APK nuevo en una tablet; cable OTG; enchufar la ticketera → Android ofrece abrir LevoPrint ("Usar de forma predeterminada").
2. **Buscar impresoras** → "USB · VID:PID" → Imprimir prueba → Asignar a Caja.
3. Desde la app en la misma tablet, con LevoPrint local `http://127.0.0.1:9120`.

### 5.4 Portátil Bluetooth 58 mm
Emparejar en Ajustes de Android → LevoPrint → Buscar impresoras → aparece en BT → Probar → Asignar.

## 6. Limitaciones conocidas

- **iPhone / iPad (Safari): no hay impresión sin internet.** Safari bloquea `http://` desde `https://` y no tiene WebUSB ni Web Bluetooth. Solo imprimen por la nube (con internet). Decirlo en ventas.
- **Chrome Android: el permiso "Acceso a la red local" (LNA) depende de la versión.** Hay que probarlo en un equipo real antes de prometerlo (5.2). La app lo pide con `targetAddressSpace`.
- WebUSB solo es respaldo en Android sin LevoPrint (en Windows el driver `usbprint.sys` toma la impresora). No probado en hardware.
- El APK no compila el render único: sigue con su render Kotlin (probado contra el original). El render JS del agente y el espejo del navegador (`core/front/lib/escpos.js`) son idénticos byte a byte (30 dorados).
- USB en Windows abre un PowerShell por papel (~1–3 s la primera vez). Suficiente para tickets.
- Un papel que falla por tiempo pero que la impresora sí sacó puede repetirse si se reintenta (no hay forma de saberlo desde el agente).
- El emparejamiento del mozo/caja hoy está en la pantalla de Estaciones (dueño). Llevarlo a la pantalla del mozo es parte de F3.

## 7. Qué reutiliza F5 (puente multi-equipo)

- El **servidor LAN** (`lib/servidorLan.js` / `ServidorLocal.kt`): mismo puerto, mismo emparejamiento con token, misma seguridad (IP privada, Host, CORS). F5 agrega `GET /v1/eventos` (SSE) y `POST /v1/publicar` sobre él.
- La **detección del agente** desde la app (`<p>_print_local`, `basesSugeridas()`, `lpLocal` en `core/front/lib/impresora.js`).
- El **diario por clave** como patrón de dedupe de eventos (`jobId` → `eventoId`).
- La **cola por destino** como modelo de "un hilo por canal".

## 8. Reglas del contrato (QA 31-oct)

- **Un jobId por papel y estación.** La dedupe es por `jobId|estación` (agente, APK y `print_impresos_local`): una venta que saca comanda en cocina y en barra puede usar el mismo jobId. **La dedupe vale también con `payload.reimpresion = true`** (re-QA): toda reimpresión lleva un **jobId NUEVO** (`prepararReimpresion()` en `core/front/lib/impresora.js`). Si la reimpresión saltara la dedupe, el papel que salió por la LAN volvería a salir cuando la nube lo entregue con el mismo jobId.
- **DUDOSO:** si la impresora falla después de empezar a mandar (no es un rechazo de conexión), el papel queda DUDOSO y el reintento sale con sello REIMPRESION. Rechazo de conexión, impresora de Windows que no abre o USB sin permiso = no salió nada: el reintento sale normal.
- **`dudoso: true` en la app** (`impresora.js`): si la LAN no contesta a tiempo o el agente responde `dudoso`, el papel PUDO salir. Quien llama **debe reintentar con el MISMO jobId**, nunca con uno nuevo.
- **Asignación hecha en la PC o el APK:** nace local y `pendienteNube` (imprime ya, aun sin internet) y guarda lo que la nube tenía en ese momento (`antes`). Cuando la nube la acepta, se borra la local y manda la nube; si el dueño la cambia luego desde la app, el agente obedece en el siguiente latido. Si el dueño la cambió **mientras** la local estaba pendiente, la local se descarta: el latido trae primero la nube y `agente_asignar` compara la **versión** de la ruta (`antes.v` contra `estaciones.transporte_v`, `CAMBIO_EN_NUBE`), así que también un cambio A→B→A del dueño se respeta. `/v1/estado` dice `fuente: local|nube` y si falta avisar.
- Si el tope de la cola vence antes de mandar (render lento), la tarea queda **abandonada** y no manda nada. Si la LAN quedó dudosa y el papel sale por WebUSB, sale con sello REIMPRESION.
- PIN: además del tope por minuto, **150 fallos acumulados lo anulan**.
- `LEVO_TCP_PRUEBAS` (loopback y cualquier puerto, solo pruebas) **se ignora en el .exe** (Node SEA).
- Los scripts que van por stdin a PowerShell son **ASCII puro** (hay prueba): la consola lee stdin con la página de códigos del sistema.
- **Una sola instancia** del .exe por carpeta (`levoprint.lock`).
- El render del servidor (Edge `<app>-print`) ya pone el sello con `payload.reimpresion`: REIMPRESION en KOMO y KIPU, COPIA en KUTI (verificado; sin cambios).

## 9. USB en Windows: antivirus y firma

- El helper viaja por la **entrada estándar** de PowerShell (`powershell -NoProfile -NonInteractive -Command -`): no hay archivo .ps1 en disco que alguien pueda cambiar, ni `-EncodedCommand`, ni `-ExecutionPolicy Bypass` (la política de ejecución solo mira archivos de script). El hijo recibe un entorno mínimo (sin las claves del agente). Probado contra la cola real de esta PC.
- Los `.bin` temporales van a `%TEMP%\levoprint-raw`, se borran aunque falle la impresión, y al arrancar se limpian los de más de 1 hora.
- **Pendiente antes de vender USB en PC:** firmar el .exe con un certificado de firma de código de LevoDev (SmartScreen deja de avisar) y **probar con Windows Defender activo**: imprimir, buscar impresoras y dejarlo 24 h abierto sin que lo ponga en cuarentena.

## 10. Antes de publicar 1.8: revisar puertos e IP de las estaciones de hoy

La regla nueva rechaza destinos TCP fuera de 9100–9109, en 127.x o en 169.254.x. Una estación vieja con otro puerto **dejaría de imprimir** con el agente 1.8. Antes de publicar, contar en cada app (solo lectura):

```sql
select impresora_puerto, count(*) from <esquema>.estaciones where activo and impresora_ip is not null group by 1;
select count(*) from <esquema>.estaciones where impresora_ip ~ '^(127|169\.254)\.';
```

Si aparece alguna, cambiar esa impresora a 9100 (o ampliar la regla en los tres puntos a la vez).

## 11. Mejoras de Luis (28-nov) · PEDIDAS por Luis el 28-nov y en curso en `feat/lp-f2-final`

Estado de cada una al cierre de la rama: tabla «Estado» al final de esta sección.

Salieron de revisar con Luis cómo imprime ME (PrintNode) frente a LevoPrint sin internet.

| ID | Mejora | Detalle |
|---|---|---|
| **LP-F2-M1** | **Emparejamiento automático, sin PIN** | Hoy cada equipo (mozo, caja) escribe a mano el PIN que muestra LevoPrint. Propuesta: cuando el cajero o el dueño **aprueba el equipo** del mozo (sello multi-equipo), la nube le entrega el token de LevoPrint de ese local mientras hay internet; el celular lo guarda y, si después cae el internet, ya imprime por la LAN. LevoPrint registra en la nube su clave de equipo; el token sigue validándose en el agente (sha256, vence a los 90 días sin uso). El PIN queda como respaldo manual. Costo en tiempo de uso: nulo (se hace una vez, con internet). |
| **LP-F2-M2** | **Emparejar desde la pantalla del mozo y del cajero** | Hoy solo está en Estaciones (dueño) y solo en la rama, no en main. KOMO `MozoMesa.vue` no tiene nada. Si M1 se hace, aquí queda solo un botón de respaldo "Vincular con LevoPrint" y un indicador de ruta local (verde/gris). Era parte de F3. |
| **LP-F2-M3** | **Reencontrar la impresora sola por su huella** | Al asignar, guardar IP **y huella** de la impresora. Si un papel falla porque la IP ya no responde, buscar en la red (puerto 9100 + mDNS), encontrar la misma huella en su IP nueva y actualizar la ruta sin tocar nada. Funciona sin internet. **.exe:** la huella es la MAC (tabla ARP de Windows). **APK:** Android 10+ no deja leer la MAC de otros equipos → usar número de serie, nombre mDNS o modelo que reporta la impresora. La búsqueda solo corre al fallar, no en cada papel. Sin configuración extra para el cliente. |
| **LP-F2-M4** | **Herramienta para cambiar la IP de la impresora (multimarca)** | No hay estándar entre marcas. Empezar por las genéricas chinas / Xprinter (protocolo compartido por red), luego Epson y Star. Tiene que vivir dentro de LevoPrint (.exe y APK), porque una página web no puede hablar con la red del local; la pantalla puede estar en una sección técnica del ERP que le da órdenes a LevoPrint por el mismo servidor local :9120. **Peso:** son unos pocos KB de código frente a ~5,6 MB del APK y ~70 MB del .exe; no lo hace más pesado ni más lento. Se puede dejar como sección "Técnico" escondida para que el cliente no la toque. |
| **LP-F2-M5** | **Guía técnica de instalación de red** | Paso a paso para el técnico: impresora en DHCP + reserva en el router por MAC (o IP fija fuera del rango del DHCP), IP reservada también para el equipo que tiene LevoPrint, y cómo separar varias impresoras iguales que traen la misma IP de fábrica. |
| **LP-F2-M6** | **Sección "Técnico" escondida + pantalla técnica en el ERP** | Las herramientas de instalación (cambiar IP de la impresora de M4, buscar impresoras, papel de prueba, ver la ruta de cada estación) van en una sección "Técnico" de LevoPrint que el cliente no ve en el uso diario, y se manejan también desde una pantalla técnica del ERP de Luis que le da órdenes a LevoPrint por el servidor local :9120. No suma peso ni corre en segundo plano. |
| **LP-F2-M7** | **No esperar a la LAN cuando el equipo no está en el WiFi del local** | Hoy `imprimir()` (core/front/lib/impresora.js) prueba primero la LAN con tope de 6 s y recién después va a la nube. Si el mozo está con **datos móviles** (otra red), la IP 192.168.x de LevoPrint no se alcanza y cada papel puede tardar hasta 6 s extra antes de salir por la nube (y queda marcado dudoso, sin daño porque el jobId es el mismo). Propuesta: tras un fallo de LAN, saltarse la LAN unos 60 s e ir directo a la nube, y volver a probar con un `/v1/hola` corto (≤ 800 ms) en segundo plano; mostrar en pantalla "imprimiendo por internet". |

### Estado (se completa al cerrar `feat/lp-f2-final`)

| ID | Estado (28-nov, rama `feat/lp-f2-final`, sin publicar) | Dónde |
|---|---|---|
| LP-F2-M1 | Hecho, **por QA de seguridad**; SQL `lp_vinculo` sin aplicar (ensayo local 198/198) | §12.1 · exe `lib/vinculosNube.js` · APK `VinculosNube.kt` · levodev-modules `templates/lp_vinculo` · núcleo `impresora.js` `vincularSolo` |
| LP-F2-M2 | Hecho (sin build de las apps) | `core/front/components/LevoPrintVincular.vue` en KOMO MozoSala y Caja, KIPU Caja y Mostrador, KUTI Tablero de caja |
| LP-F2-M3 | Hecho en exe (MAC por ARP, probado con agente completo); APK por nombre DNS / `GS I` (sin compilar) | §12.3 · `lib/huella.js` · `Huellas.kt` |
| LP-F2-M4 | **Parcial**: base segura (identificar marca, validar IP libre y de la misma red, pasos por marca). Cambio automático por marca **pendiente con hardware** | `lib/tecnico.js` · `Tecnico.kt` · ERP «Técnico · LevoPrint» |
| LP-F2-M5 | Hecho | `docs/GUIA_TECNICA_RED.md` |
| LP-F2-M6 | Hecho (exe probado; APK y ERP sin compilar) | sección Técnico escondida (5 toques en la versión), `/v1/tecnico/*` con token técnico de 8 h, ERP `TecnicoLevoPrint.vue` |
| LP-F2-M7 | Hecho (32/32 pruebas del núcleo) | `imprimir()` salta la LAN 60 s solo si hay nube |

## 12. Contrato de M1 a M7 (`feat/lp-f2-final`, 28-nov)

Lo comparten el `.exe` (Node), el APK (Kotlin), el módulo SQL `lp_vinculo` (levodev-modules), el núcleo del front
(`core/front`) y la pantalla técnica del ERP. Lo que no está aquí sigue igual que en `docs/LP_O02_IMPRESION_LAN.md`.

### 12.1 M1 · Vincular sin PIN (token cifrado de punta a punta)

Idea: el equipo del mozo o del cajero **ya fue aprobado** (tiene una sesión viva de un rol que imprime: la misma
regla de `<pfx>_print_local`; en KOMO el mozo solo tiene sesión si la caja lo admitió por la puerta). Con internet,
ese equipo le pide a la nube un vínculo con el LevoPrint del local; el LevoPrint, en su latido, crea un token para
ese equipo y lo devuelve **cifrado con la llave pública del navegador**. La nube solo guarda y entrega el cifrado
**una vez**: nunca ve el token, ni lo guarda en claro, ni lo registra. El PIN queda como respaldo manual.

Diferencia con la propuesta de §11: LevoPrint **no** registra una clave propia en la nube (no queda ningún secreto
del local en la base); el cifrado lo hace con la llave del equipo que pidió.

1. **Navegador** (`core/front/lib/impresora.js`, `vincularSolo()`): genera un par RSA-OAEP 2048 / SHA-256 con
   WebCrypto (llave privada **no extraíble**, solo en memoria) y llama
   `<pfx>_lp_vinculo_pedir {token, agente, clave_pub, nombre}`.
   - `agente` = id de un agente de `<pfx>_print_local` (con LAN). `clave_pub` = SPKI DER en base64 (≤ 1200 caracteres).
   - → `{ok:true, id, expira}` · `{ok:false, error:'AGENTE_NO_DISPONIBLE'|'CLAVE_INVALIDA'|'SIN_EQUIPO'|'DEMASIADOS'|'PARAMETRO_INVALIDO'}` · excepción `SESION_INVALIDA` / `ROL_INCORRECTO` (como `print_local`).
2. **LevoPrint** (cada 60 s por app, **solo con «Imprimir sin internet» encendido**): `<pfx>_agente_vinculos {device, version, entregas?}`
   → `{ok, pendientes:[{id, ref, nombre, clave_pub}] (máx. 10), revocados:[ref] (máx. 200)}`.
   - Por cada pendiente: crea (o **reemplaza**, misma `ref`) un equipo emparejado con `origen:'nube'`, token de 32 bytes,
     sha256 en disco, vence a las 24 h sin renovarse (QA MEDIO-2). Cifra el token (texto UTF-8, tal cual) con
     RSA-OAEP SHA-256 (MGF1 SHA-256) y lo manda en la **siguiente llamada** del mismo ciclo:
     `entregas:[{id, cifrado (base64), vence (ISO)}]` o `{id, error:'CLAVE_INVALIDA'}` si la llave no sirve (RSA de 2048 a 4096 bits).
   - `revocados`: refs cuyo **último** vínculo fue revocado por el dueño: se quita ese equipo del LevoPrint (efecto inmediato).
   - RPC ausente (404 / PGRST202) → reintento en 10 min. **Nunca se escribe el token ni el cifrado en el log.**
3. **Navegador**: consulta `<pfx>_lp_vinculo_recoger {token, id}` cada 4 s, hasta 100 s →
   `{ok:true, estado:'PEDIDO'}` (aún no) · `{ok:true, estado:'LISTO', cifrado, vence, agente}` (**una sola vez**: la nube borra el
   cifrado al entregarlo) · `{ok:false, error:'VENCIDO'|'NO_EXISTE'|'REEMPLAZADO'|'REVOCADO'|'ERROR'}`.
   Descifra, guarda `{base, token, vence, activo:true, origen:'auto'}` en `lpLocal` y prueba `/v1/estado`.
4. **Revocar**: el dueño, con `<pfx>_lp_vinculos {token, revocar?:ref}` (lista los vínculos y, con `revocar`, marca el último
   de esa ref como REVOCADO; en el siguiente latido el LevoPrint quita el equipo). También sigue «Quitar» en la ventana de
   la PC y en la sección Técnico.

Cambios del QA de seguridad (28-nov, GO con cambios):
- **MEDIO-1:** si el dueño revocó el equipo, una sesión creada **antes** de la revocación recibe `VINCULO_REVOCADO` (una
  sesión nueva, aprobada otra vez por la caja, sí puede). `revocados` = refs cuya última revocación es posterior a su
  última entrega a ese agente: un pedido rechazado o vencido no la «olvida».
- **MEDIO-2:** el token que llega por la nube **vence a las 24 h y no se renueva con el uso** (el del PIN sigue con 90
  días renovables). El front pide otro solo, 3 h antes de que venza (`porRenovar`, revisión cada 30 min en
  `LevoPrintVincular`). En el servidor `:9120`, un token de la nube **exige `Origin`** (la app en un navegador siempre lo
  manda en un pedido entre sitios): sin `Origin` → `403 ORIGEN_REQUERIDO`. El del PIN no lo exige (compatibilidad LP-O02).
- **BAJO-1:** el pedido queda atado a la **sesión** que lo creó: solo esa sesión lo reemplaza y lo recoge (otra sesión con
  el mismo device no). Tope de 6 por hora por equipo **y** por sesión.
- **BAJO-2:** con 50 equipos, se libera el que lleva más tiempo sin usarse, **nunca** un técnico vigente ni uno usado en
  las últimas 24 h; si no hay a quién, el nuevo se rechaza con `DEMASIADOS_EQUIPOS` (PIN o entrega de la nube).
- **BAJO-3:** el token técnico **solo** abre `/v1/tecnico/*` (y `/v1/hola`): `/v1/estado`, `/v1/diario`, `/v1/prueba` e
  `/v1/imprimir` → `403 TOKEN_TECNICO`. `quitar_equipo` quita sin más otro equipo técnico; un equipo de la caja o del
  mozo (PIN o nube) solo con `{confirmar:true}` (si no, `409 CONFIRMAR`). La pantalla del ERP lo manda tras su modal.
- **Re-QA (29-nov, GO):**
  - **Sin hueco al renovar:** al llegar el token nuevo de un equipo (misma ref), LevoPrint conserva el anterior hasta que
    se use el nuevo o 10 min, lo que pase primero (`gracia`). Revocar quita los dos al instante.
  - **Token del PIN: 30 días sin uso** (antes 90), renovables con cada uso: quien imprime a diario no lo nota y un equipo
    perdido deja de servir en un mes. No rompe LP-O02: el front toma el `vence` de `/v1/emparejar` y, vencido, pide PIN.
    Pregunta LP-F2-Q3 en PREGUNTAS_LUIS.
  - **`Origin` obligatorio es defensa en profundidad, no un control de acceso:** un programa fuera del navegador puede
    inventar la cabecera. Lo que protege es el token (secreto, 24 h, revocable) y que solo se acepten IP de la red del
    local; `Origin` solo corta el reuso torpe de un token copiado fuera de la app.
  - **`{confirmar:true}` en `quitar_equipo` es anti-error, no un control:** cualquier técnico con su token puede mandarlo.
    Sirve para que un toque suelto en la pantalla técnica no deje a la caja sin imprimir.
- **Re-QA 3 (29-nov, GO):** si el cifrado del token nuevo falla, LevoPrint quita el nuevo y el anterior **recupera su
  vencimiento y sale de gracia** (mismo patrón que «lleno»), en exe y APK.
  **Riesgo conocido (BAJO-2):** revocar en la app tarda en llegar a LevoPrint lo que tarda su siguiente latido con
  internet (≤ 60 s por app con «Imprimir sin internet» encendido). Si la PC del local está **sin internet**, un token
  revocado sigue sirviendo hasta que vuelva la red o venza (24 h los de la nube). Para cortarlo ya: «Quitar» en la
  ventana de la PC o en la sección Técnico.
- **BAJO-6 (pendiente, LP-F2-M8 💡):** un equipo falso en la LAN podría hacerse pasar por LevoPrint ante el front. Mitigado
  hoy porque el front solo manda su token a las IP que publicó el agente real en la nube y el token sirve solo en ese
  LevoPrint. Reto firmado en `/v1/hola` (HMAC con un secreto compartido por el latido) para la próxima tanda.

Reglas de la nube (`lp_vinculo`):
- `ref` = 16 hex de sha256(empresa:device de la sesión). Pedir otro desde la misma sesión deja el anterior REEMPLAZADO
  (sin cifrado) y el LevoPrint reemplaza el token de esa ref.
- `expira` = 10 min: un PEDIDO o ENTREGADO sin recoger pasa a VENCIDO y se borra su cifrado.
- Tope: 6 pedidos por hora por equipo y por sesión, y 30 PEDIDO vivos por agente.
- El cifrado solo se entrega a la **misma sesión** que lo pidió (misma empresa, misma `ref` y mismo token de sesión).
- Filas de más de 120 días se borran en el latido del agente.

### 12.2 M2 · Pantalla del mozo y del cajero

Componente del núcleo `core/front/components/LevoPrintVincular.vue`: indicador (verde «Imprime sin internet», gris
«Solo por internet», ámbar «Imprimiendo por internet» cuando M7 está saltando la LAN) y botón de respaldo
«Vincular con LevoPrint» (abre el PIN de siempre). Al montarse, `refrescarDesdeNube()` y `vincularSolo()` en segundo
plano (sin bloquear la pantalla). Va en las pantallas del mozo y de la caja de KOMO, KIPU y KUTI.

### 12.3 M3 · Reencontrar la impresora por su huella

- **.exe**: la huella es la **MAC** de la tabla ARP de Windows (`arp -a`). Se aprende cuando un papel sale bien por red
  (como mucho cada 10 min por impresora) y al buscar impresoras. Archivo `levoprint-huellas.json`
  (`{v:1, porDestino:{"ip:puerto":{mac, ts}}, movidas:{"ipVieja:puerto":{ip, puerto, mac, ts}}}`).
- Cuando un papel **no sale porque la impresora no contesta** (conexión rechazada o sin respuesta **antes** de mandar
  un byte; nunca en un DUDOSO), y esa IP tiene huella: barrido del puerto 9100 en la red + ARP; si la misma MAC aparece
  en otra IP con el 9100 abierto, se anota la **movida** y el papel se reintenta **una vez** en la IP nueva. Como mucho
  un barrido cada 2 min por impresora. Funciona sin internet.
- Con internet, la ruta de la estación se corrige en la nube con `<pfx>_agente_estacion_elegir` (red, IP nueva); la
  movida local vale hasta que la nube trae la IP nueva (o 30 días).
- **APK**: Android 10+ no deja leer la MAC de otros equipos. Huella = nombre DNS/mDNS de la impresora (resolución inversa)
  y, si contesta, fabricante/modelo/serie por `GS I` (solo al asignar y en Técnico). Sin huella no hay M3 en esa impresora.

### 12.4 M4 + M6 · Sección «Técnico» y pantalla técnica del ERP

- **Ventana de la PC / pantalla del APK**: sección «Técnico» escondida (se abre tocando 5 veces la versión). Tiene:
  rutas de cada estación (con su huella y si se movió), buscar impresoras, papel de prueba a un destino, identificar
  impresora y cambiar su IP, y **«Emparejar técnico»** (PIN de 3 min igual que el normal, pero el token sale con
  `tecnico:true` y **vence a las 8 h**, sin renovarse).
- **Rutas del servidor `:9120`** (Bearer del token técnico; un token normal recibe `403 SOLO_TECNICO`):

| Ruta | Cuerpo | Respuesta |
|---|---|---|
| `GET /v1/tecnico/estado` | — | `{ok, version, equipo, plataforma:'exe'|'apk', ips, estaciones:[{id, nombre, app, transporte, destino:{ip?, puerto?, usbId?, btMac?}, huella:{mac?, nombre?, modelo?}|null, movida:{desde, ip, puerto}|null, listo}], equipos:[{id, nombre, origen, tecnico, visto, vence}]}` |
| `POST /v1/tecnico/buscar` | — | `{ok, impresoras:[{transporte, ref, nombre, huella?}]}` (búsqueda completa: puede tardar ~10 s) |
| `POST /v1/tecnico/prueba` | `{ref:'ip:puerto'}` o `{estacion, app?}` | `{ok}` · `{ok:false, error:'IMPRESORA_NO_RESPONDE'|'DESTINO_INVALIDO'}` |
| `POST /v1/tecnico/identificar` | `{ip}` | `{ok, ip, marca:'epson'|'star'|'xprinter'|'generica'|'desconocida', modelo?, web?:'http://ip/', huella?, herramienta:'WEB'|'NINGUNA'}` |
| `POST /v1/tecnico/cambiar_ip` | `{ip, nueva, mascara?, puerta?}` | ver abajo |
| `POST /v1/tecnico/quitar_equipo` | `{id, confirmar?}` | `{ok}` · `409 CONFIRMAR` si es un equipo de caja/mozo sin `confirmar:true` · `404 NO_EXISTE` |

- **`cambiar_ip` (M4, base segura):** valida que `ip` y `nueva` sean IPv4 privadas de la **misma red** que este equipo,
  que `nueva` no sea la de este equipo ni `.0`/`.255`, y que **nadie conteste** en `nueva` (9100 cerrado y sin entrada ARP).
  Errores: `IP_INVALIDA`, `OTRA_RED`, `IP_OCUPADA`, `IMPRESORA_NO_RESPONDE`. Hoy **ninguna marca tiene comando
  automático verificado**: responde `{ok:false, error:'MARCA_SIN_HERRAMIENTA', marca, web, pasos:[...]}` con la guía
  por marca (página web de la impresora, o la herramienta del fabricante). Los comandos por marca (chinas/Xprinter,
  luego Epson y Star) se agregan **solo después de probarlos con la impresora real** (pendiente, `docs/GUIA_TECNICA_RED.md`).
- **ERP** (levo-erp, pantalla «Técnico · LevoPrint»): se escribe la IP del LevoPrint y el PIN técnico; el token técnico
  vive solo en la memoria de la pestaña (`sessionStorage`). Usa las rutas de arriba con `targetAddressSpace:'local'`.
  CORS: `https://*.levodev.app` ya está permitido.

### 12.5 M7 · Con datos móviles, saltar la LAN 60 s

En `imprimir()` (`core/front/lib/impresora.js`): si el pedido a la LAN falla **por red** (`SIN_LAN` o `TIEMPO_AGOTADO`,
no un error HTTP del agente), durante 60 s los papeles van **directo a la nube** (sin esperar los 6 s) y en segundo
plano se prueba `/v1/hola` con tope de 800 ms cada 15 s: si contesta, se vuelve a la LAN antes. Con
`navigator.connection.type === 'cellular'` se salta la LAN desde el primer papel. `lpLocal.porInternet` = true mientras
se salta (lo muestra `LevoPrintVincular.vue`). Un TICKET que se manda directo a la nube en ese lapso no queda dudoso.
