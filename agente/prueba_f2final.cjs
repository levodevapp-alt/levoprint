// ============================================================
// LevoPrint · pruebas de LP-F2-FINAL (M1 vincular sin PIN, M3 huella, M4 base y M6 Técnico)
// ------------------------------------------------------------
//   node agente/prueba_f2final.cjs        (va en `npm run prueba`)
// Sin dependencias, sin Supabase ni impresoras reales:
//   A) lib/emparejar.js    PIN técnico (8 h, sin renovar), PIN normal nunca técnico, agregarNube por ref
//                          (reemplaza, nunca técnico), quitarRef, lista con origen
//   B) lib/vinculosNube.js cifrado RSA-OAEP SHA-256 que DESCIFRA WebCrypto (lo mismo que el navegador),
//                          ciclo con nube falsa: entrega, llave mala sin token huérfano, revocados,
//                          entrega fallida, nada sensible en el log
//   C) lib/huella.js       tabla ARP (Windows es/en), aprender, movida al reencontrar la MAC, tope de
//                          barridos, persistencia, olvidar
//   D) lib/tecnico.js      marca por la web, validaciones de cambiar IP, MARCA_SIN_HERRAMIENTA con pasos
//   E) lib/servidorLan.js  /v1/tecnico/* solo con token técnico (403 SOLO_TECNICO), token técnico no imprime
// ============================================================
'use strict';
const fs = require('fs');
const os = require('os');
const path = require('path');
const net = require('net');
const http = require('http');
const crypto = require('crypto');
const { Emparejador, VIDA_TOKEN_MS, VIDA_TECNICO_MS, VIDA_NUBE_MS, MAX_EQUIPOS } = require('./lib/emparejar');
const { cicloVinculos, cifrarToken, llavePublica } = require('./lib/vinculosNube');
const { Huellas, leerTablaArp, normalizarMac } = require('./lib/huella');
const tecnico = require('./lib/tecnico');
const lanRed = require('./lib/servidorLan');

let fallas = 0, oks = 0;
const ok = (c, m, det) => {
  console.log((c ? 'OK    ' : 'FALLA ') + m + (c || det === undefined ? '' : '\n      ' + String(typeof det === 'string' ? det : JSON.stringify(det)).slice(0, 800)));
  if (c) oks++; else fallas++;
};
const tmpRaiz = fs.mkdtempSync(path.join(os.tmpdir(), 'levoprint-f2f-'));
const tmp = (n) => { const d = path.join(tmpRaiz, n); fs.mkdirSync(d, { recursive: true }); return d; };

function pedir(base, ruta, o) {
  o = o || {};
  const headers = Object.assign({}, o.headers || {});
  if (o.body !== undefined && !headers['Content-Type']) headers['Content-Type'] = 'application/json';
  if (o.token) headers.Authorization = 'Bearer ' + o.token;
  return new Promise((resolve) => {
    const u = new URL(base + ruta);
    const req = http.request({ host: u.hostname, port: u.port, path: u.pathname, method: o.method || (o.body !== undefined ? 'POST' : 'GET'), headers, agent: false }, (res) => {
      let d = ''; res.on('data', (c) => { d += c; }); res.on('end', () => { let j = null; try { j = JSON.parse(d); } catch { j = null; } resolve({ status: res.statusCode, json: j }); });
    });
    req.on('error', (e) => resolve({ status: 0, json: null, error: e.code }));
    if (o.body !== undefined) req.write(JSON.stringify(o.body));
    req.end();
  });
}
function puertoLibre() {
  return new Promise((resolve) => { const s = net.createServer(); s.listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => resolve(p)); }); });
}

