package dev.levo.levoprint

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket

// ============================================================
// [LP-F2-M4 · M6 · APK] Herramientas del técnico (docs/F2_IMPRESION_LOCAL.md §12.4).
// ------------------------------------------------------------
// · identificar: GET http://ip/ con tope de 2 s y la marca por el <title> y la cabecera Server
//   (epson | star | xprinter | generica | desconocida). Va por Socket propio (HTTP/1.0 mínimo), no por
//   HttpURLConnection: Android 9+ bloquea el HTTP en claro de HttpURLConnection por defecto.
// · cambiar_ip (base segura): valida que ip y nueva sean IPv4 privadas de la MISMA red que este equipo, que nueva no
//   sea la de este equipo ni la de red / difusión (.0 / .255), que ip conteste en el 9100 y que NADIE conteste en nueva.
//   HOY NINGUNA MARCA TIENE COMANDO AUTOMÁTICO VERIFICADO con la impresora real: responde MARCA_SIN_HERRAMIENTA +
//   los pasos por marca (página web de la impresora o la herramienta del fabricante). Los comandos por marca se
//   agregan en HERRAMIENTAS (punto de extensión) SOLO después de probarlos con hardware (docs/GUIA_TECNICA_RED.md).
// ============================================================

// Punto de extensión: un cambiador de IP por marca, verificado con la impresora real. Hoy la lista está VACÍA.
interface HerramientaIp {
  val marca: String
  // Devuelve null si quedó; si no, el código de error. Debe confirmar con la impresora que tomó la IP nueva.
  fun cambiar(ip: String, nueva: String, mascara: String?, puerta: String?): String?
}

object Tecnico {
  val HERRAMIENTAS: List<HerramientaIp> = emptyList()

  data class Web(val responde: Boolean, val titulo: String?, val server: String?)

  // GET http://ip/ (puerto 80) con 2 s en total. Lee como mucho 32 KB.
  fun web(ip: String, ms: Int = 2000): Web {
    if (!LanRed.esIpLan(ip)) return Web(false, null, null)
    return try {
      Socket().use { s ->
        val fin = System.currentTimeMillis() + ms
        s.connect(InetSocketAddress(ip, 80), ms)
        s.soTimeout = maxOf(200, (fin - System.currentTimeMillis()).toInt())
        s.getOutputStream().apply { write(("GET / HTTP/1.0\r\nHost: " + ip + "\r\nUser-Agent: LevoPrint\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)); flush() }
        val buf = ByteArrayOutputStream()
        val inp = s.getInputStream()
        val b = ByteArray(4096)
        while (buf.size() < 32768 && System.currentTimeMillis() < fin) {
          val n = try { inp.read(b) } catch (_: Exception) { -1 }
          if (n < 0) break
          buf.write(b, 0, n)
        }
        val txt = String(buf.toByteArray(), Charsets.ISO_8859_1)
        if (!txt.startsWith("HTTP/")) return Web(false, null, null)
        val cab = txt.substringBefore("\r\n\r\n")
        val server = Regex("(?im)^server:\\s*(.+)$").find(cab)?.groupValues?.get(1)?.trim()?.take(80)
        val titulo = Regex("(?is)<title[^>]*>(.*?)</title>").find(txt)?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim()?.take(80)
        Web(true, titulo?.ifBlank { null }, server?.ifBlank { null })
      }
    } catch (_: Exception) { Web(false, null, null) }
  }

  // Marca por lo que dice la página web y/o GS I. Sin web ni GS I -> desconocida; con algo pero sin marca -> generica.
  fun marcaDe(titulo: String?, server: String?, fabricante: String?, modelo: String?, respondio: Boolean): String {
    val t = listOfNotNull(titulo, server, fabricante, modelo).joinToString(" ").lowercase()
    return when {
      "epson" in t -> "epson"
      Regex("\\bstar\\b|star micronics|starprnt|tsp\\d|mc-print|mcp\\d").containsMatchIn(t) -> "star"
      "xprinter" in t || Regex("\\bxp-?\\d").containsMatchIn(t) -> "xprinter"
      respondio -> "generica"
      else -> "desconocida"
    }
  }

  // Guía por marca (sin comandos automáticos: ninguno está verificado con hardware).
  fun pasos(marca: String, ip: String, nueva: String?, web: Boolean): JSONArray {
    val n = nueva ?: "la IP nueva"
    val l = ArrayList<String>()
    if (web) l.add("Abre http://$ip/ en un navegador de un equipo conectado a la misma red del local.")
    when (marca) {
      "epson" -> {
        if (!web) l.add("Las Epson TM traen página web en http://$ip/ (si no abre, usa «EpsonNet Config» o «TM Utility» del fabricante).")
        l.add("Entra a Configuración de red › TCP/IP (usuario y clave de fábrica: los de la etiqueta o el manual).")
        l.add("Cambia la IP a $n (o activa DHCP y reserva la IP en el router por la MAC de la impresora). Guarda y reinicia la impresora.")
      }
      "star" -> {
        if (!web) l.add("Las Star traen página web en http://$ip/ (clave de fábrica habitual: «public»), o usa «Star Quick Setup Utility».")
        l.add("Entra a Network Configuration › TCP/IP, cambia la IP a $n, guarda («Save» y «Configuration Printing»).")
      }
      "xprinter", "generica" -> {
        if (!web) l.add("Muchas chinas / Xprinter no tienen página web: usa la herramienta del fabricante («Printer Tool» / «Xprinter Net Set») desde una PC con Windows en la misma red.")
        l.add("En la herramienta busca la impresora por su IP actual ($ip), escribe la IP nueva $n, la máscara y la puerta de enlace, y aplica.")
        l.add("Apaga y prende la impresora y saca la autoprueba (botón FEED al encender) para ver la IP nueva.")
      }
      else -> {
        l.add("No se reconoció la marca. Saca la autoprueba de la impresora (botón FEED al encenderla): ahí sale la marca, el modelo y la IP.")
        l.add("Con la marca, usa su página web (si abre http://$ip/) o la herramienta del fabricante para poner la IP $n.")
      }
    }
    l.add("Luego, en LevoPrint, elige de nuevo la impresora de cada estación (o espera: LevoPrint la reencuentra sola si tiene huella).")
    return JSONArray(l)
  }

  // ---- Validación de cambiar_ip (pura: la prueba TecnicoTest) ----
  // ifaces = (ip propia, largo de prefijo). Devuelve el código de error o null si los datos sirven.
  private fun red(ip: String, prefijo: Int): Pair<Long, Long> {
    val n = BusquedaLogica.ipANum(ip)
    val p = prefijo.coerceIn(8, 30)
    val mascara = (0xFFFFFFFFL shl (32 - p)) and 0xFFFFFFFFL
    val r = n and mascara
    return r to (r or (mascara.inv() and 0xFFFFFFFFL))
  }

  fun mascaraValida(m: String?): Boolean {
    if (m == null) return true
    val n = BusquedaLogica.ipANum(m)
    if (n <= 0) return false
    val inv = n.inv() and 0xFFFFFFFFL
    return (inv and (inv + 1)) == 0L && n != 0xFFFFFFFFL
  }

  fun validarCambio(ip: String?, nueva: String?, mascara: String?, puerta: String?, ifaces: List<Pair<String, Int>>): String? {
    if (ip == null || nueva == null || !LanRed.esIpLan(ip) || !LanRed.esIpLan(nueva) || ip == nueva) return "IP_INVALIDA"
    if (!mascaraValida(mascara)) return "IP_INVALIDA"
    if (puerta != null && !LanRed.esIpLan(puerta)) return "IP_INVALIDA"
    if (ifaces.any { it.first == nueva }) return "IP_INVALIDA"
    val ultimo = nueva.substringAfterLast('.').toInt()
    if (ultimo == 0 || ultimo == 255) return "IP_INVALIDA"
    val propia = ifaces.firstOrNull { (yo, pre) -> LanRed.esIpLan(yo) && red(yo, pre).first == red(ip, pre).first && red(yo, pre).first == red(nueva, pre).first }
      ?: return "OTRA_RED"
    val (r, dif) = red(propia.first, propia.second)
    val nn = BusquedaLogica.ipANum(nueva)
    if (nn == r || nn == dif) return "IP_INVALIDA"
    if (puerta != null && red(puerta, propia.second).first != r) return "OTRA_RED"
    return null
  }

  // ¿Alguien contesta en esa IP? (9100, 80 o ping). Android no deja leer la tabla ARP: se usan sondeos.
  fun ipOcupada(ip: String): Boolean {
    if (abierto(ip, 9100, 500) || abierto(ip, 80, 500)) return true
    return try { java.net.InetAddress.getByName(ip).isReachable(700) } catch (_: Exception) { false }
  }

  fun abierto(ip: String, puerto: Int, ms: Int = 1500): Boolean = try {
    Socket().use { s -> s.connect(InetSocketAddress(ip, puerto), ms); true }
  } catch (_: Exception) { false }

  // Identificar: marca, modelo, web y huella (incluye GS I: estamos en Técnico).
  fun identificar(ip: String, huellas: Huellas?): JSONObject {
    if (!LanRed.esIpLan(ip)) return JSONObject().put("ok", false).put("error", "IP_INVALIDA").put("status", 400)
    val w = web(ip)
    val impresora = abierto(ip, 9100)
    val (fab, mod, ser) = if (impresora) Huellas.gsI(ip) else Triple(null, null, null)
    val nombre = Huellas.nombreDns(ip)
    val h = Huella(nombre, fab, mod, ser, System.currentTimeMillis())
    if (impresora && !h.vacia) huellas?.aprender(ip, 9100, h)
    val marca = marcaDe(w.titulo, w.server, fab, mod, w.responde || fab != null || mod != null)
    val r = JSONObject().put("ok", true).put("ip", ip).put("marca", marca).put("herramienta", if (w.responde) "WEB" else "NINGUNA")
    (mod ?: w.titulo)?.let { r.put("modelo", it) }
    if (w.responde) r.put("web", "http://$ip/")
    if (!h.vacia) r.put("huella", h.publica())
    if (!impresora && !w.responde) r.put("aviso", "Esa IP no contesta como impresora (9100 cerrado).")
    return r
  }

  // cambiar_ip: validaciones y, hoy, MARCA_SIN_HERRAMIENTA con los pasos. status va en el JSON (lo quita el servidor).
  fun cambiarIp(b: JSONObject, ifaces: List<Pair<String, Int>>, huellas: Huellas?,
                responde: (String) -> Boolean = { abierto(it, 9100) }, ocupada: (String) -> Boolean = { ipOcupada(it) },
                identificar: (String) -> JSONObject = { identificar(it, huellas) }): JSONObject {
    fun s(k: String) = (if (b.isNull(k)) null else b.opt(k) as? String)?.trim()?.ifBlank { null }
    val ip = s("ip"); val nueva = s("nueva"); val mascara = s("mascara"); val puerta = s("puerta")
    validarCambio(ip, nueva, mascara, puerta, ifaces)?.let {
      return JSONObject().put("ok", false).put("error", it).put("status", 400)
        .put("mensaje", if (it == "OTRA_RED") "La impresora y la IP nueva tienen que estar en la misma red que este equipo." else "Revisa las IP: tienen que ser de la red del local y la nueva no puede ser .0, .255 ni la de este equipo.")
    }
    if (!responde(ip!!)) return JSONObject().put("ok", false).put("error", "IMPRESORA_NO_RESPONDE").put("status", 502)
      .put("mensaje", "La impresora no contesta en $ip (puerto 9100).")
    if (ocupada(nueva!!)) return JSONObject().put("ok", false).put("error", "IP_OCUPADA").put("status", 409)
      .put("mensaje", "Ya hay un equipo que contesta en $nueva: elige otra IP libre (fuera del rango del DHCP del router).")
    val id = identificar(ip)
    val marca = id.optString("marca", "desconocida")
    val web = id.has("web")
    val h = HERRAMIENTAS.firstOrNull { it.marca == marca }
    if (h != null) {
      val e = h.cambiar(ip, nueva, mascara, puerta)
      return if (e == null) JSONObject().put("ok", true).put("ip", nueva).put("marca", marca)
        else JSONObject().put("ok", false).put("error", e).put("status", 502).put("marca", marca)
    }
    val r = JSONObject().put("ok", false).put("error", "MARCA_SIN_HERRAMIENTA").put("status", 409).put("marca", marca)
      .put("pasos", pasos(marca, ip, nueva, web))
      .put("mensaje", "LevoPrint todavía no cambia la IP de esta marca solo: sigue los pasos.")
    if (web) r.put("web", "http://$ip/")
    return r
  }
}
