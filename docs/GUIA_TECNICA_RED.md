# LevoPrint · Guía técnica de instalación de red (LP-F2-M5)

Para el técnico que instala impresoras de red en un local. Objetivo: que **la impresora y el equipo con LevoPrint
nunca cambien de IP**, para que la caja y el mozo impriman siempre (con y sin internet).

> LevoPrint 1.18 (.exe) ya **reencuentra sola** una impresora de red que cambió de IP (busca su MAC en la red, M3).
> Es un respaldo: lo correcto sigue siendo dejar las IP fijas con esta guía.

## 1. Antes de empezar

- Acceso al router del local (usuario y clave de administración). Si el router es del operador (Movistar, Claro,
  Win, Entel…), la clave suele estar en la etiqueta de abajo; si la cambiaron, pídela al dueño.
- La **hoja de estado** de cada impresora: apagada, mantener **FEED** apretado y encenderla. Ahí salen su **IP**,
  su **máscara**, su **puerta de enlace** y su **MAC** (dirección física, 12 caracteres tipo `00:11:62:AB:CD:EF`).
- Saber el rango del DHCP del router (p. ej. `192.168.1.2` a `192.168.1.100`): está en la página del router,
  sección LAN o DHCP.

## 2. La impresora: DHCP + reserva por MAC (lo recomendado)

1. Deja la impresora en **DHCP** (de fábrica casi todas vienen así; si no, ver §5).
2. En el router: **LAN → DHCP → Reserva de direcciones** (también se llama «IP estática», «Address Reservation» o
   «DHCP binding»). Agrega la **MAC** de la impresora y una IP **dentro** del rango de la red, p. ej. `192.168.1.200`.
3. Apaga y prende la impresora. Imprime de nuevo la hoja de estado: tiene que decir la IP reservada.
4. Anota en la etiqueta de la impresora: «IP 192.168.1.200 · reservada en el router».

Ventaja: si cambian el router, la impresora sigue funcionando por DHCP (con otra IP) y LevoPrint la reencuentra por
su MAC; luego se vuelve a hacer la reserva.

## 3. Alternativa: IP fija en la impresora

Solo si el router no permite reservas:
- Pon la IP **fuera** del rango del DHCP (si el DHCP reparte `.2` a `.100`, usa `.200` en adelante), con la misma
  máscara (`255.255.255.0`) y la puerta de enlace del router.
- Nunca una IP que ya usa otro equipo: en LevoPrint, sección **Técnico** → «Identificar» y «Cambiar IP» revisan que
  nadie conteste en esa IP.

## 4. El equipo con LevoPrint también va con IP reservada

La caja y el mozo encuentran a LevoPrint por la red del local (`http://<IP del equipo>:9120`). Si esa IP cambia,
la app la vuelve a aprender sola cuando hay internet, pero **sin internet** necesita la de siempre.
- PC con Windows: reserva su IP en el router por su MAC (en la PC: `ipconfig /all` → «Dirección física» del
  adaptador de red que usa).
- Tablet Android con el APK: Ajustes → Wi-Fi → la red → **Privacidad: usar MAC del dispositivo** (no la aleatoria),
  y reserva esa MAC en el router.
- La red Wi-Fi o cable del local en Windows debe estar como **Privada** (si no, el firewall cierra el puerto 9120;
  ver `docs/LP_O02_IMPRESION_LAN.md` §4).

## 5. Varias impresoras iguales que traen la misma IP de fábrica

Muchas ticketeras (Xprinter, genéricas, algunas Epson con interfaz de red) vienen con la **misma IP fija**
(p. ej. `192.168.1.87` o `192.168.123.100`). Dos iguales en la misma red chocan y ninguna imprime bien.
1. Conecta **una sola** a la red.
2. Cámbiale la IP (ver §6) a una libre (o pásala a DHCP y resérvala, §2).
3. Imprime su hoja de estado para confirmar. Recién entonces conecta la siguiente y repite.
4. Si la IP de fábrica es de otra red (p. ej. `192.168.123.x` y el local es `192.168.1.x`), la PC no la ve: pon a
   la PC por un momento una IP de esa red (Panel de control → Adaptador → IPv4 manual, p. ej. `192.168.123.10`),
   cambia la impresora y devuelve la PC a DHCP.

## 6. Cómo cambiar la IP de la impresora

LevoPrint tiene la herramienta en la sección **Técnico** (ventana de la PC: tocar 5 veces la versión del pie; o la
pantalla «Técnico · LevoPrint» del ERP, emparejada con el PIN técnico de 8 h):
- **Identificar**: dice la marca y el modelo (por la página web de la impresora) y da el link a esa página.
- **Cambiar IP**: valida que las dos IP sean de la misma red que el equipo y que la nueva esté libre.
  **Hoy ninguna marca cambia sola**: LevoPrint muestra los pasos para esa marca. Por marca:
  - **Epson** (TM-T20, TM-T88, TM-m30…): página web de la impresora → Configuración de red → TCP/IP; o
    EpsonNet Config / Epson TM Utility en una PC con Windows.
  - **Star** (TSP100/143, mC-Print): página web → Network Configuration → TCP/IP (de fábrica suele ser
    `root` / `public`) → guardar con «Save → Configuration printing».
  - **Xprinter y genéricas chinas**: si tienen página web, ahí; si no, la herramienta del fabricante en Windows
    (la que viene en el CD o en la web de la marca). Lo más simple: dejarla en DHCP y reservarla (§2).

**Pendiente con hardware (M4):** que LevoPrint cambie la IP solo, por marca (primero chinas/Xprinter, luego Epson y
Star). Cada comando se agrega a `agente/lib/tecnico.js` (`DRIVERS`) y al APK **solo después de probarlo con la
impresora real**: un comando mal mandado puede dejar la impresora fuera de la red hasta resetearla de fábrica.

## 7. Verificar al terminar

1. En LevoPrint → **Técnico**: cada estación con su ruta, «Lista», y su **MAC** anotada (huella).
2. **Papel de prueba** a cada impresora.
3. Desde la app (caja y un mozo): una comanda de prueba por cada estación.
4. Con el internet del router desconectado (Wi-Fi encendida): otra comanda desde el mozo → sale **una** vez.
   Al volver internet **no** se repite.
5. Apaga y prende el router: espera 2 minutos y repite la prueba. Todo debe seguir saliendo sin tocar nada.
