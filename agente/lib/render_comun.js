// GENERADO por render_comun/sincronizar.mjs desde render_comun/render.mjs (= levodev-modules core/print/render.mjs).
// NO editar: se reescribe al sincronizar y empaquetar.mjs no arma el .exe si no cuadra con el hash.
// sha256 de render.mjs (LF): f6d448d1d2500025474248e677c7d3f85d43699e3d4b60ec43a5b0a74baa7002
'use strict'
// @ts-nocheck
// ============================================================
// LevoDev · RENDER ESC/POS COMÚN de LevoPrint (F5, 4-nov-2026) — UNA fuente para KOMO, KIPU y KUTI
// ------------------------------------------------------------
// Superconjunto de los render de las Edges komo-print / kipu-print (familia «pos») y kuti-print (familia «kuti»):
// cada papel sale BYTE A BYTE igual que en la Edge de su app (fixtures en core/print/fixtures/*.json + .hex,
// npm run ensayo:print-render). Lo que una Edge no sabía dibujar ahora lo dibujan todas (COMANDA, PRECUENTA, CIERRE,
// TURNO); lo que sí sabía no cambia. Las diferencias reales van por familia:
//   pos  : sello REIMPRESION / ATRASADA, fila sin recorte, montos sin
//          || 0, CPE con nombre recortado, «SON:» con céntimos por resta, CARTA_QR «catalogo», PRUEBA sin estación.
//   kuti : sello COPIA (copia|reimpresion),
//          fila que recorta la izquierda, listas con tope de 500, «SON:» en céntimos enteros, CARTA_QR «carta de
//          servicios», PRUEBA con la estación.
// [LP-U1R · 25-nov] Al día con lo vivo: «ICBPER (bolsas)» del CPE (KS-09), leyenda «Medios de pago: al contar la caja»
// con montosOcultos (caja_captor_comun, TICKET y CPE) y el ticket de turno de vendedor de KIPU (VEN-KIPU F1). Las 5
// apps (KAMA y KAWA, familia pos). 90 fixtures = Edges VIVAS byte a byte.
// [FORMATO B · 24-dic, Luis] El TICKET es UNO para las 5 apps y sigue la plantilla de docs/ESTANDAR_PAPELES.md: los mismos bloques y textos
// que lib/papelTermico.js › termicoBloques (npm run ensayo:papel-rollo lo compara renglón por renglón). Los MONTOS salen siempre de lo que
// mandó el cobro (items, total, pagos, propinas). Quién es el negocio, el número, la fecha y el cliente vienen en payload.papel (módulo
// papel_rollo); sin esa clave el papel sale igual, con lo que haya. Los LevoPrint anteriores no la leen: siguen con su formato.
// Miles con coma en todo monto que escribe este archivo (S/ 1,234.50); el QR, el hash y el monto en letras del CPE no cambian.
// Puro (sin Deno ni red, solo node:buffer): lo usan la Edge generada (módulo levoprint_edge → supabase/functions/
// <prefijo>-print/render.ts, copia exacta de este archivo) y las pruebas con Node. El agente .exe copiará esta
// fuente con verificación de hash (pendiente, agente B).
// Uso: const r = crearRender({ app: 'KOMO' }); r.render(tipo, payload, ancho, imagen) → string latin1;
//      r.renderBase64(…) → base64 (lo que no cabe en latin1 sale «?»).
// LevoDev
// ============================================================
const { Buffer } = require('buffer')

const ESC = '\x1b'; const GS = '\x1d'
const CMD = {
  init: ESC + '@',
  centro: ESC + 'a\x01',
  izq: ESC + 'a\x00',
  negritaOn: ESC + 'E\x01',
  negritaOff: ESC + 'E\x00',
  grande: GS + '!\x11',
  normal: GS + '!\x00',
  enorme: GS + '!\x22',
  corte: '\n\n\n' + GS + 'V\x00'
}
const LEMA = 'Tu negocio, inteligente y bajo control.'
// Isotipo D2 Yupana 64x64 en 1 bit (tools/marca/isotipo_termico.mjs): GS v 0 m=0, 8 bytes x 64 filas.
const ISOTIPO_B64 = 'P/+AAAAAD8B//8AAAAB/8P//4AAAAP/4///gAAAB//z//+AAAAH//v//4AAAA//+///gAAAD/////+AAAAf/////4AAAB//////gAAAH/////+AAAAf/////4AAAB//////gAAAD//7//+AAAAP//v//4AAAAf/+///gAAAB//z//+AAAAD/+H//wAAAAD/gP/+AAAAAD4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAH//wAAAAAAA///gAAAAAAD//+AAAAAAAP//4AAAAAAA///gAAAAAAD//+AAAAAAAP//4AAAAAAA///gAAAAAAD//+AAAAAAAP//4AAAAAAA///gAAAAAAD//+AAAAAAAP//4AAAAAAA///gAAAAAAD//+AAAAAAAP//4AAAAAAA///gAAAAAAB//8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/+A//8B//x//8H//4P//v//4f//h//////h//+H/////+H//4f/////4f//h//////h//+H/////+H//4f/////4f//h//////h//+H/////+H//4f/////4f//h//////h//+H/////+H//4f/////4f//h//////h//+H/////+H//4f//3//wf//g//+P/+A//8B//w='
const isotipoEscPos = () => ESC + 'J\x08' + GS + 'v0\x00\x08\x00\x40\x00' + Buffer.from(ISOTIPO_B64, 'base64').toString('binary') + ESC + 'J\x06'
const MAX_FILAS = 500

