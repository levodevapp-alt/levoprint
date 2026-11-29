// ============================================================
// LevoPrint · [LP-F2-M3] reencontrar la impresora por su HUELLA (MAC)
// ------------------------------------------------------------
// Problema: la impresora de red esta en DHCP, el router le cambia la IP y la
// estacion deja de imprimir hasta que alguien la vuelve a elegir.
// En Windows la huella es la MAC de la tabla ARP (`arp -a`): queda anotada
// cuando un papel sale bien por red (como mucho cada 10 min por impresora) y
// al buscar impresoras. Si un papel NO sale porque la IP no contesta (antes
// de mandar un byte; nunca en un DUDOSO), se barre el 9100 de la red, se lee
// ARP y, si la MISMA MAC aparece en otra IP con el 9100 abierto, se anota la
// MOVIDA (ipVieja -> ipNueva) y el papel se reintenta una vez ahi. Como mucho
// un barrido cada 2 min por impresora. Funciona sin internet. Con internet,
// index.js corrige la ruta en la nube (agente_estacion_elegir); la movida
// local vale hasta que la nube trae la IP nueva o pasan 30 dias.
// Archivo: levoprint-huellas.json
//   {v:1, porDestino:{"ip:puerto":{mac, ts}}, movidas:{"ipVieja:puerto":{ip, puerto, mac, ts}}}
// Contrato: docs/F2_IMPRESION_LOCAL.md §12.3.
// ============================================================
'use strict';
const fs = require('fs');

const APRENDER_CADA_MS = 10 * 60000;
const BARRIDO_CADA_MS = 2 * 60000;
const VIDA_MOVIDA_MS = 30 * 86400000;
const VIDA_HUELLA_MS = 180 * 86400000;
const MAX_ENTRADAS = 200;
const MAC = /^([0-9a-f]{2}:){5}[0-9a-f]{2}$/;
const IP = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/;

// "00-1A-2B-3C-4D-5E" / "00:1a:2b:3c:4d:5e" -> "00:1a:2b:3c:4d:5e". Difusion, multicast y ceros fuera.
function normalizarMac(t) {
  const s = String(t || '').trim().toLowerCase().replace(/-/g, ':');
  if (!MAC.test(s)) return null;
  if (s === 'ff:ff:ff:ff:ff:ff' || s === '00:00:00:00:00:00') return null;
  if (parseInt(s.slice(0, 2), 16) & 1) return null;   // multicast (01:00:5e:…)
  return s;
}

// Salida de `arp -a` (Windows en español o inglés; tambien la de Linux/mac `arp -an`) -> Map ip -> mac.
function leerTablaArp(texto) {
  const out = new Map();
  for (const linea of String(texto || '').split(/\r?\n/)) {
    const ip = (linea.match(/\b(\d{1,3}(?:\.\d{1,3}){3})\b/) || [])[1];
    const mac = normalizarMac((linea.match(/\b([0-9a-f]{2}(?:[-:][0-9a-f]{2}){5})\b/i) || [])[1]);
    if (!ip || !mac || !IP.test(ip)) continue;
    if (!out.has(ip)) out.set(ip, mac);
  }
  return out;
}

const clave = (ip, puerto) => String(ip) + ':' + (parseInt(puerto, 10) || 9100);

class Huellas {
  // op = { archivo, ahora(), leerArp(): Promise<string>, barrer(): Promise<[ip]>, sondear(ip, puerto): Promise<bool>, log?() }
  constructor(op) {
    this.op = op;
    this.ahora = op.ahora || (() => Date.now());
    this.porDestino = {};
    this.movidas = {};
    this.ultimoBarrido = new Map();   // mac -> ts
    this.aprendidoTs = new Map();     // clave -> ts (en memoria)
    this.enCurso = new Map();         // clave -> promesa (un barrido a la vez por impresora)
    try {
      const j = JSON.parse(fs.readFileSync(op.archivo, 'utf8'));
      if (j && j.v === 1) {
        for (const [k, x] of Object.entries(j.porDestino || {})) if (x && normalizarMac(x.mac)) this.porDestino[k] = { mac: normalizarMac(x.mac), ts: Number(x.ts) || 0 };
        for (const [k, x] of Object.entries(j.movidas || {})) if (x && IP.test(String(x.ip)) && normalizarMac(x.mac)) this.movidas[k] = { ip: x.ip, puerto: parseInt(x.puerto, 10) || 9100, mac: normalizarMac(x.mac), ts: Number(x.ts) || 0 };
      }
    } catch { /* primera vez o archivo roto */ }
    this.purgar();
  }

  purgar() {
    const ahora = this.ahora();
    for (const [k, x] of Object.entries(this.movidas)) if (!(ahora - x.ts < VIDA_MOVIDA_MS)) delete this.movidas[k];
    for (const [k, x] of Object.entries(this.porDestino)) if (!(ahora - x.ts < VIDA_HUELLA_MS)) delete this.porDestino[k];
    const claves = Object.keys(this.porDestino);
    if (claves.length > MAX_ENTRADAS) {
      claves.sort((a, b) => this.porDestino[a].ts - this.porDestino[b].ts).slice(0, claves.length - MAX_ENTRADAS).forEach((k) => delete this.porDestino[k]);
    }
  }

