package dev.levo.levoprint

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// ============================================================
// [LP-F2-M3 · APK] Reencontrar la impresora de red por su huella (docs/F2_IMPRESION_LOCAL.md §12.3).
// ------------------------------------------------------------
// Android 10+ no deja leer la MAC de otros equipos (la tabla ARP está cerrada), así que la huella del APK es:
//   · nombre: el nombre DNS inverso de la IP (PTR). Muchos routers del local se lo dan a los equipos por DHCP
//     (p. ej. «EPSON1A2B3C.lan»). Se aprende al asignar y cuando un papel sale bien (como mucho cada 10 min).
//     Si la resolución devuelve la misma IP, no hay nombre. mDNS (.local) no se consulta: el resolver de Android
//     no hace PTR por mDNS (pendiente: NsdManager, si hiciera falta).
//   · fabricante / modelo / serie: por GS I (66/67/68, respuesta «_texto\0» de las ESC/POS tipo Epson), SOLO al asignar
//     y en «Técnico». RIESGO: una impresora barata que no entiende GS I puede imprimir basura (letras sueltas) o
//     quedarse esperando; por eso NO va en cada papel ni en el barrido.
// Cuando un papel no sale porque la impresora NO CONTESTA (conexión rechazada o sin respuesta ANTES de mandar un byte;
// nunca un DUDOSO) y esa IP tiene huella con NOMBRE: barrido del 9100 de la red propia; si la misma huella aparece en
// otra IP, se anota la MOVIDA y el papel se reintenta UNA vez allí. Máximo un barrido cada 2 min por impresora.
// El barrido compara solo el nombre DNS (la serie necesitaría GS I a impresoras ajenas: no). Sin nombre no hay M3.
// La movida vale hasta que la nube trae la IP nueva (Lan corrige con <pfx>_agente_estacion_elegir) o 30 días.
// Archivo levoprint-huellas.json: {v:1, porDestino:{"ip:puerto":{nombre?, fabricante?, modelo?, serie?, ts}},
//   movidas:{"ipVieja:puerto":{ip, puerto, nombre?, ts}}}.
// ============================================================

data class Huella(val nombre: String? = null, val fabricante: String? = null, val modelo: String? = null, val serie: String? = null, val ts: Long = 0L) {
  val vacia: Boolean get() = nombre == null && fabricante == null && modelo == null && serie == null
  fun json(): JSONObject = JSONObject().also { o ->
    nombre?.let { o.put("nombre", it) }; fabricante?.let { o.put("fabricante", it) }
    modelo?.let { o.put("modelo", it) }; serie?.let { o.put("serie", it) }; o.put("ts", ts)
  }
  // Para /v1/tecnico/estado: {mac?, nombre?, modelo?} (el APK no tiene MAC).
  fun publica(): JSONObject = JSONObject().also { o -> nombre?.let { o.put("nombre", it) }; modelo?.let { o.put("modelo", it) }; serie?.let { o.put("serie", it) } }
  companion object {
    fun desde(o: JSONObject?): Huella? {
      if (o == null) return null
      fun s(k: String) = (o.opt(k) as? String)?.trim()?.ifBlank { null }?.take(80)
      return Huella(s("nombre"), s("fabricante"), s("modelo"), s("serie"), o.optLong("ts", 0L)).takeIf { !it.vacia }
    }
  }
}

data class Movida(val desde: String, val ip: String, val puerto: Int, val nombre: String?, val ts: Long) {
  fun json(): JSONObject = JSONObject().put("ip", ip).put("puerto", puerto).put("ts", ts).also { o -> nombre?.let { o.put("nombre", it) } }
}

class Huellas(private val archivo: File?, private val ahora: () -> Long = { System.currentTimeMillis() }) {
  companion object {
    const val BARRIDO_CADA_MS = 2 * 60000L
    const val APRENDER_CADA_MS = 10 * 60000L
    const val VIDA_MOVIDA_MS = 30L * 86400000L

    fun clave(ip: String, puerto: Int) = "$ip:$puerto"

    // ¿Es la misma impresora? Nombre DNS igual (sin mayúsculas) o serie igual. El modelo solo no basta
    // (dos impresoras iguales en el mismo local).
    fun coincide(a: Huella?, b: Huella?): Boolean {
      if (a == null || b == null) return false
      if (a.nombre != null && b.nombre != null && a.nombre.equals(b.nombre, ignoreCase = true)) return true
      return a.serie != null && b.serie != null && a.serie == b.serie
    }

    // Nombre DNS inverso de la IP (PTR) con tope de tiempo. null si no hay o si vuelve la misma IP.
    fun nombreDns(ip: String, ms: Long = 2000L): String? {
      if (!LanRed.esIpv4(ip)) return null
      val ex = Executors.newSingleThreadExecutor()
      return try {
        val f = ex.submit(Callable {
          val b = ip.split(".").map { it.toInt().toByte() }.toByteArray()
          InetAddress.getByAddress(b).canonicalHostName
        })
        val n = f.get(ms, TimeUnit.MILLISECONDS)?.trim()?.trimEnd('.')
        if (n.isNullOrBlank() || n == ip || LanRed.esIpv4(n)) null else n.lowercase().take(80)
      } catch (_: Exception) { null } finally { ex.shutdownNow() }
    }

    // Respuesta de GS I n de tipo «_texto\0» (Epson y compatibles). null si no contesta así.
    private fun leerGsI(inp: InputStream): String? {
      val primero = inp.read()
      if (primero != 0x5F) return null
      val sb = StringBuilder()
      while (sb.length < 80) {
        val b = inp.read()
        if (b <= 0) break
        if (b in 0x20..0x7E) sb.append(b.toChar())
      }
      return sb.toString().trim().ifBlank { null }
    }

    // [LP-F2-M3] Fabricante / modelo / serie por GS I 66/67/68. SOLO al asignar y en Técnico (ver el RIESGO arriba).
    fun gsI(ip: String, puerto: Int = 9100, ms: Int = 1500): Triple<String?, String?, String?> {
      var fab: String? = null; var mod: String? = null; var ser: String? = null
      try {
        Socket().use { s ->
          s.connect(InetSocketAddress(ip, puerto), ms)
          s.soTimeout = ms
          val out = s.getOutputStream(); val inp = s.getInputStream()
          for ((n, i) in listOf(0x42 to 0, 0x43 to 1, 0x44 to 2)) {
            out.write(byteArrayOf(29, 0x49, n.toByte())); out.flush()
            val v = try { leerGsI(inp) } catch (_: Exception) { null }
            when (i) { 0 -> fab = v; 1 -> mod = v; else -> ser = v }
            if (v == null && i == 0) break   // no entiende GS I extendido: no se insiste
          }
        }
      } catch (_: Exception) {}
      return Triple(fab, mod, ser)
    }
  }

  private val porDestino = LinkedHashMap<String, Huella>()
  private val movidas = LinkedHashMap<String, Movida>()
  private val ultimoBarrido = HashMap<String, Long>()
  private val ultimoAprender = HashMap<String, Long>()

  init {
    try {
      val j = JSONObject(archivo!!.readText(Charsets.UTF_8))
      j.optJSONObject("porDestino")?.let { o -> for (k in o.keys()) Huella.desde(o.optJSONObject(k))?.let { porDestino[k] = it } }
      j.optJSONObject("movidas")?.let { o ->
        for (k in o.keys()) {
          val m = o.optJSONObject(k) ?: continue
          val ip = m.opt("ip") as? String ?: continue
          if (!LanRed.esIpLan(ip)) continue
          movidas[k] = Movida(k, ip, m.optInt("puerto", 9100), (m.opt("nombre") as? String)?.ifBlank { null }, m.optLong("ts", 0L))
        }
      }
    } catch (_: Exception) { /* primera vez o archivo roto */ }
  }

  @Synchronized private fun guardar() {
    val f = archivo ?: return
    try {
      val pd = JSONObject(); for ((k, h) in porDestino) pd.put(k, h.json())
      val mv = JSONObject(); for ((k, m) in movidas) mv.put(k, m.json())
      escribirAtomico(f, JSONObject().put("v", 1).put("porDestino", pd).put("movidas", mv).toString())
    } catch (_: Exception) {}
  }

  @Synchronized fun huella(ip: String, puerto: Int): Huella? = porDestino[clave(ip, puerto)]

  // Guarda la huella (lo nuevo pisa lo que traiga; lo que no trae se conserva).
  @Synchronized fun aprender(ip: String, puerto: Int, h: Huella) {
    if (h.vacia) return
    val k = clave(ip, puerto)
    val prev = porDestino[k]
    val nueva = Huella(h.nombre ?: prev?.nombre, h.fabricante ?: prev?.fabricante, h.modelo ?: prev?.modelo, h.serie ?: prev?.serie, ahora())
    if (prev != null && prev.copy(ts = 0) == nueva.copy(ts = 0) && ahora() - prev.ts < APRENDER_CADA_MS) return
    porDestino[k] = nueva
    guardar()
  }

  // ¿Toca aprender el nombre DNS tras un papel que salió? (como mucho cada 10 min por impresora)
  @Synchronized fun tocaAprender(ip: String, puerto: Int): Boolean {
    val k = clave(ip, puerto)
    val t = ahora()
    if (t - (ultimoAprender[k] ?: 0L) < APRENDER_CADA_MS) return false
    ultimoAprender[k] = t
    return true
  }

  // Movida vigente de ip:puerto (o null). Vencida a los 30 días: se borra.
  @Synchronized fun movidaDe(ip: String, puerto: Int): Movida? {
    val k = clave(ip, puerto)
    val m = movidas[k] ?: return null
    if (ahora() - m.ts > VIDA_MOVIDA_MS) { movidas.remove(k); guardar(); return null }
    return m
  }

  @Synchronized fun mover(ipVieja: String, puerto: Int, ipNueva: String, puertoNuevo: Int) {
    val k = clave(ipVieja, puerto)
    val h = porDestino[k]
    movidas[k] = Movida(k, ipNueva, puertoNuevo, h?.nombre, ahora())
    if (h != null) porDestino[clave(ipNueva, puertoNuevo)] = h.copy(ts = ahora())
    guardar()
  }

  // La nube ya tiene la IP nueva: la movida sobra (si otra impresora toma la IP vieja, no se la desvía).
  @Synchronized fun quitarMovida(ipVieja: String, puerto: Int) { if (movidas.remove(clave(ipVieja, puerto)) != null) guardar() }

  // Máximo un barrido cada 2 min por impresora. true = se puede (y se anota).
  @Synchronized fun puedeBarrer(ip: String, puerto: Int): Boolean {
    val k = clave(ip, puerto)
    val t = ahora()
    if (t - (ultimoBarrido[k] ?: Long.MIN_VALUE / 2) < BARRIDO_CADA_MS) return false
    ultimoBarrido[k] = t
    return true
  }

  @Synchronized fun todas(): Map<String, Huella> = porDestino.toMap()
  @Synchronized fun todasMovidas(): Map<String, Movida> = movidas.toMap()
}
