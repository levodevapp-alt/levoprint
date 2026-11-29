// ============================================================
// LevoPrint · [LP-F2-M4] herramienta para cambiar la IP de la impresora (BASE SEGURA)
// ------------------------------------------------------------
// No hay un estandar entre marcas para cambiar la IP de una ticketera. Esta
// base hace lo que es seguro sin haberlo probado con cada impresora real:
//   · identificar(ip): mira la pagina web de la impresora (GET http://ip/, 2 s)
//     y adivina la marca por el titulo o la cabecera Server (epson, star,
//     xprinter, generica). Sirve para darle al tecnico el link y los pasos.
//   · validarCambio(): IPs privadas de la MISMA red que este equipo, que la
//     nueva no sea la de este equipo ni .0/.255, y que NADIE conteste en ella
//     (9100 cerrado y sin entrada ARP).
//   · cambiarIp(): hoy NINGUNA marca tiene comando automatico verificado: se
//     responde MARCA_SIN_HERRAMIENTA con los pasos por marca. El punto de
//     extension es DRIVERS: un driver nuevo (chinas/Xprinter, luego Epson y
//     Star) entra SOLO despues de probarlo con la impresora real
//     (docs/GUIA_TECNICA_RED.md, «Pendiente con hardware»).
// Nunca se manda un byte a la impresora desde aqui (ni el cambio de IP, ni
// un comando de prueba): solo un GET a su pagina web.
// Contrato: docs/F2_IMPRESION_LOCAL.md §12.4.
// ============================================================
'use strict';
const http = require('http');

const IP = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$/;
const aNum = (ip) => String(ip).split('.').reduce((a, b) => a * 256 + (parseInt(b, 10) || 0), 0);
function esPrivada(ip) {
  if (!IP.test(String(ip || ''))) return false;
  const n = aNum(ip);
  return (n >>> 24) === 10 || (n >>> 20) === ((172 * 256 + 16) >>> 4) || (n >>> 16) === 192 * 256 + 168;
}

// Marca por lo que dice la pagina web de la impresora (titulo, cabecera Server o cuerpo).
const MARCAS = [
  { marca: 'epson', re: /epson|tm-?[tmlhpu]\d|epsonnet/i },
  { marca: 'star', re: /star micronics|\btsp\s?\d|\bstar\b.*(print|tsp|mc-?print)|mc-?print/i },
  { marca: 'xprinter', re: /xprinter|\bxp-?[a-z]?\d{2,}/i },
  { marca: 'generica', re: /pos[- ]?printer|thermal|receipt|printer server|print server|gprinter|hprt|rongta|3nstar|zjiang|\bzj-?\d/i },
];
function marcaDe(texto) {
  for (const m of MARCAS) if (m.re.test(String(texto || ''))) return m.marca;
  return 'desconocida';
}
function modeloDe(texto) {
  const t = String(texto || '');
  const m = t.match(/\b(TM-[A-Z0-9]+(?:[ -][A-Z0-9]+)?|TSP\s?\d{3}[A-Z]*|mC-Print\d|XP-[A-Z]?\d{2,}[A-Z]*)\b/i);
  return m ? m[1].slice(0, 40) : null;
}

// Pasos por marca para el tecnico (sin comando automatico).
const PASOS = {
  epson: [
    'Abre la página web de la impresora (link de arriba) desde un equipo en la misma red.',
    'Entra a Configuración de red / TCP/IP (usuario y clave de fábrica: ver la hoja de estado que imprime al encender con FEED).',
    'Elige IP manual (o deja DHCP y reserva la IP en el router por su MAC) y guarda; la impresora se reinicia.',
    'Si no hay página web: usa EpsonNet Config o Epson TM Utility desde una PC con Windows.',
  ],
  star: [
    'Abre la página web de la impresora (link de arriba) desde un equipo en la misma red.',
    'Inicia sesión (de fábrica suele ser root / public) y entra a Network Configuration → TCP/IP.',
    'Pon la IP nueva y guarda con «Save → Configuration printing»; la impresora se reinicia.',
  ],
  xprinter: [
    'Imprime la hoja de estado: apagada, mantén FEED y enciéndela; ahí sale la IP actual.',
    'Si tiene página web (link de arriba), cambia la IP ahí. Si no, usa la herramienta del fabricante en una PC con Windows en la misma red.',
    'Lo más seguro: deja la impresora en DHCP y reserva su IP en el router por su MAC (ver la guía técnica de red).',
  ],
  generica: [
    'Imprime la hoja de estado (FEED al encender) para ver la IP, la máscara y la MAC.',
    'Si tiene página web (link de arriba), cambia la IP ahí; si no, usa la herramienta del fabricante en Windows.',
    'Lo más seguro: DHCP con reserva por MAC en el router (ver la guía técnica de red).',
  ],
  desconocida: [
    'Imprime la hoja de estado (FEED al encender) para ver la IP, la máscara y la MAC.',
    'Busca la marca y el modelo en la etiqueta de abajo de la impresora.',
    'Lo más seguro: DHCP con reserva por MAC en el router (ver la guía técnica de red).',
  ],
};

