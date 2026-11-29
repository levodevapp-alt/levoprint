// ============================================================
// LevoPrint · [LP-F2-M1] vincular equipos SIN PIN por la nube
// ------------------------------------------------------------
// El mozo o el cajero ya fueron APROBADOS en la app (tienen una sesion viva
// de un rol que imprime; en KOMO el mozo solo la tiene si la caja lo admitio).
// Con internet, su navegador le pide a la nube un vinculo con este LevoPrint y
// manda su LLAVE PUBLICA (RSA-OAEP, la privada nunca sale del navegador).
// Aqui, en el latido de cada app (solo con «Imprimir sin internet» encendido):
//   1) <prefijo>_agente_vinculos {device, version} -> pendientes (max 10) y
//      refs revocadas por el dueño;
//   2) por cada pendiente se crea (o reemplaza, misma ref) un equipo con su
//      token de 32 bytes (en disco solo el sha256) y el token se CIFRA con la
//      llave del navegador;
//   3) <prefijo>_agente_vinculos {device, version, entregas:[{id, cifrado, vence}]}.
// La nube guarda solo el cifrado y se lo entrega UNA vez al mismo equipo que
// lo pidio. Si la entrega falla, el siguiente latido vuelve a traer el
// pendiente y el token se reemplaza (el anterior no lo tiene nadie).
// NUNCA se escribe el token ni el cifrado en el log.
// Contrato: docs/F2_IMPRESION_LOCAL.md §12.1.
// ============================================================
'use strict';
const crypto = require('crypto');
const { REF_NUBE } = require('./emparejar');

const MAX_PENDIENTES = 10;
const MAX_REVOCADOS = 200;
const MAX_CLAVE_B64 = 1200;
const ID_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const B64 = /^[A-Za-z0-9+/]+={0,2}$/;

// Llave publica del navegador (SPKI DER en base64) -> KeyObject RSA de 2048 a 4096 bits, o null.
function llavePublica(b64) {
  if (typeof b64 !== 'string' || !b64 || b64.length > MAX_CLAVE_B64 || !B64.test(b64)) return null;
  try {
    const k = crypto.createPublicKey({ key: Buffer.from(b64, 'base64'), format: 'der', type: 'spki' });
    if (k.asymmetricKeyType !== 'rsa') return null;
    const bits = k.asymmetricKeyDetails && k.asymmetricKeyDetails.modulusLength;
    if (!(bits >= 2048 && bits <= 4096)) return null;
    return k;
  } catch { return null; }
}

// RSA-OAEP con SHA-256 (y MGF1 SHA-256, lo que usa WebCrypto). El texto es el token tal cual (UTF-8).
function cifrarToken(clavePubB64, token) {
  const k = llavePublica(clavePubB64);
  if (!k) return { ok: false, error: 'CLAVE_INVALIDA' };
  try {
    const c = crypto.publicEncrypt({ key: k, padding: crypto.constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' }, Buffer.from(String(token), 'utf8'));
    return { ok: true, cifrado: c.toString('base64') };
  } catch { return { ok: false, error: 'CLAVE_INVALIDA' }; }
}

// Un ciclo completo para una app. op = { rpc(fn, p), prefijo, device, version, emparejador, log?, error? }
// -> { pendientes, entregados, rechazados, revocados } (solo cuentas: nada sensible).
async function cicloVinculos(op) {
  const { rpc, prefijo, device, version, emparejador } = op;
  const log = op.log || (() => {});
  const cuenta = { pendientes: 0, entregados: 0, rechazados: 0, revocados: 0 };
  const r = await rpc(`${prefijo}_agente_vinculos`, { device, version });
  if (!r || r.ok === false) { if (op.error) op.error(`[vinculos ${prefijo}] la nube respondio ${(r && r.error) || 'vacio'}`); return cuenta; }

  for (const ref of (Array.isArray(r.revocados) ? r.revocados : []).slice(0, MAX_REVOCADOS)) {
    if (emparejador.quitarRef(ref)) cuenta.revocados++;
  }
  if (cuenta.revocados) log(`[vinculos ${prefijo}] ${cuenta.revocados} equipo(s) quitado(s) por el dueño en la app.`);

  const entregas = [];
  for (const p of (Array.isArray(r.pendientes) ? r.pendientes : []).slice(0, MAX_PENDIENTES)) {
    if (!p || typeof p.id !== 'string' || !ID_UUID.test(p.id)) continue;
    cuenta.pendientes++;
    // La llave se valida ANTES de crear el equipo: con una llave mala no queda un token huérfano.
    if (!llavePublica(p.clave_pub)) { entregas.push({ id: p.id, error: 'CLAVE_INVALIDA' }); cuenta.rechazados++; continue; }
    if (typeof p.ref !== 'string' || !REF_NUBE.test(p.ref)) { entregas.push({ id: p.id, error: 'REF_INVALIDA' }); cuenta.rechazados++; continue; }
    const alta = emparejador.agregarNube(p.ref, p.nombre);
    // [QA BAJO-2] LevoPrint lleno sin nadie a quien liberar: se rechaza con motivo (no se expulsa a nadie en uso).
    if (!alta) { entregas.push({ id: p.id, error: 'DEMASIADOS_EQUIPOS' }); cuenta.rechazados++; continue; }
    const c = cifrarToken(p.clave_pub, alta.token);
    if (!c.ok) { emparejador.deshacerNube(alta.equipo.id, p.ref); entregas.push({ id: p.id, error: c.error }); cuenta.rechazados++; continue; }
    entregas.push({ id: p.id, cifrado: c.cifrado, vence: alta.vence });
    cuenta.entregados++;
  }
  if (entregas.length) {
    const r2 = await rpc(`${prefijo}_agente_vinculos`, { device, version, entregas });
    if (!r2 || r2.ok === false) {
      // El siguiente latido trae los mismos pendientes y el token se reemplaza: nadie queda con uno viejo.
      if (op.error) op.error(`[vinculos ${prefijo}] la nube no acepto las entregas: ${(r2 && r2.error) || 'vacio'}`);
      cuenta.entregados = 0;
    } else if (cuenta.entregados) {
      log(`[vinculos ${prefijo}] ${cuenta.entregados} equipo(s) aprobado(s) en la app vinculado(s) sin PIN.`);
    }
  }
  return cuenta;
}

module.exports = { cicloVinculos, cifrarToken, llavePublica, MAX_PENDIENTES };