// Lo más que guarda un QR (versión 40). Uno mayor no se puede leer, y desde 65 533 bytes desborda su contador de largo: lo que sobra
// llegaría a la impresora como órdenes. No se dibuja; el resto del papel sale igual.
const MAX_QR = 2953
function qrEscPos (texto, tam = 5) {
  const data = Buffer.from(String(texto || ''), 'utf8')
  if (data.length > MAX_QR) return ''
  const len = data.length + 3
  const pL = String.fromCharCode(len & 0xff); const pH = String.fromCharCode((len >> 8) & 0xff)
  return GS + '(k\x04\x00\x31\x41\x32\x00' +
    GS + '(k\x03\x00\x31\x43' + String.fromCharCode(tam) +
    GS + '(k\x03\x00\x31\x45\x31' +
    GS + '(k' + pL + pH + '\x31\x50\x30' + data.toString('binary') +
    GS + '(k\x03\x00\x31\x51\x30'
}
const fmtCant = (n) => (Number(n) % 1 === 0 ? String(Number(n)) : Number(n).toFixed(3))
// '1234.50' → '1,234.50' (solo cómo se escribe; el número ya viene redondeado)
const miles = (s) => { const [e, d] = s.split('.'); return /^-?\d+$/.test(e) ? e.replace(/\B(?=(\d{3})+$)/g, ',') + (d === undefined ? '' : '.' + d) : s }
// Redondeo a 2 decimales como la base (numeric, mitad hacia afuera): 1.5 x 0.35 = 0.525 → 0.53. Texto sin separador.
function dos (v) {
  const a = Math.abs(v)
  if (!(a < 1e13)) return v.toFixed(2)
  const [e, f] = a.toFixed(8).split('.'); const cent = Number(e + f.slice(0, 2)) + (f[2] >= '5' ? 1 : 0)
  const t = String(cent).padStart(3, '0')
  return (v < 0 && cent > 0 ? '-' : '') + t.slice(0, -2) + '.' + t.slice(-2)
}
// ¿El precio es de verdad un precio (dos decimales)? KIPU manda importe / cantidad en la línea cobrada a un decimal: eso no se escribe.
const aCentimos = (n) => { const v = Number(n) * 100; return Number.isFinite(v) && Math.abs(v - Math.round(v)) < 1e-6 }
const cantidad = (n) => { const v = Number(n); return Number.isFinite(v) ? String(Math.round(v * 1000) / 1000) : '0' }
const limpio = (v) => (typeof v === 'string' || typeof v === 'number' ? String(v).trim() : '')
const obj = (v) => (v && typeof v === 'object' && !Array.isArray(v) ? v : {})
// KUTI manda el medio ya escrito («Yape», «En mano»): aquí se dice como en el papel digital y en los botones de cobro.
const MEDIO = { EFECTIVO: 'Efectivo', VIRTUAL: 'Yape/Plin', YAPE: 'Yape/Plin', PLIN: 'Yape/Plin', TARJETA: 'Tarjeta', CREDITO: 'Credito (fiado)', DIRECTA: 'Directa', 'EN MANO': 'Directa' }
const ORIGEN = { DIRECTO: 'Venta directa', TURNO: 'Turno', ALQUILER: 'Alquiler de silla' }
function medioPago (m) { const t = limpio(m); const k = t.toUpperCase(); return MEDIO[k] || (k ? (t === k ? k.charAt(0) + k.slice(1).toLowerCase() : t) : '-') }
// '2026-12-24' → '24/12/2026'
const fechaPapel = (v) => { const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(limpio(v)); return m ? m[3] + '/' + m[2] + '/' + m[1] : limpio(v) }
// [TERMICA-TILDES · 16-dic] La impresora no recibe tabla de letras (ESC t): con la de fábrica (PC437 en la mayoría) una
// Í o una Ñ en latin1 salen como otro signo. La CABECERA GRANDE (nombre del negocio) y el negocio del CIERRE van en
// mayúsculas sin tilde: Á→A … Ñ→N, Ç→C (la Ü también). Desde la tanda 3D todo el papel va sin tildes (abajo).
const SIN_TILDE = { 'Á': 'A', 'À': 'A', 'Â': 'A', 'Ä': 'A', 'Ã': 'A', 'É': 'E', 'È': 'E', 'Ê': 'E', 'Ë': 'E', 'Í': 'I', 'Ì': 'I', 'Î': 'I', 'Ï': 'I', 'Ó': 'O', 'Ò': 'O', 'Ô': 'O', 'Ö': 'O', 'Õ': 'O', 'Ú': 'U', 'Ù': 'U', 'Û': 'U', 'Ü': 'U', 'Ñ': 'N', 'Ç': 'C' }
const mayus = (s) => s.toUpperCase().replace(/[ÁÀÂÄÃÉÈÊËÍÌÎÏÓÒÔÖÕÚÙÛÜÑÇ]/g, (x) => SIN_TILDE[x]).replace(/[^\x00-\xff]/g, '?')
// [TERMICA-TILDES completo · 16-dic, Luis T3C-1 (a)] TODO el papel térmico sin tildes: cada texto del payload (ítems,
// cliente, razón social, notas, mozo, local…) pasa a ASCII ANTES de dibujar, una letra por otra (á→a, Ñ→N, ¿→?, º→o,
// «»→", —→-, espacios raros → espacio): mismo largo, mismos cortes de línea, mismos montos. NO se tocan qr, hash ni url
// (el QR y el hash del CPE salen idénticos; la url se imprime en ASCII pero el QR lleva la original). Lo que no tiene
// equivalente sale «?» como antes. El XML, el PDF y el hash del CPE no pasan por aquí: no cambian.
// Tabla única (DE[i] → A[i]); el port Kotlin de LevoPrint (RenderComun.kt) lleva LAS MISMAS dos cadenas.
const TILDES_DE = 'ÀÁÂÃÄÅÆÇÈÉÊËÌÍÎÏÐÑÒÓÔÕÖ×ØÙÚÛÜÝßàáâãäåæçèéêëìíîïðñòóôõö÷øùúûüýÿ\u00a0¡¢£¥¦§¨©ª«¬\u00ad®¯°±²³´µ¶·¸¹º»¿ŒœŠšŽžŸʼ‘’‚‛′“”„‟″‐‑‒–—―−…•\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000\ufeff'
const TILDES_A = 'AAAAAAACEEEEIIIIDNOOOOOxOUUUUYsaaaaaaaceeeeiiiidnooooo/ouuuuyy !cLY|S"Ca"--R-o+23\'uP.,1o"?OoSsZzY\'\'\'\'\'\'"""""-------..                  '
// [ORDENES · 25-dic] Un texto nunca lleva órdenes a la impresora: todo carácter de control (menor que 0x20, y el 0x7F) sale como un espacio.
const TILDE_MAPA = new Map([...TILDES_DE].map((c, i) => [c, TILDES_A[i]]))
function aAscii (s) {
  const t = String(s).normalize('NFC')
  let o = ''
  for (let i = 0; i < t.length; i++) {
    const c = t.charCodeAt(i)
    if (c < 0x20 || c === 0x7f) o += ' '
    else if (c < 0x80) o += t[i]
    else if (c >= 0x300 && c <= 0x36f) continue // marca suelta (tilde que no se pudo componer): se cae
    else {
      // fuera de la tabla: la letra base si la descomposición empieza por una letra ASCII (ẽ→e, Ō→O); si no, «?»
      const m = TILDE_MAPA.get(t[i]); const b = m ? 0 : t[i].normalize('NFD').charCodeAt(0)
      o += m || (b > 0x20 && b < 0x7f ? String.fromCharCode(b) : '?')
    }
  }
  return o
}
const INTACTOS = new Set(['qr', 'hash', 'url'])
// Únicos textos que llegan ya partidos en renglones (CARTA_QR: guía y rótulo de KIPU, datos para pagar): conservan su salto de línea.
const RENGLONES = new Set(['titulo', 'sub'])
const porRenglon = (s) => s.split(/\r\n|\r|\n/).map(aAscii).join('\n')
function sinTildes (v, k) {
  if (typeof v === 'string') return INTACTOS.has(k) ? v : RENGLONES.has(k) ? porRenglon(v) : aAscii(v)
  if (Array.isArray(v)) return v.map((x) => sinTildes(x))
  if (v && typeof v === 'object') { const o = {}; for (const [kk, x] of Object.entries(v)) o[kk] = sinTildes(x, kk); return o }
  return v
}

