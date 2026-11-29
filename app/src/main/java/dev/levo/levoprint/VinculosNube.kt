package dev.levo.levoprint

import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

// ============================================================
// [LP-F2-M1 · APK] Vincular sin PIN: token cifrado de punta a punta (docs/F2_IMPRESION_LOCAL.md §12.1, punto 2).
// ------------------------------------------------------------
// El navegador del mozo / la caja (ya aprobado por la app) pide a la nube un vínculo con este LevoPrint y manda su
// llave pública RSA-OAEP (SPKI base64). Con «Imprimir sin internet» encendido, cada 60 s por app:
//   <pfx>_agente_vinculos {device, version:'apk/1.10.0', entregas?}
//     -> {ok, pendientes:[{id, ref, nombre, clave_pub}] (máx. 10), revocados:[ref] (máx. 200)}
//   · por pendiente: crea (o REEMPLAZA, misma ref) un equipo origen:'nube' (token 32 bytes, sha256 en disco, 90 días)
//     y cifra el token con la llave del navegador; las entregas van en la SIGUIENTE llamada del mismo ciclo:
//     entregas:[{id, cifrado (base64), vence (ISO)}] o {id, error:'CLAVE_INVALIDA'} (llave que no sirve; RSA 2048..4096);
//   · revocados: se quitan los equipos de esa ref;   · RPC ausente (404 / PGRST202) -> reintento en 10 min.
// La nube nunca ve el token en claro. NUNCA se escribe el token ni el cifrado en el log.
// Cifrado: OJO, en Java "RSA/ECB/OAEPWithSHA-256AndMGF1Padding" SIN parámetros usa MGF1-SHA1 y el navegador
// (WebCrypto RSA-OAEP hash SHA-256 = MGF1-SHA256) no lo descifraría: van EXPLÍCITOS (OAEPParameterSpec).
// ============================================================

object CifradoToken {
  class ClaveInvalida : RuntimeException("CLAVE_INVALIDA")

  val PARAMS = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
  const val TRANSFORMACION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"

  // SPKI DER en base64 -> llave RSA de 2048 a 4096 bits, o ClaveInvalida.
  fun llave(spkiB64: String?): RSAPublicKey {
    val txt = (spkiB64 ?: "").replace(Regex("\\s"), "")
    if (txt.isEmpty() || txt.length > 1200) throw ClaveInvalida()
    val der = try { java.util.Base64.getDecoder().decode(txt) } catch (_: Exception) { throw ClaveInvalida() }
    val k = try { KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) } catch (_: Exception) { throw ClaveInvalida() }
    if (k !is RSAPublicKey) throw ClaveInvalida()
    if (k.modulus.bitLength() !in 2048..4096) throw ClaveInvalida()
    return k
  }

  // Cifra el texto (UTF-8, tal cual) y devuelve base64. ClaveInvalida si la llave no sirve.
  fun cifrar(spkiB64: String?, texto: String): String {
    val k = llave(spkiB64)
    val c = Cipher.getInstance(TRANSFORMACION)
    c.init(Cipher.ENCRYPT_MODE, k, PARAMS)
    return java.util.Base64.getEncoder().encodeToString(c.doFinal(texto.toByteArray(Charsets.UTF_8)))
  }
}

// Estado y ciclo de agente_vinculos de UNA app (pura: rpc y reloj inyectados; la prueba VinculosNubeTest).
class VinculosNube(private val prefijo: String, private val emparejador: EmparejadorLan, private val ahora: () -> Long = { System.currentTimeMillis() }) {
  companion object {
    const val CADA_MS = 60000L
    const val AUSENTE_MS = 10 * 60000L
    const val MAX_PENDIENTES = 10
    const val VIDA_ENTREGA_MS = 10 * 60000L      // = expira del vínculo en la nube: más viejo no sirve
    private val REF = Regex("^[0-9a-f]{16}$")
  }

  @Volatile var ausenteHasta = 0L
  @Volatile var ultimo = 0L
  // Entregas armadas que no se pudieron mandar (red caída en la 2ª llamada): van en el próximo ciclo.
  private val porEntregar = ArrayList<Pair<Long, JSONObject>>()

  data class Resumen(val creados: Int, val revocados: Int, val entregados: Int, val ausente: Boolean)

