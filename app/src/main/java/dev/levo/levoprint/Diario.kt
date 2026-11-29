package dev.levo.levoprint

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

// ============================================================
// [LP-O02 · APK] Diario anti-duplicado de papeles. Port fiel de agente/lib/diario.js.
// ------------------------------------------------------------
// PORQUE: sin internet la comanda llega por la LAN (:9120) y sale; al volver la red, la MISMA comanda llega desde
// la nube (la bandeja del mozo la sube con payload.jobId). Sin diario, la cocina la recibe dos veces. También
// protege la ruta de la nube: si print_marcar falla tras imprimir, el servidor reentrega el trabajo y el diario
// lo da por hecho sin repetir el papel.
// Clave = "<jobId>|<estacion>" (UN jobId POR PAPEL Y ESTACIÓN). Un trabajo de la nube sin payload.jobId, o que no
// es COMANDA/PRECUENTA, usa "nube:<prefijo>:<id>" (solo cubre el marcar fallido; nunca se reporta a agente_lan).
// Estados:
//   ENVIANDO  bytes en camino (se escribe ANTES de enviar, con fsync: si se corta la luz se sabe que quedó a medias)
//   IMPRESO   la impresora aceptó los bytes
//   FALLO     falló SIN haber mandado nada (conexión rechazada): el reintento sale normal
//   DUDOSO    no se sabe si salió (falló a mitad, o el agente se cerró con el papel ENVIANDO): el reintento sale
//             CON sello REIMPRESION (cocina no lo toma por pedido nuevo).
// Archivo JSONL (una línea por cambio, fsync en cada una). Una línea cortada o basura se ignora al leer. Se compacta
// al arrancar, cada día y si pasa de 1 MB (tmp + fsync + Files.move atómico). Retención 7 días.
// Campos: k clave, j jobId, est estación, p prefijo, o origen (LAN|NUBE), e estado, t tipo, ts, r respuesta de la
// nube (<prefijo>_agente_lan: false = sin avisar, true = registrado, 'rechazado' = no se reenvía nunca), n envíos.
// ============================================================

class FalloDiario(val estadoDiario: String, val causa: Exception) : RuntimeException(causa.message, causa)