// [LP-F2-M4] Drivers verificados con hardware: hoy NINGUNO. Forma: { marca: { cambiarIp: async ({ip, nueva, mascara, puerta}) => {ok} } }.
const DRIVERS = {};

function pedirWeb(ip, ms) {
  return new Promise((resolve) => {
    let listo = false;
    const fin = (v) => { if (!listo) { listo = true; resolve(v); } };
    const req = http.get({ host: ip, port: 80, path: '/', timeout: ms, headers: { 'User-Agent': 'LevoPrint' } }, (res) => {
      let txt = '';
      res.setEncoding('latin1');
      res.on('data', (c) => { if (txt.length < 32768) txt += c; });
      res.on('end', () => fin({ ok: true, status: res.statusCode, server: String(res.headers.server || ''), www: String(res.headers['www-authenticate'] || ''), cuerpo: txt }));
      res.on('error', () => fin({ ok: false }));
    });
    req.on('timeout', () => { req.destroy(); fin({ ok: false }); });
    req.on('error', () => fin({ ok: false }));
  });
}

// op = { web?(ip, ms) (pruebas), huella?(ip) -> {mac}|null }
async function identificar(ip, op) {
  const o = op || {};
  if (!esPrivada(ip)) return { ok: false, status: 400, error: 'IP_INVALIDA' };
  const r = await (o.web || pedirWeb)(ip, 2000);
  const huella = o.huella ? o.huella(ip) : null;
  if (!r || !r.ok) return { ok: true, ip, marca: 'desconocida', modelo: null, web: null, huella, herramienta: 'NINGUNA' };
  const titulo = ((String(r.cuerpo || '').match(/<title[^>]*>([^<]{0,200})<\/title>/i) || [])[1] || '').trim();
  const texto = [titulo, r.server, r.www, String(r.cuerpo || '').slice(0, 4000)].join(' ');
  const marca = marcaDe(texto);
  return { ok: true, ip, marca, modelo: modeloDe(texto), web: 'http://' + ip + '/', huella, herramienta: DRIVERS[marca] ? 'AUTOMATICA' : 'WEB' };
}

// redes = [{address, netmask}] de este equipo. op = { sondear(ip, puerto), enArp(ip) -> bool }
async function validarCambio(b, redes, op) {
  const ip = String((b && b.ip) || ''), nueva = String((b && b.nueva) || '');
  if (!esPrivada(ip) || !esPrivada(nueva) || ip === nueva) return { ok: false, status: 400, error: 'IP_INVALIDA', mensaje: 'Escribe dos IP distintas de la red del local (192.168.x.x, 10.x.x.x o 172.16–31.x.x).' };
  if (b.mascara != null && b.mascara !== '' && !IP.test(String(b.mascara))) return { ok: false, status: 400, error: 'IP_INVALIDA', mensaje: 'La máscara no es válida.' };
  if (b.puerta != null && b.puerta !== '' && !esPrivada(b.puerta)) return { ok: false, status: 400, error: 'IP_INVALIDA', mensaje: 'La puerta de enlace no es válida.' };
  const propia = (redes || []).find((r) => {
    const m = aNum(r.netmask || '255.255.255.0');
    return ((aNum(r.address) & m) >>> 0) === ((aNum(ip) & m) >>> 0) && ((aNum(r.address) & m) >>> 0) === ((aNum(nueva) & m) >>> 0);
  });
  if (!propia) return { ok: false, status: 400, error: 'OTRA_RED', mensaje: 'Las dos IP tienen que estar en la misma red que este equipo.' };
  const m = aNum(propia.netmask || '255.255.255.0');
  const host = (aNum(nueva) & ~m) >>> 0, todos = (~m) >>> 0;
  if (nueva === propia.address || host === 0 || host === todos) return { ok: false, status: 400, error: 'IP_INVALIDA', mensaje: 'Esa IP no se puede usar (es la de este equipo o la de la red).' };
  if (!(await op.sondear(ip, 9100))) return { ok: false, status: 502, error: 'IMPRESORA_NO_RESPONDE', mensaje: 'La impresora no contesta en ' + ip + ':9100.' };
  if ((await op.sondear(nueva, 9100)) || (op.enArp && (await op.enArp(nueva)))) return { ok: false, status: 409, error: 'IP_OCUPADA', mensaje: 'Otro equipo ya usa ' + nueva + '. Elige otra IP libre (fuera del rango del DHCP del router).' };
  return { ok: true };
}

async function cambiarIp(b, redes, op) {
  const v = await validarCambio(b, redes, op);
  if (!v.ok) return v;
  const id = await identificar(b.ip, op);
  const marca = (id && id.marca) || 'desconocida';
  const d = DRIVERS[marca];
  if (!d) {
    return { ok: false, status: 409, error: 'MARCA_SIN_HERRAMIENTA', marca, modelo: (id && id.modelo) || null, web: (id && id.web) || null, pasos: PASOS[marca] || PASOS.desconocida,
      mensaje: 'LevoPrint todavía no cambia la IP de esta marca por sí solo. Sigue los pasos.' };
  }
  return d.cambiarIp(b);
}

module.exports = { identificar, validarCambio, cambiarIp, marcaDe, modeloDe, esPrivada, PASOS, DRIVERS };