const U_ = ['', 'UNO', 'DOS', 'TRES', 'CUATRO', 'CINCO', 'SEIS', 'SIETE', 'OCHO', 'NUEVE', 'DIEZ', 'ONCE', 'DOCE', 'TRECE', 'CATORCE', 'QUINCE', 'DIECISEIS', 'DIECISIETE', 'DIECIOCHO', 'DIECINUEVE', 'VEINTE']
const D_ = ['', '', '', 'TREINTA', 'CUARENTA', 'CINCUENTA', 'SESENTA', 'SETENTA', 'OCHENTA', 'NOVENTA']
const C_ = ['', 'CIENTO', 'DOSCIENTOS', 'TRESCIENTOS', 'CUATROCIENTOS', 'QUINIENTOS', 'SEISCIENTOS', 'SETECIENTOS', 'OCHOCIENTOS', 'NOVECIENTOS']
function centenas (n) {
  if (n === 100) return 'CIEN'
  let t = ''; const c = Math.floor(n / 100); const r = n % 100; if (c) t += C_[c] + ' '
  if (r <= 20) t += U_[r]; else { const d = Math.floor(r / 10); const u = r % 10; if (d === 2) t += (u ? 'VEINTI' + U_[u] : 'VEINTE'); else t += D_[d] + (u ? ' Y ' + U_[u] : '') }
  return t.trim()
}
function seccion (n) {
  let t = ''; const mill = Math.floor(n / 1000000); n %= 1000000
  if (mill) t += (mill === 1 ? 'UN MILLON ' : centenas(mill) + ' MILLONES ')
  const mil = Math.floor(n / 1000); n %= 1000
  if (mil) t += (mil === 1 ? 'MIL ' : centenas(mil) + ' MIL ')
  if (n) t += centenas(n)
  return t.trim() || 'CERO'
}
function denomCpe (tipo) {
  const t = String(tipo || '').toUpperCase()
  if (t.includes('FACTURA')) return 'FACTURA ELECTRONICA'
  if (t.includes('BOLETA')) return 'BOLETA DE VENTA ELECTRONICA'
  if (t.includes('CREDITO')) return 'NOTA DE CREDITO ELECTRONICA'
  if (t.includes('DEBITO')) return 'NOTA DE DEBITO ELECTRONICA'
  return t || 'COMPROBANTE'
}
function envolver (texto, ancho) {
  ancho = Math.max(1, ancho)
  const out = []
  let l = ''
  for (let w of String(texto ?? '').split(/\s+/).filter(Boolean)) {
    while (w.length > ancho) { if (l) { out.push(l); l = '' } out.push(w.slice(0, ancho)); w = w.slice(ancho) }
    if (!w) continue
    if (!l) l = w
    else if (l.length + 1 + w.length <= ancho) l += ' ' + w
    else { out.push(l); l = w }
  }
  if (l) out.push(l)
  return out
}