const espera = (ms) => new Promise((r) => setTimeout(r, ms));
async function hasta(fn, ms) {
  const fin = Date.now() + ms;
  for (;;) { let v; try { v = await fn(); } catch { v = null; } if (v) return v; if (Date.now() > fin) return null; await espera(150); }
}
// Impresora falsa en 127.0.0.2 (la IP «nueva» que le dio el router). En 127.0.0.3 no hay nadie (la vieja).
async function pruebaMovida() {
  const { spawn } = require('child_process');
  const { crearMock } = require('./mock_rpc.cjs');
  const Pp = await puertoLibre();
  const recibido = [];
  const imp = net.createServer((c) => { const partes = []; c.on('data', (d) => partes.push(d)); c.on('end', () => { if (partes.length) recibido.push(Buffer.concat(partes).toString('latin1')); }); c.on('error', () => {}); });
  const escucha = await new Promise((r) => { imp.once('error', () => r(false)); imp.listen(Pp, '127.0.0.2', () => r(true)); });
  if (!escucha) { ok(true, 'esta PC no deja escuchar en 127.0.0.2: se salta la prueba del agente completo'); return; }
  const DEV = '55555555-5555-4555-8555-555555555555';
  const mock = await crearMock({ apps: { komo: {
    devices: [DEV], estaciones: [{ id: 'e1', nombre: 'Cocina' }],
    destinos: { e1: { transporte: 'red', ip: '127.0.0.3', puerto: Pp } },
  } } });
  const dir = tmp('agente-mov'), datos = path.join(dir, 'datos');
  fs.mkdirSync(datos, { recursive: true });
  fs.copyFileSync(path.join(__dirname, 'index.js'), path.join(dir, 'index.js'));
  fs.cpSync(path.join(__dirname, 'lib'), path.join(dir, 'lib'), { recursive: true });
  // La huella se aprendió cuando la impresora estaba en .3; ahora ARP la ve en .2.
  fs.writeFileSync(path.join(datos, 'levoprint-huellas.json'), JSON.stringify({ v: 1, porDestino: { ['127.0.0.3:' + Pp]: { mac: '00:11:22:33:44:55', ts: Date.now() } }, movidas: {} }));
  const arp = path.join(dir, 'arp.txt');
  fs.writeFileSync(arp, '  127.0.0.2             00-11-22-33-44-55     dinámico\r\n  127.0.0.9             66-77-88-99-aa-bb     dinámico\r\n');
  const gui = await puertoLibre();
  const env = Object.assign({}, process.env, {
    LEVO_URL: mock.url, LEVO_ANON: 'anon-de-prueba', LEVO_SINVENTANA: '1', LEVO_VINCULOS: 'komo:' + DEV,
    LEVO_PUERTO_GUI: String(gui), LEVO_DATOS_DIR: datos, LEVO_LOCK_DIR: path.join(dir, 'lock'),
    APPDATA: path.join(dir, 'appdata'), LOCALAPPDATA: path.join(dir, 'local'), LEVO_PRUEBA_CONFIG_MS: '1500',
    LEVO_BUSCAR_SUBRED: '127.0.0', LEVO_BUSCAR_PUERTO: String(Pp), LEVO_PRUEBA_ARP: arp,
    LEVO_PRUEBA_PS: path.join(__dirname, 'doble_powershell.cjs'), LP_DOBLE_SALIDA: path.join(dir, 'usb.jsonl'),
  });
  delete env.LEVO_LAN;
  const hijo = spawn(process.execPath, [path.join(dir, 'index.js')], { cwd: dir, env, windowsHide: true });
  const log = [];
  hijo.stdout.on('data', (d) => log.push(String(d))); hijo.stderr.on('data', (d) => log.push(String(d)));
  try {
    await hasta(() => mock.llamadas.some((l) => l.fn === 'agente_impresoras'), 15000);
    mock.estado.komo.jobs.push({ id: 501, estacion: 'e1', tipo: 'COMANDA', payload: { mesa: '5', items: [{ cantidad: 1, nombre: 'Ceviche' }] } });
    const m = await hasta(() => mock.estado.komo.marcados.find((x) => x.id === 501), 20000);
    ok(!!m && m.ok === true && recibido.some((t) => t.includes('MESA 5')), '[LP-F2-M3] la IP vieja no contesta: el papel sale en la IP nueva de la misma MAC', { m, log: log.join('').slice(-800) });
    const h = await hasta(() => { try { const j = JSON.parse(fs.readFileSync(path.join(datos, 'levoprint-huellas.json'), 'utf8')); return j.movidas['127.0.0.3:' + Pp] ? j : null; } catch { return null; } }, 3000);
    ok(!!h && h.movidas['127.0.0.3:' + Pp].ip === '127.0.0.2', '[LP-F2-M3] la movida queda en disco (sin internet sigue valiendo)', h);
    const el = await hasta(() => mock.estado.komo.elegidos.find((x) => x.estacion === 'e1' && x.ip === '127.0.0.2'), 15000);
    ok(!!el && el.transporte === 'red' && el.puerto === Pp, '[LP-F2-M3] con internet, la ruta de la estación se corrige en la nube', el);
    // La nube ya trae la IP nueva: la movida local se olvida y el siguiente papel va directo.
    const sinMovida = await hasta(() => { try { const j = JSON.parse(fs.readFileSync(path.join(datos, 'levoprint-huellas.json'), 'utf8')); return !j.movidas['127.0.0.3:' + Pp] ? j : null; } catch { return null; } }, 10000);
    ok(!!sinMovida, '[LP-F2-M3] con la ruta corregida en la nube, la movida local se borra');
    mock.estado.komo.jobs.push({ id: 502, estacion: 'e1', tipo: 'COMANDA', payload: { mesa: '6', items: [] } });
    const m2 = await hasta(() => mock.estado.komo.marcados.find((x) => x.id === 502), 15000);
    ok(!!m2 && m2.ok && recibido.some((t) => t.includes('MESA 6')), '[LP-F2-M3] el siguiente papel sale en la IP nueva');
  } finally {
    await new Promise((r) => { if (hijo.exitCode !== null) return r(); hijo.once('exit', () => r()); hijo.kill(); });
    imp.close(); await mock.close();
  }
}