  // Pendientes -> equipos + entregas; revocados -> quitar. Devuelve las entregas armadas.
  private fun procesar(r: JSONObject, cuenta: IntArray): List<JSONObject> {
    r.optJSONArray("revocados")?.let { a ->
      for (i in 0 until minOf(a.length(), 200)) {
        val ref = a.opt(i) as? String ?: continue
        if (REF.matches(ref) && emparejador.quitarRef(prefijo, ref)) cuenta[1]++
      }
    }
    val out = ArrayList<JSONObject>()
    val pend = r.optJSONArray("pendientes") ?: return out
    for (i in 0 until minOf(pend.length(), MAX_PENDIENTES)) {
      val p = pend.optJSONObject(i) ?: continue
      val id = p.opt("id") ?: continue
      if (id == JSONObject.NULL) continue
      val ref = p.opt("ref") as? String
      if (ref == null || !REF.matches(ref)) continue      // ref mal formada: se deja vencer en la nube
      try {
        CifradoToken.llave(p.optString("clave_pub"))       // primero la llave: si no sirve, no se crea equipo
        // [QA BAJO-2] LevoPrint lleno sin nadie a quien liberar: se rechaza con motivo.
        val alta = emparejador.crearDeNube(prefijo, ref, p.optString("nombre", "Equipo"))
        if (alta == null) { out.add(JSONObject().put("id", id).put("error", "DEMASIADOS_EQUIPOS")); continue }
        val (token, vence) = alta
        val cifrado = try { CifradoToken.cifrar(p.optString("clave_pub"), token) } catch (e: Exception) {
          // [Re-QA2 BAJO-1] cifrado fallido: fuera el nuevo y el anterior recupera su vencimiento (sin gracia).
          emparejador.deshacerNube(prefijo, ref, token)
          throw CifradoToken.ClaveInvalida()
        }
        out.add(JSONObject().put("id", id).put("cifrado", cifrado).put("vence", EmparejadorLan.iso(vence)))
        cuenta[0]++
      } catch (_: CifradoToken.ClaveInvalida) {
        out.add(JSONObject().put("id", id).put("error", "CLAVE_INVALIDA"))
      }
    }
    return out
  }

  // Un ciclo (llamarlo cada vez que toca; él decide si van 60 s). rpc lanza RpcError (ausente) o de red.
  fun ciclo(device: String, version: String, rpc: (String, JSONObject) -> JSONObject, forzar: Boolean = false): Resumen? {
    val t = ahora()
    if (ausenteHasta > t) return null
    if (!forzar && t - ultimo < CADA_MS) return null
    ultimo = t
    val cuenta = IntArray(3)
    synchronized(porEntregar) { porEntregar.removeAll { t - it.first > VIDA_ENTREGA_MS } }
    val viejas = synchronized(porEntregar) { porEntregar.map { it.second }.also { porEntregar.clear() } }
    fun llamar(entregas: List<JSONObject>): JSONObject? {
      val p = JSONObject().put("device", device).put("version", version)
      if (entregas.isNotEmpty()) p.put("entregas", JSONArray(entregas))
      return try {
        rpc(prefijo + "_agente_vinculos", p)
      } catch (e: RpcError) {
        if (e.ausente) { ausenteHasta = ahora() + AUSENTE_MS; return null }
        synchronized(porEntregar) { entregas.forEach { porEntregar.add(t to it) } }
        throw e
      } catch (e: Exception) {
        synchronized(porEntregar) { entregas.forEach { porEntregar.add(t to it) } }
        throw e
      }
    }
    val r1 = llamar(viejas) ?: return Resumen(0, 0, 0, true)
    ausenteHasta = 0L
    cuenta[2] += viejas.size
    if (r1.has("ok") && !r1.optBoolean("ok", true)) return Resumen(0, 0, cuenta[2], false)
    val entregas = procesar(r1, cuenta)
    if (entregas.isNotEmpty()) {
      val r2 = llamar(entregas) ?: return Resumen(cuenta[0], cuenta[1], cuenta[2], true)
      cuenta[2] += entregas.size
      // Pendientes nuevos de la 2ª respuesta: se arman ya y se entregan en el próximo ciclo.
      if (!(r2.has("ok") && !r2.optBoolean("ok", true))) {
        val mas = procesar(r2, cuenta)
        synchronized(porEntregar) { mas.forEach { porEntregar.add(t to it) } }
      }
    }
    return Resumen(cuenta[0], cuenta[1], cuenta[2], false)
  }
}