function crearRender ({ app } = {}) {
  const APP = String(app || '').toUpperCase()
  if (!/^[A-Z]{2,12}$/.test(APP)) throw new Error('crearRender: app inválida')
  const KUTI = APP === 'KUTI'
  let ANCHO = 48
  let IMAGEN = true
  const linea = (c = '-') => c.repeat(ANCHO) + '\n'
  // pos: sin recorte · kuti: la izquierda se recorta, el monto nunca
  const fila = (izq, der) => {
    const d = KUTI ? String(der ?? '') : String(der)
    let i = KUTI ? String(izq ?? '') : String(izq)
    if (KUTI && i.length + d.length + 1 > ANCHO) i = i.slice(0, Math.max(0, ANCHO - d.length - 1))
    const esp = Math.max(1, ANCHO - i.length - d.length)
    return i + ' '.repeat(esp) + d + '\n'
  }
  const money = (n) => 'S/ ' + miles((KUTI ? Number(n || 0) : Number(n)).toFixed(2))
  // [LP-U1R · QA BAJO-3] TOTAL ausente o inválido (null, '', texto, NaN, Infinity): «--» en vez de «S/ NaN» (o de un
  // «S/ 0.00» que parece real) y el CPE omite «SON:». «—» no cabe en latin1 (saldría «?»): se usa «--».
  const totalOk = (x) => (typeof x === 'number' && Number.isFinite(x)) || (typeof x === 'string' && x.trim() !== '' && Number.isFinite(Number(x)))
  const montoTotal = (x) => (totalOk(x) ? money(x) : '--')
  // [LP-U1R · QA BAJO-2] Copia a ciegas: con montosOcultos NO sale ningún pago ni propina aunque el payload los traiga
  // (defensa en profundidad: el servidor ya los manda vacíos).
  const pagosDe = (pl) => (pl.montosOcultos ? [] : lista(pl.pagos))
  const lista = (x) => (KUTI ? (Array.isArray(x) ? x.slice(0, MAX_FILAS) : []) : (x || []))
  function numeroALetras (num) {
    if (KUTI) {
      const cent = Math.round(Number(num || 0) * 100)
      return seccion(Math.floor(cent / 100)) + ' CON ' + String(cent % 100).padStart(2, '0') + '/100 SOLES'
    }
    const e = Math.floor(Number(num || 0)); const cent = Math.round((Number(num || 0) - e) * 100)
    return seccion(e) + ' CON ' + String(cent).padStart(2, '0') + '/100 SOLES'
  }
  function pieMarca (ancho, imagen = true) {
    const lema = ancho >= 40 ? LEMA + '\n' : 'Tu negocio, inteligente\ny bajo control.\n'
    const quien = 'Hecho con ' + APP + ' - levodev.app'
    return (imagen ? isotipoEscPos() : '') + (quien.length > ancho ? quien.replace(' - ', '\n') : quien) + '\n' + lema
  }
  const firma = (pl) => CMD.centro + '\x1b\x21\x00' + pieMarca(ANCHO, IMAGEN && !(pl && pl.sinImagen))
  function negocioGrande (nombre) {
    const mitad = Math.floor(ANCHO / 2)
    let out = ''; let l = ''
    const sale = (s) => { out += CMD.negritaOn + (s.length <= mitad ? CMD.grande : '') + s + '\n' + CMD.normal + CMD.negritaOff }
    for (const w of mayus(String(nombre ?? '')).split(/\s+/).filter(Boolean)) {
      if (w.length > mitad) { if (l) { sale(l); l = '' } for (let i = 0; i < w.length; i += Math.max(1, ANCHO)) sale(w.slice(i, i + ANCHO)); continue }
      if (l && l.length + 1 + w.length <= mitad) l += ' ' + w; else { if (l) sale(l); l = w }
    }
    if (l) sale(l)
    return out
  }

  // ---- COMANDA (cocina/estación, sin marca) ----
  const alto = GS + '!\x01'
  function renderComanda (pl) {
    let t = CMD.init + CMD.centro
    t += pl.correccion ? CMD.negritaOn + CMD.grande + '*** CORRECCION ***\n' + CMD.normal + CMD.negritaOff : CMD.negritaOn + 'COMANDA\n' + CMD.negritaOff
    const mesa = 'MESA ' + (pl.mesa || '-')
    t += CMD.negritaOn + (mesa.length * 3 <= ANCHO ? GS + '!\x22' : mesa.length * 2 <= ANCHO ? CMD.grande : '') + mesa + '\n' + CMD.normal + CMD.negritaOff
    t += CMD.izq + linea('=')
    t += CMD.negritaOn + fila('Mozo: ' + (pl.mozo || '-'), pl.hora || '') + CMD.negritaOff
    if (pl.ronda) t += fila('Ronda ' + pl.ronda, '')
    t += linea('=')
    if (pl.mensaje) t += CMD.negritaOn + CMD.grande + pl.mensaje + '\n' + CMD.normal + CMD.negritaOff + linea()
    for (const it of lista(pl.items)) {
      const cab = fmtCant(it.cantidad) + ' x '
      const ls = envolver(it.nombre, Math.max(8, ANCHO - cab.length));
      (ls.length ? ls : ['(sin nombre)']).forEach((l, i) => {
        t += CMD.negritaOn + alto + (i === 0 ? cab : ' '.repeat(cab.length)) + l + '\n' + CMD.normal + CMD.negritaOff
      })
      if (it.nota) for (const l of envolver(it.nota, ANCHO - 6)) t += CMD.negritaOn + '   >> ' + l + CMD.negritaOff + '\n'
    }
    if (pl.nota) { t += linea(); for (const l of envolver('NOTA: ' + pl.nota, ANCHO)) t += CMD.negritaOn + l + CMD.negritaOff + '\n' }
    t += linea('=') + CMD.corte
    return t
  }
  function renderPrecuenta (pl) {
    // [PAPELES-ESTANDAR · 16-dic] La marca del cliente arriba, como el TICKET (KOMO ya manda negocio desde komo_ticket_negocio)
    let t = CMD.init + CMD.centro + (pl.negocio ? negocioGrande(pl.negocio) : '') + CMD.grande + 'PRECUENTA\n' + CMD.normal
    t += `MESA ${pl.mesa}\n`
    if (pl.cuenta && pl.cuenta.de) t += CMD.negritaOn + `CUENTA ${pl.cuenta.n} de ${pl.cuenta.de}\n` + CMD.negritaOff
    t += CMD.izq + linea('=')
    t += fila(`Mozo: ${pl.mozo || '-'}`, pl.hora || '')
    t += linea()
    for (const it of lista(pl.items)) t += fila(`${fmtCant(it.cantidad)} ${it.nombre}`.slice(0, ANCHO - 9), money(it.cantidad * it.precio))
    t += linea('=') + CMD.negritaOn + fila('TOTAL', montoTotal(pl.total)) + CMD.negritaOff
    t += linea('=') + CMD.centro
    if (pl.qr) t += qrEscPos(pl.qr) + '\n'
    t += 'NO ES COMPROBANTE DE PAGO\n' + firma(pl) + CMD.corte
    return t
  }
  function renderCartaQr (pl) {
    let t = CMD.init + CMD.centro + CMD.negritaOn + CMD.grande + (pl.titulo || '') + '\n' + CMD.normal + CMD.negritaOff
    t += '\x1b\x21\x00' + (pl.sub || (KUTI ? 'Escanea nuestra carta de servicios' : 'Escanea nuestro catalogo')) + '\n\n'
    if (pl.url) t += qrEscPos(pl.url, 8) + '\n'
    t += '\x1b\x21\x00' + (pl.url ? aAscii(pl.url) : '') + '\n'
    t += firma(pl) + CMD.corte
    return t
  }
  // ---- TICKET · formato B, uno para las 5 apps ----
  const negrita = (x) => CMD.negritaOn + x + CMD.negritaOff
  // renglones al centro (los centra la impresora) y de vuelta a la izquierda
  const centro = (texto, b) => { const x = envolver(texto, ANCHO).map((l) => l + '\n').join(''); return x ? CMD.centro + (b ? negrita(x) : x) + CMD.izq : '' }
  const doble = (x) => negrita(CMD.grande + x + '\n' + CMD.normal)
  // letra doble si entra en medio ancho; más largo, en negrita normal: nunca se corta un número
  const destacado = (texto) => { const x = envolver(texto, 1000).join(' '); return !x ? '' : x.length <= Math.floor(ANCHO / 2) ? CMD.centro + doble(x) + CMD.izq : centro(x, true) }
  // «izquierda ... derecha»: si no entra, la izquierda sigue en el renglón de abajo. Nada se recorta.
  const par = (izq, der, sangria = 0) => {
    const rs = envolver(izq, Math.max(8, ANCHO - der.length - 1 - sangria)); const m = ' '.repeat(sangria)
    return (rs.length ? rs : ['']).map((r, k) => (k ? m + r : m + r + ' '.repeat(Math.max(1, ANCHO - sangria - r.length - der.length)) + der) + '\n').join('')
  }
  // un dato: sin valor no sale; un valor largo baja completo a los renglones de abajo
  const dato = (izq, valor) => {
    const d = limpio(valor)
    if (!d) return ''
    if (d.length + 1 + Math.max(8, ...izq.split(/\s+/).map((x) => x.length)) <= ANCHO || izq.length + d.length + 1 <= ANCHO) return par(izq, d)
    return envolver(izq, ANCHO).map((l) => l + '\n').join('') + envolver(d, ANCHO - 2).map((l) => '  ' + l + '\n').join('')
  }
  function renderTicket (pl) {
    const d = obj(pl.papel); const e = obj(d.emisor); const cli = obj(d.cliente); const org = obj(d.origen)
    const alquiler = pl.refTipo === 'ALQUILER' || d.tipo === 'REGISTRO_ALQUILER'
    const filas = (v) => (Array.isArray(v) ? lista(v).map(obj) : [])
    // papel.sinPrecio: líneas (desde 0) cuyo precio no es el de la venta aunque caiga justo en dos decimales (5 huevos por 1.30 = 0.26)
    const sinPrecio = new Set(Array.isArray(d.sinPrecio) ? d.sinPrecio : [])
    const items = filas(pl.items).map((it, i) => ({ ...it, conPrecio: aCentimos(it.precio) && !sinPrecio.has(i) }))
    // 1 · la marca del cliente
    const nombre = limpio(pl.negocio) || limpio(e.nombre) || limpio(e.razonSocial)
    const razon = limpio(e.razonSocial); const local = limpio(obj(e.local).nombre) || limpio(pl.local)
    let t = CMD.init + CMD.centro + (nombre ? negocioGrande(nombre) : '') + CMD.izq
    if (razon && razon.toUpperCase() !== nombre.toUpperCase()) t += centro(razon)
    if (limpio(e.ruc)) t += centro('RUC ' + limpio(e.ruc))
    t += centro(limpio(e.direccion)) + (local ? centro('Local: ' + local) : '') + linea('=')
    // 2 · tipo, número, fecha y hora
    const nota = limpio(pl.nota); const esNumero = /^[A-Z0-9]{1,6}-\d+$/i.test(nota)
    const fh = limpio(pl.fecha).split(/\s+/)
    t += centro(alquiler ? 'REGISTRO DE ALQUILER' : 'NOTA DE VENTA', true) + destacado(esNumero ? nota : limpio(d.serieNumero))
    const fecha = fechaPapel(d.fecha) || (/^\d{2}\/\d{2}\/\d{4}$/.test(fh[0]) ? fh[0] : ''); const hora = limpio(d.hora) || limpio(pl.hora) || (fecha && fh[1]) || ''
    if (fecha || hora) t += par(fecha, hora)
    if (d.anulado === true) t += linea('*') + destacado('VENTA ANULADA') + linea('*')
    // 3 · la caja del rubro: la mesa en KOMO, quién atendió en KUTI
    const mesa = limpio(pl.mesa).replace(/^mesa\s+/i, ''); let ref = limpio(org.etiqueta)
    if (ref === '?') ref = ''
    if (mesa && !ref.includes(mesa)) ref = mesa
    const llevar = !mesa && org.tipo === 'LLEVAR'
    if (!ref) ref = ORIGEN[limpio(org.tipo).toUpperCase()] || ''
    const anotados = Array.isArray(d.atendio) ? d.atendio.map((a) => limpio(obj(a).nombre)).filter(Boolean) : []
    // KUTI manda «Caja» cuando no atendió nadie en particular
    const quienes = anotados.length ? anotados : (limpio(pl.vendedor) || limpio(pl.mozo)).split(/,\s*/).filter((x) => x && !(KUTI && x === 'Caja'))
    const todos = [...new Set([...quienes, ...items.map((it) => limpio(it.profesional))].filter(Boolean))]
    const cajaMesa = APP === 'KOMO' && !!ref; const cajaQuien = KUTI && !alquiler && todos.length === 1
    let b = ''
    if (cajaMesa) b += centro(llevar ? 'PEDIDO' : 'MESA', true) + destacado(ref.replace(/^mesa\s+/i, '').replace(/\s*\+\s*mesa\s+/gi, ' + ').toUpperCase())
    else if (cajaQuien) b += centro('TE ATENDIO', true) + destacado(todos[0].toUpperCase()) + centro(ref)
    // 4 · datos
    if (!cajaMesa && !cajaQuien) b += dato('Pedido', ref)
    if (!cajaQuien) b += dato('Atendio', quienes.join(', '))
    b += dato('Caja', d.cajero) + dato('Turno', pl.turno)
    const quien = limpio(pl.cliente) || (limpio(cli.nombre).toUpperCase() === 'CLIENTE VARIOS' ? '' : limpio(cli.nombre))
    b += dato('Cliente', quien)
    if (quien && limpio(cli.doc) && limpio(cli.doc) !== '0') b += dato('Documento', (limpio(cli.tipoDoc) || 'DOC') + ' ' + limpio(cli.doc))
    if (nota && !esNumero) b += dato('Nota', nota)
    // 5 · detalle
    t += linea() + b + (b ? linea() : '') + negrita(par('DETALLE', 'IMPORTE'))
    if (!items.length) t += envolver('(sin detalle de productos)', ANCHO).join('\n') + '\n'
    // Los descuentos (renglones en negativo que agrega el cobro) van en el resumen, bajo el subtotal, como en la plantilla.
    const resta = (it) => Number(it.precio) < 0 && Number(it.cantidad) === 1
    let cent = 0
    for (const it of items.filter((x) => !resta(x))) {
      cent += Math.round(Number(dos(Number(it.cantidad) * Number(it.precio) || 0)) * 100)
      const c = cantidad(it.cantidad); const bruto = Number(it.cantidad) * Number(it.precio)
      t += par(c + ' ' + (limpio(it.nombre) || 'Consumo'), Number.isFinite(bruto) ? miles(dos(bruto)) : '--')
      const notas = [c !== '1' && it.conPrecio ? c + ' x ' + money(it.precio) : '', limpio(it.profesional) && !cajaQuien ? 'con ' + limpio(it.profesional) : '', limpio(it.nota)]
      for (const x of notas) for (const l of envolver(x, ANCHO - 2)) t += '  ' + l + '\n'
    }
    const restas = items.filter(resta)
    if (restas.length) t += linea() + (items.length > restas.length ? dato('Subtotal', money(cent / 100)) : '') + restas.map((it) => dato(limpio(it.nombre) || 'Descuento', '-' + money(-Number(it.precio)))).join('')
    // 6 · total
    const total = montoTotal(pl.total); const medio = Math.floor(ANCHO / 2)
    t += linea('=')
    if (5 + total.length + 1 <= medio) t += doble('TOTAL' + ' '.repeat(medio - 5 - total.length) + total)
    else t += centro('TOTAL', true) + destacado(total)
    // 7 · pagos, avisos, leyenda y despedida
    if (Number(d.icbper) > 0) t += dato('Incluye ICBPER (bolsas)', money(d.icbper))
    // [komo_propina_ticket] KOMO: la propina de la venta, justo debajo del total y sin sumarse a él. «Pagado con propina» = los pagos + la
    // propina; con fiado no se escribe. Los comprobantes de SUNAT (renderCpe) no la llevan.
    const tip = pl.montosOcultos ? {} : obj(pl.propina); const pagos = pl.montosOcultos ? [] : filas(pl.pagos)
    const hayTip = totalOk(tip.monto) && Number(tip.monto) > 0
    if (hayTip) t += dato('Propina (' + medioPago(tip.medio) + ')', money(tip.monto))
    for (const p of pagos) { const m = medioPago(p.medio); t += dato(/^(credito|-)/i.test(m) ? m : 'Pago con ' + m, montoTotal(p.monto)) }
    if (hayTip && pagos.length && pagos.every((p) => totalOk(p.monto) && limpio(p.medio).toUpperCase() !== 'CREDITO')) {
      t += dato('Pagado con propina', money(pagos.reduce((s, p) => s + Math.round(Number(p.monto) * 100), Math.round(Number(tip.monto) * 100)) / 100))
    }
    if (pl.montosOcultos) t += centro('Medios de pago: al contar la caja')
    if (pl.respaldo && pl.avisoRespaldo) t += centro(limpio(pl.avisoRespaldo), true)
    const props = pl.montosOcultos ? [] : filas(pl.propinas)
    if (props.length) {
      t += linea() + negrita(envolver('PROPINAS (aparte del total)', ANCHO).map((l) => l + '\n').join(''))
      let suma = 0
      for (const p of props) { suma += Number(p.monto) || 0; t += dato((limpio(p.profesional) || 'Profesional') + ' - ' + medioPago(p.medio), montoTotal(p.monto)) }
      if (props.length > 1) t += negrita(dato('Total propinas', money(suma)))
    }
    t += linea('=') + centro(alquiler ? 'Registro interno - No es comprobante de pago' : 'NO ES COMPROBANTE DE PAGO', true)
    if (!alquiler && d.anulado !== true) t += centro('Gracias por su compra!')
    // 8 · la firma de LevoDev
    t += firma(pl) + CMD.corte
    return t
  }
  function renderCierre (pl) {
    let t = CMD.init + CMD.centro
    if (pl.negocio) t += CMD.negritaOn + mayus(String(pl.negocio)) + '\n' + CMD.negritaOff
    t += CMD.grande + 'CORTE DE CAJA\n' + CMD.normal + CMD.izq + linea('=')
    for (const l of lista(pl.lineas)) {
      if (l && l.sep) { t += linea(String(l.sep).slice(0, 1) || '-'); continue }
      const f = fila(l.izq, l.der)
      t += l.negrita ? CMD.negritaOn + f + CMD.negritaOff : f
    }
    t += linea('=') + CMD.centro + 'Impreso ' + (pl.hora || '') + '\n'
    t += firma(pl) + CMD.corte
    return t
  }
  function renderCpe (pl) {
    const e = pl.empresa || {}; const c = pl.cliente || {}; const tot = pl.totales || {}
    const numero = pl.serie + '-' + String(pl.numero).padStart(8, '0')
    let t = CMD.init + CMD.centro + CMD.negritaOn + (e.razonSocial || e.nombre || '') + '\n' + CMD.negritaOff
    if (e.ruc) t += 'RUC ' + e.ruc + '\n'
    if (e.direccion) t += e.direccion + '\n'
    t += linea('=') + CMD.negritaOn + denomCpe(pl.tipo) + '\n' + CMD.grande + numero + '\n' + CMD.normal + CMD.negritaOff
    if (pl.estado === 'STUB') t += '*** MODO PRACTICA - SIN VALOR ***\n'
    t += CMD.izq + linea('=')
    t += fila('Fecha: ' + (pl.fecha || ''), '')
    t += 'Cliente: ' + (c.nombre || 'CLIENTE VARIOS') + '\n'
    if (c.doc && c.doc !== '0') t += (c.tipoDoc || 'DOC') + ': ' + c.doc + '\n'
    if (c.direccion) t += c.direccion + '\n'
    t += linea()
    for (const it of pl.items || []) {
      const izq = fmtCant(it.cantidad) + ' ' + it.nombre
      t += fila(KUTI ? izq : izq.slice(0, ANCHO - 10), money(it.total))
    }
    t += linea()
    const n = (x) => Number(x || 0)
    if (n(tot.gravada) > 0) t += fila('OP. GRAVADA', money(tot.gravada))
    if (n(tot.exonerada) > 0) t += fila('OP. EXONERADA', money(tot.exonerada))
    if (n(tot.inafecta) > 0) t += fila('OP. INAFECTA', money(tot.inafecta))
    // [igv_regimen · 18-dic] La tasa la guarda el comprobante (totales.igvPct) solo si no es la general: sin el dato, 18 como siempre.
    if (n(tot.igv) > 0) t += fila('IGV ' + (n(tot.igvPct) || 18) + '%', money(tot.igv))
    // [KS-09 ICBPER · LP-R0 18-nov] Bolsas de plástico: el impuesto va aparte del IGV (RS 150-2019/SUNAT). Solo si viene;
    // misma línea que el agente .exe y el APK.
    if (n(tot.icbper) > 0) t += fila('ICBPER (bolsas)', money(tot.icbper))
    t += CMD.negritaOn + fila('TOTAL', montoTotal(pl.total)) + CMD.negritaOff
    // [LP-U1R · QA BAJO-3] sin un total válido no hay monto en letras que imprimir (vuelve a la izquierda igual)
    t += CMD.izq + (totalOk(pl.total) ? 'SON: ' + numeroALetras(pl.total) + '\n' : '')
    for (const p of (pl.montosOcultos ? [] : (pl.pagos || []))) t += fila('  ' + p.medio, money(p.monto))
    // [caja_captor_comun · KCAP-PRINT · 18-nov] Copia a ciegas de un comprobante ajeno: sin los medios de pago.
    if (pl.montosOcultos) t += 'Medios de pago: al contar la caja\n'
    t += linea('=') + CMD.centro
    if (pl.qr) t += qrEscPos(pl.qr) + '\n'
    if (pl.hash) t += 'Hash: ' + aAscii(pl.hash).slice(0, 28) + '\n'
    t += 'Representacion impresa del\ncomprobante electronico.\nConsulte en sunat.gob.pe\n'
    t += firma(pl) + CMD.corte
    return t
  }
  // ---- TURNO (cliente sin cita; KUTI O-23) ----
  function numeroTurno (pl) {
    const v = pl.definitivo ? pl.numero : (pl.provisional || pl.numero)
    return String(v ?? '').replace(/[^\x21-\x7e]/g, '').slice(0, Math.max(1, Math.floor(ANCHO / 3)))
  }
  function notasTurno (pl) {
    const n = []
    if (pl.definitivo) {
      const d = pl.delante == null || pl.delante === '' ? NaN : Number(pl.delante)
      if (d === 0) n.push('Es el siguiente en la cola.')
      else if (d === 1) n.push('Hay 1 persona delante.')
      else if (Number.isFinite(d) && d > 1) n.push('Hay ' + Math.floor(d) + ' personas delante.')
      n.push('Mira la pantalla de la sala: ahi sale tu numero cuando te toque.')
    } else {
      n.push('Numero provisional: se tomo sin internet.')
      n.push('Cuando vuelva la red recibes tu numero de la cola. En la pantalla de la sala lo veras junto a este, por ejemplo:')
      n.push('15 - ' + numeroTurno(pl) + ' (el 15 es un ejemplo)')
      n.push('No pierdes tu lugar: la cola va por la hora en que llegaste.')
    }
    return n
  }
  function renderTurno (pl) {
    let t = CMD.init + CMD.centro
    const neg = String(pl.negocio || ''); const loc = String(pl.local || '')
    if (neg) t += negocioGrande(neg)
    if (loc && loc !== neg) t += loc + '\n'
    t += CMD.negritaOn + 'TURNO SIN CITA' + '\n' + CMD.negritaOff + linea('=')
    t += (pl.definitivo ? 'Tu numero' : 'Tu numero provisional') + '\n'
    t += CMD.negritaOn + CMD.enorme + numeroTurno(pl) + '\n' + CMD.normal + CMD.negritaOff
    if (pl.nombre) t += String(pl.nombre).slice(0, ANCHO) + '\n'
    if (pl.con) t += ('Con ' + pl.con).slice(0, ANCHO) + '\n'
    if (pl.fecha || pl.hora) t += String(pl.fecha || pl.hora) + '\n'
    t += CMD.izq + linea()
    for (const n of notasTurno(pl)) for (const l of envolver(n, ANCHO)) t += l + '\n'
    t += linea('=')
    t += firma(pl) + CMD.corte
    return t
  }
  function renderBase (tipo, pl) {
    switch (tipo) {
      case 'COMANDA': return renderComanda(pl)
      case 'PRECUENTA': return renderPrecuenta(pl)
      case 'TICKET': return renderTicket(pl)
      case 'CIERRE': return renderCierre(pl)
      case 'CPE': return renderCpe(pl)
      case 'CARTA_QR': return renderCartaQr(pl)
      case 'TURNO': return renderTurno(pl)
      case 'PRUEBA': return CMD.init + CMD.centro + 'PRUEBA LEVOPRINT OK\n' + (KUTI && pl.estacion ? String(pl.estacion) + '\n' : '') + firma(pl) + CMD.corte
      default: return CMD.init + JSON.stringify(pl, null, 1) + CMD.corte
    }
  }
  // Copia de un papel que SÍ salió: sello arriba (nadie la toma por un pedido nuevo ni por un segundo cobro).
  function render (tipo, payload, ancho, imagen) {
    ANCHO = Math.min(80, Math.max(24, parseInt(String(ancho || '48'), 10) || 48))
    IMAGEN = imagen !== false
    const pl = sinTildes(payload || {})
    const t = renderBase(String(tipo || ''), pl)
    if (!t.startsWith(CMD.init)) return t
    if (KUTI) {
      if (!(pl.copia || pl.reimpresion)) return t
      let sello = CMD.centro + CMD.negritaOn + CMD.grande + '*** COPIA ***\n' + CMD.normal + CMD.negritaOff
      // [LP-ASIST-2 · 3-dic] El papel que salió por la impresora de RESPALDO (payload.respaldoDe, módulo lp_respaldo)
      // dice además «REIMPRESION», como en KOMO/KIPU: decisión literal de Luis (puede duplicarse si la principal revive).
      if (pl.respaldoDe) sello += CMD.negritaOn + '*** REIMPRESION ***\n' + CMD.negritaOff
      return CMD.init + sello + CMD.izq + t.slice(CMD.init.length)
    }
    if (!pl.reimpresion && !pl.atrasada) return t
    let sello = CMD.centro
    if (pl.atrasada) sello += CMD.negritaOn + CMD.grande + '*** ATRASADA ***\n' + CMD.normal + 'Pedido de las ' + (pl.hora || '?') + '\n' + CMD.negritaOff
    if (pl.reimpresion) sello += CMD.negritaOn + '*** REIMPRESION ***\n' + CMD.negritaOff
    return CMD.init + sello + CMD.izq + t.slice(CMD.init.length)
  }
  // Lo que no cabe en latin1 sale «?» en vez de truncarse al byte bajo.
  const renderBase64 = (tipo, payload, ancho, imagen) =>
    Buffer.from(render(tipo, payload, ancho, imagen).replace(/[^\x00-\xff]/g, '?'), 'binary').toString('base64')
  return { render, renderBase64, pieMarca }
}

const RENDER_SHA256 = 'f6d448d1d2500025474248e677c7d3f85d43699e3d4b60ec43a5b0a74baa7002'
module.exports = { crearRender, envolver, MAX_FILAS, RENDER_SHA256 }