  guardar() {
    try {
      const tmp = this.op.archivo + '.tmp';
      const fd = fs.openSync(tmp, 'w');
      try { fs.writeSync(fd, JSON.stringify({ v: 1, porDestino: this.porDestino, movidas: this.movidas })); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
      fs.renameSync(tmp, this.op.archivo);
    } catch { /* solo lectura: queda en memoria */ }
  }

  huellaDe(ip, puerto) { return this.porDestino[clave(ip, puerto)] || null; }

  // Destino a usar para una IP de la nube: la movida si la hay (null = la misma).
  movidaDe(ip, puerto) {
    const m = this.movidas[clave(ip, puerto)];
    if (!m) return null;
    if (!(this.ahora() - m.ts < VIDA_MOVIDA_MS)) { delete this.movidas[clave(ip, puerto)]; return null; }
    return m;
  }

  // La nube ya trae la IP nueva para esa impresora: la movida local sobra.
  olvidarMovida(ip, puerto) {
    if (this.movidas[clave(ip, puerto)]) { delete this.movidas[clave(ip, puerto)]; this.guardar(); }
  }

  // Tras un papel que salio bien por red: anota la MAC (como mucho cada 10 min por impresora).
  async aprender(ip, puerto, forzar) {
    const k = clave(ip, puerto);
    const ahora = this.ahora();
    if (!forzar && ahora - (this.aprendidoTs.get(k) || 0) < APRENDER_CADA_MS) return this.huellaDe(ip, puerto);
    this.aprendidoTs.set(k, ahora);
    let tabla;
    try { tabla = leerTablaArp(await this.op.leerArp()); } catch { return this.huellaDe(ip, puerto); }
    const mac = tabla.get(String(ip));
    if (!mac) return this.huellaDe(ip, puerto);
    const previa = this.porDestino[k];
    this.porDestino[k] = { mac, ts: ahora };
    // Otra impresora ocupa ahora esa IP: la huella vieja ya no vale para esa IP.
    if (!previa || previa.mac !== mac || ahora - previa.ts > APRENDER_CADA_MS) this.guardar();
    return this.porDestino[k];
  }

  // Tras la busqueda de impresoras (ips con el 9100 abierto): una sola lectura de ARP para todas.
  async aprenderVarias(ips, puerto) {
    let tabla;
    try { tabla = leerTablaArp(await this.op.leerArp()); } catch { return 0; }
    let n = 0;
    const ahora = this.ahora();
    for (const ip of ips || []) {
      const mac = tabla.get(String(ip));
      if (!mac) continue;
      this.porDestino[clave(ip, puerto)] = { mac, ts: ahora };
      this.aprendidoTs.set(clave(ip, puerto), ahora);
      n++;
    }
    if (n) { this.purgar(); this.guardar(); }
    return n;
  }

  // La IP no contesta: ¿la misma MAC esta en otra IP con el 9100 abierto? -> {ip, puerto, mac} o null.
  // Un barrido a la vez por impresora y como mucho uno cada 2 min por MAC.
  reencontrar(ip, puerto) {
    const k = clave(ip, puerto);
    if (this.enCurso.has(k)) return this.enCurso.get(k);
    const p = this.reencontrarUno(ip, parseInt(puerto, 10) || 9100).finally(() => this.enCurso.delete(k));
    this.enCurso.set(k, p);
    return p;
  }

  async reencontrarUno(ip, puerto) {
    const h = this.huellaDe(ip, puerto);
    if (!h) return null;
    const ahora = this.ahora();
    if (ahora - (this.ultimoBarrido.get(h.mac) || 0) < BARRIDO_CADA_MS) return null;
    this.ultimoBarrido.set(h.mac, ahora);
    let abiertas;
    try { abiertas = await this.op.barrer(); } catch { return null; }
    let tabla;
    try { tabla = leerTablaArp(await this.op.leerArp()); } catch { return null; }
    for (const otra of abiertas || []) {
      if (otra === String(ip) || tabla.get(otra) !== h.mac) continue;
      // Doble chequeo: que siga contestando en el puerto de la impresora.
      if (!(await this.op.sondear(otra, puerto))) continue;
      const m = { ip: otra, puerto, mac: h.mac, ts: this.ahora() };
      this.movidas[clave(ip, puerto)] = m;
      this.porDestino[clave(otra, puerto)] = { mac: h.mac, ts: this.ahora() };
      this.guardar();
      if (this.op.log) this.op.log('[huella] la impresora ' + h.mac + ' paso de ' + ip + ' a ' + otra + ' (puerto ' + puerto + ').');
      return m;
    }
    return null;
  }

  // Para la seccion Tecnico.
  resumen() { return { porDestino: { ...this.porDestino }, movidas: { ...this.movidas } }; }
}

module.exports = { Huellas, leerTablaArp, normalizarMac, APRENDER_CADA_MS, BARRIDO_CADA_MS, VIDA_MOVIDA_MS };