class Diario(
  private val archivo: File, dias: Int = 7, private val maxBytes: Long = 1024L * 1024L,
  private val ahora: () -> Long = { System.currentTimeMillis() }
) {
  companion object {
    const val DIA_MS = 86400000L
    const val MAX_ENVIOS_LAN = 20
    val ESTADOS = setOf("ENVIANDO", "IMPRESO", "FALLO", "DUDOSO")
    // [QA MEDIO-2] Solo estos papeles de la nube se cruzan con la LAN por payload.jobId: un TICKET / CPE / CIERRE /
    // TURNO de la nube SIEMPRE se imprime aunque traiga un jobId que ya salió por la LAN.
    val TIPOS_DEDUPE_LAN = setOf("COMANDA", "PRECUENTA")
    private val JOBID = Regex("^[A-Za-z0-9:_\\-.]{8,80}$")
    private const val FRANJAS = 64

    fun claveDe(jobId: String, estacion: String?): String = jobId + "|" + (estacion?.ifEmpty { null } ?: "-")

    fun jobIdValido(id: Any?): Boolean = id is String && JOBID.matches(id) && !id.startsWith("nube:")

    // Clave de un trabajo de la nube: payload.jobId (solo COMANDA/PRECUENTA) o nube:<prefijo>:<id>.
    fun claveDeNube(prefijo: String, job: JSONObject): Pair<String, String> {
      val pl = job.optJSONObject("payload")
      val tipo = job.optString("tipo")
      val pj = pl?.opt("jobId")
      val j = if (tipo in TIPOS_DEDUPE_LAN && jobIdValido(pj)) pj as String else "nube:" + prefijo + ":" + job.opt("id")?.toString()
      val est = if (job.isNull("estacion")) null else job.optString("estacion")
      return claveDe(j, est) to j
    }
  }

  // Fila del diario (r: false | true | "rechazado").
  data class Fila(val k: String, val j: String?, val est: String?, val p: String?, val o: String?, val e: String,
                  val t: String?, val ts: Long, val r: Any = false, val n: Int = 0) {
    fun json(): JSONObject = JSONObject().put("k", k).put("j", j ?: JSONObject.NULL).put("est", est ?: JSONObject.NULL)
      .put("p", p ?: JSONObject.NULL).put("o", o ?: JSONObject.NULL).put("e", e).put("t", t ?: JSONObject.NULL)
      .put("ts", ts).put("r", r).put("n", n)
    val registrado: Boolean get() = r == true || r == "rechazado"
  }

  data class Enviado(val k: String, val clave: String, val estacion: String?, val ts: String)
  data class Resultado(val estado: String, val reimpresion: Boolean)
  data class Cuenta(val registrados: Int, val rechazados: Int, val agotados: Int)

  private val mapa = LinkedHashMap<String, Fila>()
  private val franjas = Array(FRANJAS) { Any() }   // candado por clave (franjas fijas: memoria acotada)
  private val retencionMs = dias * DIA_MS
  var lineasMalas = 0
    private set
  private var compactadoTs = 0L
  @Volatile var enDisco = true
    private set

  init { cargar() }

  private fun str(o: JSONObject, k: String): String? = if (o.isNull(k)) null else (o.opt(k) as? String)

  @Synchronized fun cargar() {
    mapa.clear()
    lineasMalas = 0
    val crudo = try { archivo.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
    for (l in crudo.split('\n')) {
      if (l.isBlank()) continue
      val o = try { JSONObject(l) } catch (_: Exception) { lineasMalas++; continue }
      val k = o.opt("k") as? String
      val e = o.opt("e") as? String
      val ts = o.opt("ts") as? Number
      if (k == null || e == null || e !in ESTADOS || ts == null) { lineasMalas++; continue }
      val prev = mapa[k]
      val r: Any = when (val x = o.opt("r")) { true -> true; "rechazado" -> "rechazado"; else -> false }
      mapa[k] = Fila(k, str(o, "j") ?: prev?.j, if (o.has("est")) str(o, "est") else prev?.est, str(o, "p") ?: prev?.p,
        str(o, "o") ?: prev?.o, e, str(o, "t") ?: prev?.t, ts.toLong(), r, (o.opt("n") as? Number)?.toInt() ?: prev?.n ?: 0)
    }
    // Lo que quedó ENVIANDO al cerrarse el agente: no se sabe si salió.
    for ((k, f) in mapa.entries.toList()) if (f.e == "ENVIANDO") mapa[k] = f.copy(e = "DUDOSO")
    compactar()
  }

  @Synchronized fun compactar() {
    val limite = ahora() - retencionMs
    mapa.entries.removeAll { !(it.value.ts >= limite) }
    val lineas = mapa.values.joinToString("\n") { it.json().toString() }
    try { escribirAtomico(archivo, if (lineas.isEmpty()) "" else lineas + "\n"); enDisco = true }
    catch (_: Exception) { enDisco = false /* solo lectura: el diario queda en memoria */ }
    compactadoTs = ahora()
  }

  @Synchronized fun get(k: String): Fila? = mapa[k]
  fun estado(k: String): String? = get(k)?.e

  // Cambia el estado y lo deja en disco al toque (fsync en cada cambio).
  @Synchronized private fun poner(k: String, cambia: (Fila?) -> Fila): Fila {
    val f = cambia(mapa[k]).copy(k = k, ts = ahora())
    mapa[k] = f
    try {
      FileOutputStream(archivo, true).use { o -> o.write((f.json().toString() + "\n").toByteArray(Charsets.UTF_8)); o.flush(); o.fd.sync() }
      enDisco = true
      if (archivo.length() > maxBytes || ahora() - compactadoTs > DIA_MS) compactar()
    } catch (_: Exception) { enDisco = false /* disco lleno: sigue en memoria */ }
    return f
  }

  // Un papel, con candado por clave: dos pedidos con la misma clave (la app reintenta mientras el primero imprime,
  // o LAN y nube a la vez) no salen los dos: el segundo espera y ve IMPRESO.
  // render(reimpresion) -> texto; enviar(texto). Devuelve IMPRESO | YA_IMPRESO o lanza FalloDiario (DUDOSO | FALLO)
  // con la causa. Si render falla, se lanza esa excepción tal cual y el diario no se toca.
  // ErrorImpresion.dudoso = true en el error de enviar significa "pudo haber salido".
  fun procesar(clave: String, jobId: String, estacion: String?, prefijo: String?, origen: String, tipo: String?,
               render: (Boolean) -> String, enviar: (String) -> Unit): Resultado {
    synchronized(franjas[(clave.hashCode() and 0x7fffffff) % FRANJAS]) {
      val antes = get(clave)
      if (antes != null && antes.e == "IMPRESO") return Resultado("YA_IMPRESO", false)
      val reimpresion = antes != null && (antes.e == "DUDOSO" || antes.e == "ENVIANDO")
      val texto = render(reimpresion)
      poner(clave) { Fila(clave, jobId, estacion, prefijo, origen, "ENVIANDO", tipo, 0L, false, it?.n ?: 0) }
      try {
        enviar(texto)
      } catch (err: Exception) {
        val dudoso = (err as? ErrorImpresion)?.dudoso == true
        // Si ya estaba DUDOSO y ahora falla sin mandar nada, sigue DUDOSO (el primero pudo salir).
        val est = if (dudoso || reimpresion) "DUDOSO" else "FALLO"
        poner(clave) { it!!.copy(e = est) }
        throw FalloDiario(est, err)
      }
      poner(clave) { it!!.copy(e = "IMPRESO") }
      return Resultado("IMPRESO", reimpresion)
    }
  }

  // Impresos por la LAN de una app que la nube aún no sabe (para <prefijo>_agente_lan). Lo MÁS RECIENTE primero.
  // Fuera: lo registrado, lo rechazado y lo que ya se mandó MAX_ENVIOS_LAN veces sin respuesta útil.
  @Synchronized fun sinReportar(prefijo: String, max: Int = 100): List<Enviado> =
    mapa.values.filter { it.e == "IMPRESO" && it.o == "LAN" && it.r == false && it.p == prefijo && it.j != null &&
      !it.j.startsWith("nube:") && it.n < MAX_ENVIOS_LAN }
      .sortedByDescending { it.ts }.take(max)
      .map { Enviado(it.k, it.j!!, it.est, EmparejadorLan.iso(it.ts)) }

  // Respuesta de <prefijo>_agente_lan a un lote. Acepta las dos formas:
  //   detallada: registrados_det / rechazados_det = [{clave, estacion, motivo?}] o [[clave, estacion]]
  //   compatible: registrados / rechazados = [jobId] -> TODAS las filas de ESTE lote con esa clave.
  // Si viene el detalle de una lista, se usa el detalle. Registrado gana si viene en las dos.
  // Toda fila del lote suma un envío (n); al llegar a MAX_ENVIOS_LAN sin marca deja de mandarse.
  @Synchronized fun marcarRespuesta(enviados: List<Enviado>, resp: JSONObject?): Cuenta {
    val r = resp ?: JSONObject()
    fun pares(k: String): Set<String>? {
      val a = r.optJSONArray(k) ?: return null
      val s = HashSet<String>()
      for (i in 0 until a.length()) {
        val x = a.opt(i)
        if (x is JSONArray && x.length() >= 2) s.add(claveDe(x.opt(0).toString(), if (x.isNull(1)) null else x.opt(1).toString()))
        else if (x is JSONObject && x.has("clave") && !x.isNull("clave")) s.add(claveDe(x.opt("clave").toString(), if (x.isNull("estacion")) null else x.optString("estacion")))
      }
      return s
    }
    fun claves(k: String): Set<String> {
      val a = r.optJSONArray(k) ?: return emptySet()
      return (0 until a.length()).mapNotNull { a.opt(it).let { x -> if (x is String || x is Number) x.toString() else null } }.toSet()
    }
    val regDet = pares("registrados_det"); val rechDet = pares("rechazados_det")
    val regCl = claves("registrados"); val rechCl = claves("rechazados")
    var reg = 0; var rech = 0; var ago = 0
    var cambio = false
    for (x in enviados) {
      val e = mapa[x.k] ?: continue
      if (e.r != false) continue
      val par = claveDe(x.clave, x.estacion)
      val esReg = regDet?.contains(par) ?: regCl.contains(x.clave)
      val esRech = rechDet?.contains(par) ?: rechCl.contains(x.clave)
      val n = e.n + 1
      val marca: Any = when {
        esReg -> { reg++; true }
        esRech -> { rech++; "rechazado" }
        else -> { if (n >= MAX_ENVIOS_LAN) ago++; false }
      }
      mapa[x.k] = e.copy(r = marca, n = n)
      cambio = true
    }
    if (cambio) compactar()   // r y n no cambian la dedupe: basta con reescribir una vez
    return Cuenta(reg, rech, ago)
  }

  @Synchronized fun recientes(n: Int = 50): JSONArray {
    val a = JSONArray()
    for (e in mapa.values.sortedByDescending { it.ts }.take(n)) a.put(JSONObject().put("jobId", e.j ?: e.k)
      .put("estacion", e.est ?: JSONObject.NULL).put("estado", e.e).put("origen", e.o ?: JSONObject.NULL)
      .put("tipo", e.t ?: JSONObject.NULL).put("ts", e.ts))
    return a
  }
}