(async () => {
  // ---------------------------------------------------------------- A) emparejar
  console.log('\n-- A) emparejar: técnico y nube --');
  let reloj = 1_000_000_000_000;
  const ahora = () => reloj;
  const archivoEq = path.join(tmp('eq'), 'eq.json');
  const em = new Emparejador(archivoEq, { ahora });
  const pinT = em.pedirPin({ tecnico: true });
  ok(pinT.ok && pinT.pin.tecnico === true, 'pedirPin({tecnico:true}) marca el PIN como técnico');
  const rt = em.intentar(pinT.pin.valor, 'ERP técnico', '192.168.1.5');
  ok(rt.ok && rt.tecnico === true && Date.parse(rt.vence) === reloj + VIDA_TECNICO_MS, 'el PIN técnico da token técnico que vence a las 8 h', rt);
  const eqT = em.validar(rt.token);
  ok(eqT && eqT.tecnico === true, 'validar() devuelve el equipo con tecnico:true');
  reloj += 2 * 3600000;
  em.validar(rt.token);
  ok(em.lista().find((x) => x.tecnico).vence === 1_000_000_000_000 + VIDA_TECNICO_MS, 'el token técnico NO se renueva con el uso');
  reloj = 1_000_000_000_000 + VIDA_TECNICO_MS + 1;
  ok(em.validar(rt.token) === null, 'a las 8 h el token técnico ya no sirve');
  reloj = 1_000_000_000_000;
  const pinN = em.pedirPin();
  const rn = em.intentar(pinN.pin.valor, 'Caja', '192.168.1.6');
  ok(rn.ok && !rn.tecnico && !em.validar(rn.token).tecnico && Date.parse(rn.vence) === reloj + VIDA_TOKEN_MS, 'un PIN normal nunca da token técnico (30 días renovables)');
  const ref = 'a1b2c3d4e5f60718';
  const n1 = em.agregarNube(ref, 'Mozo Juan');
  ok(n1 && n1.token && em.validar(n1.token) && em.validar(n1.token).origen === 'nube' && !em.validar(n1.token).tecnico, 'agregarNube crea un equipo de origen nube, nunca técnico');
  const n2 = em.agregarNube(ref, 'Mozo Juan');
  // [Re-QA BAJO-1] Renovar no deja hueco: el anterior sigue valiendo (gracia) hasta que se usa el nuevo o 10 min.
  ok(n2 && em.validar(n1.token) && em.validar(n1.token).gracia === true, 'misma ref: el token anterior sigue en gracia mientras no se use el nuevo');
  ok(em.validar(n2.token) && em.validar(n1.token) === null, 'al usarse el nuevo, el anterior deja de servir (uno por equipo)');
  {
    const g1 = em.agregarNube('9999999999999999', 'Gracia'), g2 = em.agregarNube('9999999999999999', 'Gracia');
    ok(!!em.validar(g1.token), 'gracia: el viejo vale apenas se entrega el nuevo');
    reloj += 10 * 60000 + 1;
    ok(em.validar(g1.token) === null && !!em.validar(g2.token), 'a los 10 min el viejo vence aunque el nuevo no se haya usado');
    const g3 = em.agregarNube('9999999999999999', 'Gracia');
    ok(!!em.validar(g2.token) && !!em.validar(g3.token), 'otra renovación: el último en uso queda en gracia, el nuevo vale');
    em.quitarRef('9999999999999999');
    ok(em.validar(g2.token) === null && em.validar(g3.token) === null, 'revocar quita también el que estaba en gracia');
    // [Re-QA2 BAJO-1] Cifrado fallido: se quita el nuevo y el anterior vuelve a su vencimiento, sin gracia.
    const d1 = em.agregarNube('8888888888888888', 'Deshacer');
    const venceD1 = em.lista().find((x) => x.nombre === 'Deshacer').vence;
    const d2 = em.agregarNube('8888888888888888', 'Deshacer');
    ok(em.validar(d1.token).gracia === true, 'antes de deshacer, el anterior está en gracia');
    em.deshacerNube(d2.equipo.id, '8888888888888888');
    const eqD1 = em.validar(d1.token);
    ok(em.validar(d2.token) === null && eqD1 && !eqD1.gracia && eqD1.vence === venceD1, 'deshacerNube: el nuevo se va y el anterior recupera su vence sin gracia');
    em.quitarRef('8888888888888888');
    reloj = 1_000_000_000_000;
  }
  ok(em.agregarNube('NO-ES-REF', 'x') === null && em.agregarNube('a1b2c3', 'x') === null, 'ref con forma inválida: no se crea nada');
  ok(em.lista().some((x) => x.origen === 'nube') && em.lista().some((x) => x.origen === 'pin'), 'lista() dice el origen de cada equipo');
  const em2 = new Emparejador(archivoEq, { ahora });
  ok(em2.validar(n2.token) && em2.validar(n2.token).origen === 'nube', 'el equipo de la nube sobrevive a reiniciar (solo el sha256 en disco)');
  ok(!fs.readFileSync(archivoEq, 'utf8').includes(n2.token), 'el token no está en el archivo');
  ok(em.quitarRef(ref) === true && em.validar(n2.token) === null, 'quitarRef (revocado por el dueño) lo deja fuera al toque');
  ok(em.quitarRef(ref) === false, 'quitarRef dos veces = nada');
  // [QA MEDIO-2] El token de la nube vence a las 24 h y no se renueva con el uso.
  const n3 = em.agregarNube('0f0f0f0f0f0f0f0f', 'Mozo 24h');
  ok(Date.parse(n3.vence) === reloj + VIDA_NUBE_MS, 'token de la nube: vence a las 24 h', n3.vence);
  reloj += 2 * 3600000; em.validar(n3.token);
  ok(em.lista().find((x) => x.nombre === 'Mozo 24h').vence === 1_000_000_000_000 + VIDA_NUBE_MS, 'el de la nube NO se renueva con el uso');
  reloj = 1_000_000_000_000 + VIDA_NUBE_MS + 1;
  ok(em.validar(n3.token) === null, 'a las 24 h el token de la nube ya no sirve');
  reloj = 1_000_000_000_000;
  // [QA BAJO-2] Lleno: no se expulsa a un técnico vigente ni a uno usado en 24 h; si no hay a quién, se rechaza.
  {
    let rl = 5_000_000_000_000;
    const emL = new Emparejador(path.join(tmp('lleno'), 'eq.json'), { ahora: () => rl });
    for (let i = 0; i < MAX_EQUIPOS; i++) emL.crearEquipo({ nombre: 'E' + i, origen: 'pin' });
    ok(emL.lista().length === MAX_EQUIPOS, 'lleno con ' + MAX_EQUIPOS);
    ok(emL.crearEquipo({ nombre: 'Nuevo', origen: 'pin' }) === null && emL.agregarNube('1234123412341234', 'x') === null, 'todos usados en 24 h: el nuevo se rechaza');
    const rp = emL.intentar(emL.pedirPin().pin.valor, 'Otro', '192.168.1.8');
    ok(rp.ok === false && rp.error === 'DEMASIADOS_EQUIPOS', 'PIN con el LevoPrint lleno → DEMASIADOS_EQUIPOS', rp);
    rl += 25 * 3600000;
    // Pasadas 24 h: entra un técnico (libera al más viejo) y luego otro equipo; el técnico vigente nunca sale.
    const tec = emL.intentar(emL.pedirPin({ tecnico: true }).pin.valor, 'Técnico', '192.168.1.9');
    ok(tec.ok === true, 'pasadas 24 h sin uso, un equipo viejo deja lugar');
    for (let i = 0; i < MAX_EQUIPOS; i++) emL.crearEquipo({ nombre: 'N' + i, origen: 'pin' });
    ok(!!emL.validar(tec.token) && emL.lista().some((x) => x.tecnico), 'al llenarse otra vez, el técnico vigente no se expulsa');
  }

  // ---------------------------------------------------------------- B) vinculos por la nube
  console.log('\n-- B) vincular sin PIN (cifrado de punta a punta) --');
  const subtle = crypto.webcrypto.subtle;
  // Igual que el navegador: RSA-OAEP 2048 / SHA-256, privada NO extraíble.
  const par = await subtle.generateKey({ name: 'RSA-OAEP', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' }, false, ['encrypt', 'decrypt']);
  const spki = Buffer.from(await subtle.exportKey('spki', par.publicKey)).toString('base64');
  ok(!!llavePublica(spki), 'la llave pública que exporta WebCrypto (SPKI) se acepta');
  const c = cifrarToken(spki, 'token-de-prueba-123');
  const claro = Buffer.from(await subtle.decrypt({ name: 'RSA-OAEP' }, par.privateKey, Buffer.from(c.cifrado, 'base64'))).toString('utf8');
  ok(c.ok && claro === 'token-de-prueba-123', 'lo que cifra LevoPrint lo descifra WebCrypto (RSA-OAEP SHA-256)', { claro });
  const chica = crypto.generateKeyPairSync('rsa', { modulusLength: 1024 }).publicKey.export({ format: 'der', type: 'spki' }).toString('base64');
  const ec = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' }).publicKey.export({ format: 'der', type: 'spki' }).toString('base64');
  ok(!llavePublica(chica) && !llavePublica(ec) && !llavePublica('no es base64!') && !llavePublica('A'.repeat(1300)), 'se rechazan RSA de 1024, llaves EC, basura y llaves gigantes');

  const em3 = new Emparejador(path.join(tmp('eq3'), 'eq.json'));
  const vieja = em3.agregarNube('ffffffffffffffff', 'Revocado');
  const id1 = crypto.randomUUID(), id2 = crypto.randomUUID();
  const llamadas = [];
  const logs = [];
  let respuesta2 = { ok: true };
  const rpcFalso = async (fn, p) => {
    llamadas.push({ fn, p: JSON.parse(JSON.stringify(p)) });
    if (!p.entregas) {
      return { ok: true, revocados: ['ffffffffffffffff', 'no-es-ref'], pendientes: [
        { id: id1, ref: '0123456789abcdef', nombre: 'Mozo Ana', clave_pub: spki },
        { id: id2, ref: '1111111111111111', nombre: 'Malo', clave_pub: chica },
        { id: 'no-uuid', ref: '2222222222222222', nombre: 'x', clave_pub: spki },
      ] };
    }
    return respuesta2;
  };
  const cuenta = await cicloVinculos({ rpc: rpcFalso, prefijo: 'komo', device: 'dev-1', version: 'exe/1.18.0', emparejador: em3, log: (...a) => logs.push(a.join(' ')), error: (...a) => logs.push(a.join(' ')) });
  ok(llamadas.length === 2 && llamadas[0].fn === 'komo_agente_vinculos' && llamadas[1].fn === 'komo_agente_vinculos' && llamadas[0].p.device === 'dev-1' && llamadas[0].p.version === 'exe/1.18.0', 'dos llamadas a komo_agente_vinculos: pendientes y entregas', llamadas.map((x) => x.fn));
  ok(cuenta.revocados === 1 && em3.validar(vieja.token) === null, 'la ref revocada por el dueño se quita del LevoPrint');
  const ent = llamadas[1].p.entregas;
  const e1 = ent.find((x) => x.id === id1), e2 = ent.find((x) => x.id === id2);
  ok(ent.length === 2 && e1 && e1.cifrado && e1.vence && e2 && e2.error === 'CLAVE_INVALIDA' && !ent.some((x) => x.id === 'no-uuid'), 'entrega cifrada para la llave buena, CLAVE_INVALIDA para la mala, ignora id sin forma', ent.map((x) => ({ id: x.id === id1 ? 'id1' : x.id === id2 ? 'id2' : x.id, error: x.error, cif: !!x.cifrado })));
  const tokenAna = Buffer.from(await subtle.decrypt({ name: 'RSA-OAEP' }, par.privateKey, Buffer.from(e1.cifrado, 'base64'))).toString('utf8');
  const eqAna = em3.validar(tokenAna);
  ok(eqAna && eqAna.origen === 'nube' && eqAna.nombre === 'Mozo Ana' && !eqAna.tecnico, 'el navegador descifra un token que LevoPrint acepta (origen nube)');
  ok(em3.lista().filter((x) => x.nombre === 'Malo').length === 0, 'llave mala: no queda un token huérfano');
  ok(cuenta.entregados === 1 && cuenta.rechazados === 1, 'cuentas del ciclo', cuenta);
  const todoLog = logs.join('\n');
  ok(!todoLog.includes(tokenAna) && !todoLog.includes(e1.cifrado.slice(0, 40)), 'ni el token ni el cifrado aparecen en el log', todoLog);
  respuesta2 = { ok: false, error: 'PARAMETRO_INVALIDO' };
  llamadas.length = 0;
  const cuenta2 = await cicloVinculos({ rpc: rpcFalso, prefijo: 'komo', device: 'dev-1', version: 'exe/1.18.0', emparejador: em3 });
  const eqViejo = em3.validar(tokenAna);
  ok(cuenta2.entregados === 0 && eqViejo && eqViejo.gracia === true && eqViejo.vence <= Date.now() + 10 * 60000, 'pendiente de nuevo (misma ref) y entrega fallida: el anterior sigue a lo más 10 min (gracia), sin hueco', cuenta2);
  // [Re-QA2 BAJO-1] El cifrado falla en el ciclo: el anterior (Ana, en gracia) vuelve a valer como antes.
  {
    const emC = new Emparejador(path.join(tmp('eqC'), 'eq.json'));
    const viejo = emC.agregarNube('0123456789abcdef', 'Mozo Ana');
    const venceViejo = emC.lista()[0].vence;
    const orig = crypto.publicEncrypt;
    crypto.publicEncrypt = () => { throw new Error('falla simulada'); };
    let ent = null;
    try {
      await cicloVinculos({ rpc: async (fn, p) => {
        if (p.entregas) { ent = p.entregas; return { ok: true }; }
        return { ok: true, revocados: [], pendientes: [{ id: crypto.randomUUID(), ref: '0123456789abcdef', nombre: 'Mozo Ana', clave_pub: spki }] };
      }, prefijo: 'komo', device: 'dev-1', version: 'exe/1.18.0', emparejador: emC });
    } finally { crypto.publicEncrypt = orig; }
    const eqV = emC.validar(viejo.token);
    ok(ent && ent[0].error === 'CLAVE_INVALIDA' && emC.lista().length === 1 && eqV && !eqV.gracia && eqV.vence === venceViejo,
      'cifrado fallido en el ciclo: se avisa a la nube, no queda token nuevo y el anterior recupera vence y sale de gracia', { ent, n: emC.lista().length });
  }
  const vacio = await cicloVinculos({ rpc: async () => ({ ok: false, error: 'X' }), prefijo: 'kipu', device: 'd', version: 'v', emparejador: em3 });
  ok(vacio.pendientes === 0, 'nube con ok:false: no hace nada');
  let lanzo = false;
  try { await cicloVinculos({ rpc: async () => { const e = new Error('404'); e.http = 404; throw e; }, prefijo: 'kuti', device: 'd', version: 'v', emparejador: em3 }); } catch (e) { lanzo = e.http === 404; }
  ok(lanzo, 'RPC ausente: el error sube (index.js pausa 10 min)');

  // ---------------------------------------------------------------- C) huella
  console.log('\n-- C) huella de la impresora (MAC) --');
  const arpEs = [
    '',
    'Interfaz: 192.168.1.10 --- 0x5',
    '  Dirección de Internet          Dirección física      Tipo',
    '  192.168.1.1           a0-b1-c2-d3-e4-f5     dinámico',
    '  192.168.1.50          00-11-22-33-44-55     dinámico',
    '  192.168.1.255         ff-ff-ff-ff-ff-ff     estático',
    '  224.0.0.22            01-00-5e-00-00-16     estático',
  ].join('\r\n');
  const t1 = leerTablaArp(arpEs);
  ok(t1.get('192.168.1.50') === '00:11:22:33:44:55' && t1.get('192.168.1.1') === 'a0:b1:c2:d3:e4:f5' && !t1.has('192.168.1.255') && !t1.has('224.0.0.22') && !t1.has('192.168.1.10'), 'arp -a en español: MAC por IP, sin difusión ni multicast', [...t1]);
  const t2 = leerTablaArp('  Internet Address      Physical Address      Type\n  10.0.0.7              0a-1b-2c-3d-4e-5f     dynamic');
  ok(t2.get('10.0.0.7') === '0a:1b:2c:3d:4e:5f', 'arp -a en inglés');
  ok(normalizarMac('00:00:00:00:00:00') === null && normalizarMac('xx') === null, 'MAC vacía o basura = sin huella');

  let arpActual = arpEs, barridos = 0, abiertas = ['192.168.1.50'], vivo = new Set(['192.168.1.50']);
  let relojH = 2_000_000_000_000;
  const archivoH = path.join(tmp('hu'), 'h.json');
  const nuevaH = () => new Huellas({ archivo: archivoH, ahora: () => relojH, leerArp: async () => arpActual, barrer: async () => { barridos++; return abiertas; }, sondear: async (ip) => vivo.has(ip) });
  let hu = nuevaH();
  await hu.aprender('192.168.1.50', 9100);
  ok(hu.huellaDe('192.168.1.50', 9100) && hu.huellaDe('192.168.1.50', 9100).mac === '00:11:22:33:44:55', 'tras un papel bueno se anota la MAC de la impresora');
  ok((await hu.reencontrar('192.168.1.99', 9100)) === null && barridos === 0, 'IP sin huella: no se barre la red');
  // El router le dio otra IP a la impresora.
  arpActual = arpEs.replace('192.168.1.50 ', '192.168.1.77 ');
  abiertas = ['192.168.1.20', '192.168.1.77']; vivo = new Set(['192.168.1.20', '192.168.1.77']);
  const mov = await hu.reencontrar('192.168.1.50', 9100);
  ok(mov && mov.ip === '192.168.1.77' && barridos === 1, 'la misma MAC en otra IP con el 9100 abierto = movida', mov);
  ok(hu.movidaDe('192.168.1.50', 9100).ip === '192.168.1.77', 'movidaDe: la IP de la nube apunta a la nueva');
  ok((await hu.reencontrar('192.168.1.50', 9100)) === null && barridos === 1, 'otro fallo antes de 2 min: no se vuelve a barrer');
  hu = nuevaH();
  ok(hu.movidaDe('192.168.1.50', 9100) && hu.movidaDe('192.168.1.50', 9100).ip === '192.168.1.77', 'la movida sobrevive a reiniciar (levoprint-huellas.json)');
  hu.olvidarMovida('192.168.1.50', 9100);
  ok(hu.movidaDe('192.168.1.50', 9100) === null, 'olvidarMovida: la nube ya trae la IP nueva');
  relojH += 3 * 60000;
  vivo = new Set(['192.168.1.20']);
  ok((await hu.reencontrar('192.168.1.50', 9100)) === null, 'la MAC aparece pero ya no contesta en el 9100: no hay movida');
  relojH += 31 * 86400000;
  hu = nuevaH();
  ok(Object.keys(hu.resumen().movidas).length === 0, 'movidas de más de 30 días se olvidan');
  const n = await hu.aprenderVarias(['192.168.1.1', '192.168.1.77', '192.168.1.3'], 9100);
  ok(n === 2, 'aprenderVarias: una lectura de ARP para lo encontrado');

  // ---------------------------------------------------------------- D) técnico (cambiar IP, base segura)
  console.log('\n-- D) herramienta de IP (base segura) --');
  ok(tecnico.marcaDe('<title>EPSON TM-T20II</title>') === 'epson' && tecnico.marcaDe('Star Micronics TSP143') === 'star'
    && tecnico.marcaDe('XPRINTER XP-80C') === 'xprinter' && tecnico.marcaDe('POS Printer web') === 'generica' && tecnico.marcaDe('Router') === 'desconocida', 'marca por la página web');
  const idE = await tecnico.identificar('192.168.1.50', { web: async () => ({ ok: true, server: 'EPSON_Linux UPnP', cuerpo: '<title>TM-T20II</title>' }) });
  ok(idE.ok && idE.marca === 'epson' && idE.modelo === 'TM-T20II' && idE.web === 'http://192.168.1.50/' && idE.herramienta === 'WEB', 'identificar: marca, modelo y link', idE);
  const idX = await tecnico.identificar('192.168.1.50', { web: async () => ({ ok: false }) });
  ok(idX.ok && idX.marca === 'desconocida' && idX.web === null, 'sin página web: desconocida');
  ok((await tecnico.identificar('8.8.8.8', {})).error === 'IP_INVALIDA', 'identificar solo IP de la red del local');
  const redes = [{ address: '192.168.1.10', netmask: '255.255.255.0' }];
  const sond = (vivas) => ({ sondear: async (ip) => vivas.includes(ip), enArp: async (ip) => ip === '192.168.1.66', web: async () => ({ ok: true, cuerpo: 'XPRINTER' }) });
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '8.8.8.8' }, redes, sond([]))).error === 'IP_INVALIDA', 'nueva IP pública: IP_INVALIDA');
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '192.168.2.40' }, redes, sond([]))).error === 'OTRA_RED', 'nueva IP de otra red: OTRA_RED');
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '192.168.1.10' }, redes, sond(['192.168.1.50']))).error === 'IP_INVALIDA', 'la IP de este equipo: IP_INVALIDA');
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '192.168.1.255' }, redes, sond(['192.168.1.50']))).error === 'IP_INVALIDA', '.255: IP_INVALIDA');
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '192.168.1.60' }, redes, sond([]))).error === 'IMPRESORA_NO_RESPONDE', 'la impresora no contesta: IMPRESORA_NO_RESPONDE');
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '192.168.1.60' }, redes, sond(['192.168.1.50', '192.168.1.60']))).error === 'IP_OCUPADA', 'alguien contesta en la nueva: IP_OCUPADA');
  ok((await tecnico.validarCambio({ ip: '192.168.1.50', nueva: '192.168.1.66' }, redes, sond(['192.168.1.50']))).error === 'IP_OCUPADA', 'la nueva está en ARP: IP_OCUPADA');
  const ci = await tecnico.cambiarIp({ ip: '192.168.1.50', nueva: '192.168.1.61' }, redes, sond(['192.168.1.50']));
  ok(!ci.ok && ci.error === 'MARCA_SIN_HERRAMIENTA' && ci.marca === 'xprinter' && Array.isArray(ci.pasos) && ci.pasos.length >= 2, 'sin driver verificado: MARCA_SIN_HERRAMIENTA con pasos por marca', ci);
  ok(Object.keys(tecnico.DRIVERS).length === 0, 'hoy no hay ningún comando de cambio de IP sin verificar con hardware');

  // ---------------------------------------------------------------- E) servidor: rutas técnicas
  console.log('\n-- E) servidor LAN: /v1/tecnico/* --');
  const emS = new Emparejador(path.join(tmp('srv'), 'eq.json'));
  const tokNormal = emS.intentar(emS.pedirPin().pin.valor, 'Caja', '192.168.1.2').token;
  const tokTec = emS.intentar(emS.pedirPin({ tecnico: true }).pin.valor, 'ERP', '192.168.1.3').token;
  let impresiones = 0;
  const servidor = lanRed.crearServidorLan({
    emparejador: emS, version: '9.9.9', ipDe: () => '192.168.1.50',
    hola: () => ({ equipo: 'PC', emparejable: false }),
    manejadores: {
      estado: async () => ({ ok: true }), diario: async () => ({ ok: true }), prueba: async () => ({ ok: true }),
      imprimir: async () => { impresiones++; return { ok: true, estado: 'IMPRESO' }; },
      tecnico: {
        estado: async () => ({ ok: true, plataforma: 'exe', estaciones: [] }),
        identificar: async (b) => ({ ok: true, ip: b.ip, marca: 'epson' }),
        cambiar_ip: async () => ({ ok: false, status: 409, error: 'MARCA_SIN_HERRAMIENTA' }),
      },
    },
  });
  const p = await puertoLibre();
  await new Promise((r) => servidor.listen(p, '127.0.0.1', r));
  const B = 'http://127.0.0.1:' + p, H = { Host: '192.168.1.10:' + p };
  let r = await pedir(B, '/v1/tecnico/estado', { headers: H, token: tokNormal });
  ok(r.status === 403 && r.json.error === 'SOLO_TECNICO', 'token normal en /v1/tecnico/estado → 403 SOLO_TECNICO', r);
  r = await pedir(B, '/v1/tecnico/estado', { headers: H });
  ok(r.status === 401, 'sin token → 401');
  r = await pedir(B, '/v1/tecnico/estado', { headers: H, token: tokTec });
  ok(r.status === 200 && r.json.plataforma === 'exe', 'token técnico → estado');
  r = await pedir(B, '/v1/tecnico/identificar', { headers: H, token: tokTec, body: { ip: '192.168.1.50' } });
  ok(r.status === 200 && r.json.marca === 'epson', 'POST identificar con token técnico');
  r = await pedir(B, '/v1/tecnico/cambiar_ip', { headers: H, token: tokTec, body: { ip: '192.168.1.50', nueva: '192.168.1.60' } });
  ok(r.status === 409 && r.json.error === 'MARCA_SIN_HERRAMIENTA' && r.json.status === undefined, 'cambiar_ip devuelve el código del manejador');
  r = await pedir(B, '/v1/tecnico/estado', { headers: H, token: tokTec, body: {} });
  ok(r.status === 404, 'estado por POST → 404 (método equivocado)');
  r = await pedir(B, '/v1/tecnico/__proto__', { headers: H, token: tokTec, body: {} });
  ok(r.status === 404, 'nombre raro (__proto__) → 404');
  r = await pedir(B, '/v1/tecnico/buscar', { headers: H, token: tokTec, body: {} });
  ok(r.status === 404, 'ruta técnica sin manejador → 404');
  r = await pedir(B, '/v1/imprimir', { headers: H, token: tokTec, body: { jobId: 'abcdefgh1', tipo: 'COMANDA', estacion: 'x' } });
  ok(r.status === 403 && r.json.error === 'TOKEN_TECNICO' && impresiones === 0, 'el token técnico no imprime papeles del negocio');
  r = await pedir(B, '/v1/imprimir', { headers: H, token: tokNormal, body: { jobId: 'abcdefgh1', tipo: 'COMANDA', estacion: 'x' } });
  ok(r.status === 200 && impresiones === 1, 'el token normal sigue imprimiendo');
  r = await pedir(B, '/v1/tecnico/estado', { headers: Object.assign({ Origin: 'https://evil.example' }, H), token: tokTec });
  ok(r.status === 403 && r.json.error === 'ORIGEN_NO_PERMITIDO', 'otra página (Origin ajeno) no entra a las rutas técnicas');
  r = await pedir(B, '/v1/tecnico/estado', { headers: Object.assign({ Origin: 'https://ops.levodev.app' }, H), token: tokTec });
  ok(r.status === 200, 'el ERP (ops.levodev.app) sí entra');
  // [QA BAJO-3] El token técnico solo abre /v1/tecnico/*.
  for (const [m, ruta] of [['GET', '/v1/estado'], ['GET', '/v1/diario'], ['POST', '/v1/prueba']]) {
    r = await pedir(B, ruta, { headers: H, token: tokTec, method: m, body: m === 'POST' ? {} : undefined });
    ok(r.status === 403 && r.json.error === 'TOKEN_TECNICO', 'token técnico en ' + ruta + ' → 403 TOKEN_TECNICO', r.status);
  }
  // [QA MEDIO-2] El token que llegó por la nube exige Origin (la app en el navegador siempre lo manda).
  const tokNube = emS.agregarNube('abababababababab', 'Mozo nube').token;
  r = await pedir(B, '/v1/estado', { headers: H, token: tokNube });
  ok(r.status === 403 && r.json.error === 'ORIGEN_REQUERIDO', 'token de la nube sin Origin → 403 ORIGEN_REQUERIDO', r.status);
  r = await pedir(B, '/v1/estado', { headers: Object.assign({ Origin: 'https://komo.levodev.app' }, H), token: tokNube });
  ok(r.status === 200, 'token de la nube desde la app (Origin *.levodev.app) entra');
  r = await pedir(B, '/v1/estado', { headers: H, token: tokNormal });
  ok(r.status === 200, 'el token del PIN sigue sin exigir Origin (compatibilidad con LP-O02)');
  servidor.close();

  // ---------------------------------------------------------------- F) agente completo: la impresora cambió de IP
  console.log('\n-- F) agente completo: impresora movida (DHCP) --');
  await pruebaMovida();

  try { fs.rmSync(tmpRaiz, { recursive: true, force: true }); } catch { /* nada */ }
  console.log(`\nLP-F2-FINAL · ${oks} OK, ${fallas} FALLA(S)`);
  process.exit(fallas ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });
