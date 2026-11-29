package dev.levo.levoprint

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom

// ============================================================
// [LP-O02 · APK] Emparejamiento de equipos de la red (PIN y tokens). Port fiel de agente/lib/emparejar.js.
// OJO: NO es Emparejamiento.kt (ese es el vínculo de este LevoPrint con la consola de la app por código de 9).
// ------------------------------------------------------------
// El servidor :9120 solo atiende a equipos EMPAREJADOS:
//   1) En la pantalla de LevoPrint, con «Imprimir sin internet» encendido, alguien toca «Emparejar equipo» y
//      recién ahí existe un PIN de 6 dígitos. Vale 3 min y sirve UNA vez; al usarse o vencer NO se genera otro
//      solo ([QA MEDIO-1]: sin PIN permanente no hay a qué adivinarle). Uno a la vez.
//   2) La caja / el mozo escribe el PIN en la app y recibe un token propio (32 bytes al azar).
//   3) Cada pedido trae "Authorization: Bearer <token>".
// En disco solo va el sha256 del token (copiar el archivo no da tokens válidos; además allowBackup=false).
// El token VENCE a los 90 días sin uso: cada uso lo renueva (como mucho una vez por hora en disco).
// Freno contra adivinar (igual que el .exe):
//   · 5 fallos desde una IP -> esa IP espera 60 s;  · tope GLOBAL de 30 fallos por minuto (frena sin anular);
//   · 50 fallos contra el mismo PIN lo anulan y bloquean 10 min; luego solo «Otro PIN» a mano;
//   · [QA MEDIO-1] contador ACUMULADO entre PINs (en disco): 100 en 1 h, 200 en 24 h o 500 en 7 días ->
//     BLOQUEADO hasta «Otro PIN». Reiniciar LevoPrint no lo borra;  · mapa de IPs con tope (1000).
// DoS MENOR ACEPTADO: cualquiera de la red puede provocar los topes; solo impide EMPAREJAR equipos nuevos.
// [LP-F2-M6] «Emparejar técnico»: el mismo PIN de 3 min (uno a la vez: reemplaza al normal), pero el token sale
//   con tecnico:true y VENCE a las 8 h, sin renovarse con el uso.
// [LP-F2-M1] Equipos de la nube (origen:'nube'): los crea Lan.kt con <pfx>_agente_vinculos, uno por (app, ref);
//   pedir otro con la misma ref lo REEMPLAZA; «revocados» los quita. Mismo token de 32 bytes y 90 días.
// ============================================================

class EquipoLan(
  val id: String, var nombre: String, var hash: String, val creado: Long, var visto: Long, var vence: Long,
  val ip: String, val origen: String = "pin", val tecnico: Boolean = false, val ref: String? = null, val app: String? = null,
  // [Re-QA BAJO-1] token de la nube reemplazado: vale hasta que se usa el nuevo o 10 min
  var gracia: Boolean = false,
  var venceAntes: Long? = null   // [Re-QA2 BAJO-1] para deshacer la gracia si el nuevo no se entrega
) {
  fun json(): JSONObject = JSONObject().put("id", id).put("nombre", nombre).put("hash", hash).put("creado", creado)
    .put("visto", visto).put("vence", vence).put("ip", ip).put("origen", origen).put("tecnico", tecnico)
    .also { if (ref != null) it.put("ref", ref); if (app != null) it.put("app", app); if (gracia) it.put("gracia", true); venceAntes?.let { v -> it.put("venceAntes", v) } }

  // Para la pantalla y /v1/tecnico/estado: sin el hash.
  fun publico(): JSONObject = JSONObject().put("id", id).put("nombre", nombre).put("origen", origen).put("tecnico", tecnico)
    .put("creado", creado).put("visto", visto).put("vence", vence).put("ip", ip)

  companion object {
    private val HASH = Regex("^[0-9a-f]{64}$")
    fun desde(o: JSONObject?): EquipoLan? {
      if (o == null) return null
      val id = o.opt("id") as? String ?: return null
      val hash = o.opt("hash") as? String ?: return null
      if (!HASH.matches(hash)) return null
      val vence = o.opt("vence") as? Number ?: return null
      return EquipoLan(id, o.optString("nombre", "Equipo"), hash, o.optLong("creado", 0L), o.optLong("visto", 0L), vence.toLong(),
        o.optString("ip", ""), if (o.optString("origen") == "nube") "nube" else "pin", o.optBoolean("tecnico", false),
        (o.opt("ref") as? String)?.ifBlank { null }, (o.opt("app") as? String)?.ifBlank { null }, o.optBoolean("gracia", false),
        (o.opt("venceAntes") as? Number)?.toLong())
    }
  }
}

class EmparejadorLan(private val archivo: File, private val ahora: () -> Long = { System.currentTimeMillis() }) {
  companion object {
    const val PIN_MS = 3 * 60000L
    const val FALLOS_IP = 5
    const val ESPERA_IP_MS = 60000L
    const val FALLOS_MINUTO = 30
    const val MAX_IPS = 1000
    const val FALLOS_POR_PIN = 50
    const val BLOQUEO_PIN_MS = 10 * 60000L
    const val HORA_MS = 3600000L
    const val DIA_MS = 24 * HORA_MS
    const val SEMANA_MS = 7 * DIA_MS
    const val FALLOS_HORA = 100
    const val FALLOS_DIA = 200
    const val FALLOS_SEMANA = 500
    const val VIDA_TOKEN_MS = 30 * DIA_MS      // [Re-QA BAJO-2] PIN: 30 días sin uso, renovables (antes 90)
    const val GRACIA_REEMPLAZO_MS = 10 * 60000L  // [Re-QA BAJO-1] el token anterior de la nube vale 10 min más
    const val VIDA_TECNICO_MS = 8 * HORA_MS     // [LP-F2-M6] token técnico: 8 h, no se renueva
    const val VIDA_NUBE_MS = 24 * HORA_MS       // [QA MEDIO-2] token de la nube: 24 h, no se renueva
    const val USO_RECIENTE_MS = 24 * HORA_MS    // [QA BAJO-2] no se expulsa a quien se usó en las últimas 24 h
    const val MAX_EQUIPOS = 50
    private val azar = SecureRandom()

    fun sha(t: String): String = MessageDigest.getInstance("SHA-256").digest(t.toByteArray(Charsets.UTF_8))
      .joinToString("") { String.format(java.util.Locale.US, "%02x", it.toInt() and 0xff) }

    fun tokenNuevo(): String { val b = ByteArray(32); azar.nextBytes(b); return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b) }
    private fun idNuevo(): String { val b = ByteArray(6); azar.nextBytes(b); return b.joinToString("") { String.format(java.util.Locale.US, "%02x", it.toInt() and 0xff) } }
    fun limpiarNombre(n: String?): String =
      (n ?: "").replace(Regex("[^\\p{L}\\p{N} ._-]"), "").trim().take(40).ifBlank { "Equipo" }

    // ISO-8601 como Date.toISOString() de JS (con milisegundos y Z).
    fun iso(ms: Long): String = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
      .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(ms))
  }

  class Pin(val valor: String, val expira: Long, var fallos: Int = 0, val tecnico: Boolean = false)
  private class RegIp(var fallos: Int = 0, var hasta: Long = 0L)
  class Bloqueo(val hasta: Long, val acumulado: Boolean)

  private val equipos = ArrayList<EquipoLan>()
  private var pin: Pin? = null                 // solo en memoria: existe tras «Emparejar equipo»
  private var pinVencido = false               // el último PIN venció sin usarse -> PIN_VENCIDO
  private var bloqueo: Bloqueo? = null         // en disco
  private val fallos = ArrayList<Long>()       // [QA MEDIO-1] fallos de los últimos 7 días entre PINs. En disco.
  private val porIp = LinkedHashMap<String, RegIp>()
  private val fallosGlobal = ArrayList<Long>()

  init {
    try {
      val j = JSONObject(archivo.readText(Charsets.UTF_8))
      j.optJSONArray("equipos")?.let { a ->
        for (i in 0 until a.length()) { EquipoLan.desde(a.optJSONObject(i))?.let { if (equipos.size < MAX_EQUIPOS) equipos.add(it) } }
      }
      j.optJSONArray("fallos")?.let { a ->
        // Basura o fechas absurdas (más de 1 día en el futuro: nunca envejecerían) se ignoran.
        val desde = ahora() - SEMANA_MS
        val tope = ahora() + DIA_MS
        val l = (0 until a.length()).mapNotNull { (a.opt(it) as? Number)?.toLong() }.filter { it > desde && it <= tope }
        fallos.addAll(l.takeLast(FALLOS_SEMANA))
      }
      j.optJSONObject("bloqueo")?.let { b -> (b.opt("hasta") as? Number)?.let { bloqueo = Bloqueo(it.toLong(), b.optBoolean("acumulado", false) && b.opt("acumulado") == true) } }
    } catch (_: Exception) { /* primera vez o archivo roto: sin equipos */ }
    purgarVencidos()
  }

  // Escritura atómica: tmp + fsync + rename (Files.move ATOMIC_MOVE).
  @Synchronized fun guardar(): Boolean = try {
    val datos = JSONObject().put("equipos", JSONArray().also { a -> equipos.forEach { a.put(it.json()) } })
      .put("fallos", JSONArray(fallos)).put("bloqueo", bloqueo?.let { JSONObject().put("hasta", it.hasta).put("acumulado", it.acumulado) } ?: JSONObject.NULL)
    escribirAtomico(archivo, datos.toString(1))
    true
  } catch (_: Exception) { false /* solo lectura: queda en memoria */ }

  @Synchronized private fun purgarVencidos() {
    val t = ahora()
    if (equipos.removeAll { !(it.vence > t) }) guardar()
  }

  private fun nuevoPin(tecnico: Boolean): Pin {
    val p = Pin(String.format(java.util.Locale.US, "%06d", azar.nextInt(1000000)), ahora() + PIN_MS, 0, tecnico)
    pin = p
    pinVencido = false
    return p
  }

  // PIN vigente o null. NUNCA genera uno: solo «Emparejar equipo» / «Otro PIN» / «Emparejar técnico».
  @Synchronized fun pinVigente(): Pin? {
    val p = pin
    if (p != null && p.expira > ahora()) return p
    if (p != null) pinVencido = true
    pin = null
    return null
  }

  // Apagar el interruptor: el PIN muere (no queda "vencido").
  @Synchronized fun anularPin() { pin = null; pinVencido = false }

  data class Acumulado(val hora: Int, val dia: Int, val semana: Int, val excedido: Boolean)
  @Synchronized fun fallosAcumulados(): Acumulado {
    val t = ahora()
    var h = 0; var d = 0; var s = 0
    for (x in fallos) { if (x > t - SEMANA_MS) s++; if (x > t - DIA_MS) d++; if (x > t - HORA_MS) h++ }
    return Acumulado(h, d, s, h >= FALLOS_HORA || d >= FALLOS_DIA || s >= FALLOS_SEMANA)
  }

  data class EstadoBloqueo(val bloqueado: Boolean, val hasta: Long?, val esperaS: Int, val requiereOtroPin: Boolean, val acumulado: Boolean)
  @Synchronized fun estadoBloqueo(): EstadoBloqueo {
    val b = bloqueo ?: return EstadoBloqueo(false, null, 0, false, false)
    val falta = b.hasta - ahora()
    return EstadoBloqueo(true, b.hasta, if (falta > 0) Math.ceil(falta / 1000.0).toInt() else 0, true, b.acumulado)
  }

  private fun errBloq(error: String, mensaje: String, esperaS: Int, acumulado: Boolean) =
    JSONObject().put("ok", false).put("error", error).put("esperaS", esperaS).put("acumulado", acumulado).put("mensaje", mensaje)

  // Botón «Emparejar equipo» (o «Emparejar técnico»): PIN nuevo por 3 min. Con bloqueo se niega.
  // Devuelve {ok:true} y el PIN se lee con pinVigente(); o {ok:false, error:'PIN_BLOQUEADO', ...}.
  @Synchronized fun pedirPin(tecnico: Boolean = false): JSONObject {
    val b = estadoBloqueo()
    if (b.bloqueado) {
      return errBloq("PIN_BLOQUEADO", if (b.acumulado) "Alguien intentó muchos PIN. Emparejamiento bloqueado: toca «Otro PIN» si eres tú."
        else "Hubo demasiados intentos con PIN errado desde la red. Emparejar está bloqueado: toca «Otro PIN».", b.esperaS, b.acumulado)
    }
    nuevoPin(tecnico)
    return JSONObject().put("ok", true)
  }

  // Botón «Otro PIN». Durante el bloqueo de 10 min se niega. Si había bloqueo, lo levanta y limpia el acumulado.
  @Synchronized fun pedirOtroPin(tecnico: Boolean = false): JSONObject {
    val b = estadoBloqueo()
    if (b.bloqueado && b.esperaS > 0) {
      return errBloq("PIN_BLOQUEADO", "Hubo demasiados intentos con PIN errado desde la red. Podrás pedir otro PIN en " +
        Math.ceil(b.esperaS / 60.0).toInt() + " min.", b.esperaS, b.acumulado)
    }
    if (b.bloqueado) { bloqueo = null; fallos.clear(); guardar() }
    nuevoPin(tecnico)
    return JSONObject().put("ok", true)
  }

  @Synchronized fun intentar(pinDado: String?, nombre: String?, ip: String): JSONObject {
    val t = ahora()
    if (bloqueo != null) {
      val b = estadoBloqueo()
      return errBloq("PIN_BLOQUEADO", "Emparejar está bloqueado por demasiados intentos. Pide en la PC de LevoPrint «Otro PIN»" +
        (if (b.esperaS > 0) " (en " + Math.ceil(b.esperaS / 60.0).toInt() + " min)." else "."), b.esperaS, b.acumulado)
    }
    fallosGlobal.removeAll { it <= t - 60000L }
    if (fallosGlobal.size >= FALLOS_MINUTO) return JSONObject().put("ok", false).put("error", "ESPERA").put("mensaje", "Demasiados intentos en la red. Espera un minuto.").put("esperaS", 60)
    val reg = porIp[ip] ?: RegIp()
    if (reg.hasta > t) return JSONObject().put("ok", false).put("error", "ESPERA").put("mensaje", "Demasiados intentos. Espera un minuto.")
      .put("esperaS", Math.ceil((reg.hasta - t) / 1000.0).toInt())
    val vigente = pinVigente()
      ?: return if (pinVencido) JSONObject().put("ok", false).put("error", "PIN_VENCIDO").put("mensaje", "Ese PIN venció (dura 3 minutos). En la PC de LevoPrint toca «Emparejar equipo» y usa el PIN nuevo.")
        else JSONObject().put("ok", false).put("error", "SIN_PIN").put("mensaje", "En la PC de LevoPrint toca «Emparejar equipo» (con «Imprimir sin internet» encendido) y usa el PIN que muestra.")
    val dado = (pinDado ?: "").replace(Regex("\\D"), "")
    val okPin = dado.length == 6 && MessageDigest.isEqual(dado.toByteArray(Charsets.US_ASCII), vigente.valor.toByteArray(Charsets.US_ASCII))
    if (!okPin) {
      reg.fallos += 1
      if (reg.fallos >= FALLOS_IP) { reg.hasta = t + ESPERA_IP_MS; reg.fallos = 0 }
      if (!porIp.containsKey(ip) && porIp.size >= MAX_IPS) {
        porIp.entries.removeAll { it.value.hasta <= t }
        if (porIp.size >= MAX_IPS) porIp.remove(porIp.keys.first())
      }
      porIp[ip] = reg
      fallosGlobal.add(t)
      vigente.fallos += 1
      fallos.add(t)
      while (fallos.size > FALLOS_SEMANA) fallos.removeAt(0)
      val acum = fallosAcumulados().excedido
      val anulado = vigente.fallos >= FALLOS_POR_PIN
      if (acum || anulado) {
        pin = null
        bloqueo = Bloqueo(if (anulado) t + BLOQUEO_PIN_MS else t, acum)
      }
      guardar()
      if (acum) return errBloq("PIN_BLOQUEADO", "Demasiados intentos con PIN errado: emparejar queda bloqueado. Pide en la PC de LevoPrint «Otro PIN».",
        if (anulado) (BLOQUEO_PIN_MS / 1000).toInt() else 0, true)
      if (anulado) return JSONObject().put("ok", false).put("error", "PIN_ANULADO").put("esperaS", (BLOQUEO_PIN_MS / 1000).toInt())
        .put("mensaje", "Demasiados intentos: el PIN se anuló y emparejar queda bloqueado 10 minutos. Luego pide en la PC de LevoPrint «Otro PIN».")
      return JSONObject().put("ok", false).put("error", "PIN_INVALIDO").put("mensaje", "PIN incorrecto. Revisa el que muestra LevoPrint.")
    }
    porIp.remove(ip)
    pin = null                                  // un solo uso
    pinVencido = false
    if (!liberarLugar()) return JSONObject().put("ok", false).put("error", "DEMASIADOS_EQUIPOS")
      .put("mensaje", "LevoPrint ya tiene el máximo de equipos en uso. Quita uno que no se use en esta pantalla.")
    val token = tokenNuevo()
    val vida = if (vigente.tecnico) VIDA_TECNICO_MS else VIDA_TOKEN_MS
    val eq = EquipoLan(idNuevo(), limpiarNombre(nombre), sha(token), t, t, t + vida, ip, "pin", vigente.tecnico)
    equipos.add(eq)
    guardar()
    // El token va SOLO en esta respuesta (nunca al log ni al disco).
    return JSONObject().put("ok", true).put("token", token).put("vence", iso(eq.vence))
      .put("equipo", JSONObject().put("id", eq.id).put("nombre", eq.nombre)).also { if (eq.tecnico) it.put("tecnico", true) }
  }

  // Con 50 equipos se libera el que lleva más tiempo sin usarse, nunca un técnico vigente ni uno usado en las últimas
  // 24 h (QA BAJO-2). false = no hay a quién liberar (el nuevo se rechaza con motivo).
  private fun liberarLugar(): Boolean {
    val t = ahora()
    while (equipos.size >= MAX_EQUIPOS) {
      val libre = equipos.filter { it.gracia || (!(it.tecnico && it.vence > t) && t - it.visto >= USO_RECIENTE_MS) }.minByOrNull { it.visto }
        ?: return false
      equipos.remove(libre)
    }
    return true
  }

  // [LP-F2-M1] Equipo de la nube para (app, ref): crea o REEMPLAZA (misma ref). Devuelve (token, vence) o null si
  // está lleno. [QA MEDIO-2] Vence a las 24 h y no se renueva con el uso.
  @Synchronized fun crearDeNube(app: String, ref: String, nombre: String?): Pair<String, Long>? {
    val t = ahora()
    // [Re-QA BAJO-1] El anterior de esa ref NO se borra: queda en gracia (10 min o hasta que se use el nuevo).
    equipos.removeAll { it.origen == "nube" && it.ref == ref && it.app == app && it.gracia }
    val previos = equipos.filter { it.origen == "nube" && it.ref == ref && it.app == app }
    for (e in previos) { e.gracia = true; e.venceAntes = e.vence; e.vence = minOf(e.vence, t + GRACIA_REEMPLAZO_MS) }
    if (!liberarLugar()) { restaurarGracia(app, ref); guardar(); return null }
    val token = tokenNuevo()
    val eq = EquipoLan(idNuevo(), limpiarNombre(nombre), sha(token), t, t, t + VIDA_NUBE_MS, "", "nube", false, ref, app)
    equipos.add(eq)
    guardar()
    return token to eq.vence
  }

  // Los equipos en gracia de esa ref vuelven a su vencimiento de antes (el reemplazo no se concretó).
  private fun restaurarGracia(app: String, ref: String) {
    for (e in equipos) if (e.origen == "nube" && e.ref == ref && e.app == app && e.gracia) {
      e.venceAntes?.let { e.vence = it }
      e.gracia = false; e.venceAntes = null
    }
  }

  // [Re-QA2 BAJO-1] El token nuevo no se pudo cifrar/entregar: se quita el nuevo (por su token) y el anterior
  // vuelve a valer como antes. Mismo patrón que el caso «lleno».
  @Synchronized fun deshacerNube(app: String, ref: String, tokenNuevo: String) {
    val h = sha(tokenNuevo)
    equipos.removeAll { it.hash == h }
    restaurarGracia(app, ref)
    guardar()
  }

  // [LP-F2-M1] revocados: quita los equipos de la nube de esa ref (efecto inmediato).
  @Synchronized fun quitarRef(app: String, ref: String): Boolean {
    val q = equipos.removeAll { it.origen == "nube" && it.ref == ref && it.app == app }
    if (q) guardar()
    return q
  }

  @Synchronized fun validar(token: String?): EquipoLan? {
    if (token == null || token.length < 20 || token.length > 100) return null
    val h = sha(token).toByteArray(Charsets.US_ASCII)
    val t = ahora()
    for (e in equipos) {
      if (MessageDigest.isEqual(h, e.hash.toByteArray(Charsets.US_ASCII))) {
        if (!(e.vence > t)) { purgarVencidos(); return null }
        // Uso = renovación (como mucho una vez por hora). [LP-F2-M6] El técnico NO se renueva.
        // [QA MEDIO-2] El de la nube tampoco se renueva (24 h fijas).
        val fijo = e.tecnico || e.origen == "nube"
        if (!fijo && t - e.visto > HORA_MS) { e.visto = t; e.vence = t + VIDA_TOKEN_MS; guardar() }
        else if (fijo && t - e.visto > HORA_MS) { e.visto = t; guardar() }
        // [Re-QA BAJO-1] Primer uso del token nuevo de la nube: el anterior (en gracia) se va ya.
        if (e.origen == "nube" && !e.gracia && equipos.removeAll { it !== e && it.origen == "nube" && it.ref == e.ref && it.app == e.app && it.gracia }) guardar()
        return e
      }
    }
    return null
  }

  @Synchronized fun quitar(id: String): Boolean {
    val q = equipos.removeAll { it.id == id }
    if (q) guardar()
    return q
  }

  @Synchronized fun lista(): List<EquipoLan> { purgarVencidos(); return equipos.toList() }
}

// Escritura atómica compartida (diario, equipos, rutas, huellas): tmp + fsync + Files.move.
fun escribirAtomico(archivo: File, texto: String) {
  archivo.parentFile?.mkdirs()
  val tmp = File(archivo.path + ".tmp")
  FileOutputStream(tmp).use { o -> o.write(texto.toByteArray(Charsets.UTF_8)); o.flush(); o.fd.sync() }
  try {
    Files.move(tmp.toPath(), archivo.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
    Files.move(tmp.toPath(), archivo.toPath(), StandardCopyOption.REPLACE_EXISTING)
  }
}
