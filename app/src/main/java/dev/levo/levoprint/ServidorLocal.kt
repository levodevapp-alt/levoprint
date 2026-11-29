package dev.levo.levoprint

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

// ============================================================
// [LP-O02 · APK] Servidor de la red del local (:9120) en Android.
// ------------------------------------------------------------
// PORQUE: sin internet en el local la impresora a un metro no imprime (D'Amour, 16-oct). Con este servidor
// la caja / el mozo mandan el papel directo por la LAN al celular o tablet que tiene LevoPrint.
// Mismo contrato EXACTO que el .exe (agente/lib/servidorLan.js; docs/LP_O02_IMPRESION_LAN.md §2 y §3):
//   GET  /v1/hola       -> { ok, app:'levoprint', version, equipo (15 car.), emparejable }   (sin token)
//   POST /v1/emparejar  { pin, nombre } -> 200 {ok, token, vence, equipo} | 401 | 429 ESPERA | 423 PIN_BLOQUEADO
//   GET  /v1/estado     -> { ok, version, nube, equipo, estaciones:[...] }
//   POST /v1/imprimir   { jobId, estacion, tipo, payload, reimpresion?, app? }
//   POST /v1/prueba     { estacion, app? }
//   GET  /v1/diario     -> { ok, recientes:[...] }
//   [LP-F2-M6] /v1/tecnico/* (docs/F2_IMPRESION_LOCAL.md §12.4): solo token técnico; un token normal -> 403 SOLO_TECNICO.
// Seguridad (igual que el .exe):
//   · IP de origen solo privada (10/8, 172.16/12, 192.168/16) o loopback; 100.64/10, 169.254, IPv6 y públicas -> 403 sin cuerpo;
//   · Host = IP literal, localhost o <nombre>.local (corta el DNS rebinding) -> 421;
//   · CORS solo https://levodev.app y https://*.levodev.app, origen exacto + Vary: Origin, NUNCA "*";
//     preflight 204 con Access-Control-Allow-Private-Network: true (Chrome PNA/LNA); el APK no acepta orígenes extra;
//   · token por equipo (EmparejarLan); cuerpo máx. 64 KB; cabeceras 10 s; pedido 30 s; Connection: close;
//   · errores sin detalle crudo de red ni de Android (eso va solo a PrintService.ultimoLog).
// HTTP/1.1 mínimo hecho a mano con ServerSocket (sin dependencias nuevas en el APK): un pedido por conexión.
// RIESGO ACEPTADO: HTTP en claro dentro de la red del local (ver docs/LP_O02_IMPRESION_LAN.md §3).
// ============================================================

// Reglas de red puras (sin Android: las prueban ServidorLocalTest y LanReglasTest).
object LanRed {
  const val PUERTO_LAN = 9120
  const val PUERTOS_EXTRA = 4
  const val MAX_CUERPO = 64 * 1024
  private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
  private val ORIGEN_LEVO = Regex("^https://([a-z0-9-]+\\.)*levodev\\.app$")
  private val HOST_LOCAL = Regex("^[a-z0-9-]{1,63}\\.local$")

  fun limpiarIp(addr: String?): String {
    var a = (addr ?: "").trim()
    if (a.startsWith("/")) a = a.substring(1)                       // InetAddress.toString() trae "/"
    if (a.lowercase().startsWith("::ffff:")) a = a.substring(7)     // IPv4 mapeada en IPv6
    return a
  }

  fun esIpv4(a: String?): Boolean {
    val m = IPV4.matchEntire(a ?: "") ?: return false
    return (1..4).all { (m.groupValues[it].toIntOrNull() ?: 999) <= 255 }
  }

  // IP privada del LOCAL: 10/8, 172.16/12, 192.168/16. 100.64/10 no (CGNAT, datos móviles).
  fun esIpLan(a: String?): Boolean {
    if (!esIpv4(a)) return false
    val p = a!!.split(".").map { it.toInt() }
    return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
  }

  // Origen aceptado: LAN o el mismo equipo (127/8, ::1).
  fun origenIpPermitido(addr: String?): Boolean {
    val a = limpiarIp(addr).lowercase().substringBefore('%')
    if (a == "::1" || a == "0:0:0:0:0:0:0:1") return true
    if (esIpv4(a) && a.startsWith("127.")) return true
    return esIpLan(a)
  }

  fun hostSinPuerto(host: String?): String {
    val h = (host ?: "").trim().lowercase()
    if (h.startsWith("[")) { val f = h.indexOf(']'); return if (f > 0) h.substring(1, f) else "" }
    return h.replace(Regex(":\\d+$"), "")
  }

  fun hostPermitido(host: String?): Boolean {
    val h = hostSinPuerto(host)
    if (h.isEmpty()) return false
    if (h == "localhost" || HOST_LOCAL.matches(h)) return true
    return esIpv4(h) || h == "::1"
  }

  // Solo https://levodev.app y https://*.levodev.app (el APK, como el .exe, no acepta orígenes extra).
  fun origenPermitido(origin: String?): Boolean {
    val o = (origin ?: "").trim().lowercase()
    return o.isNotEmpty() && ORIGEN_LEVO.matches(o)
  }

  // IPv4 privadas de las interfaces de este equipo (para el latido): máximo 4.
  fun ipsLan(ips: List<String>): List<String> = ips.filter { esIpLan(it) }.distinct().take(4)

  fun esJson(ct: String?): Boolean = Regex("^application/json\\s*(;|$)", RegexOption.IGNORE_CASE).containsMatchIn(ct ?: "")
}

// Pedido ya leído del socket. cuerpo = null + muyGrande = true si el Content-Length pasa de 64 KB (no se lee).
class PedidoLan(
  val metodo: String, val ruta: String, val cab: Map<String, String>,
  val cuerpo: ByteArray? = null, val muyGrande: Boolean = false
)

// Respuesta: sinCuerpo = 403 de IP no permitida (ni JSON ni CORS).
class RespuestaLan(val codigo: Int, val json: JSONObject?, val cabeceras: Map<String, String>, val sinCuerpo: Boolean = false)

// Respuesta de un manejador: status HTTP + cuerpo JSON.
data class RespLan(val status: Int, val json: JSONObject)

// Lo que el servidor le pide a LevoPrint (Lan.kt en el APK; un doble en las pruebas).
interface ManejadoresLan {
  fun hola(): Pair<String, Boolean>                    // (nombre del equipo, emparejable)
  fun bloqueado(): Boolean                             // todas las apps desactivadas en la consola
  fun estado(eq: EquipoLan, ip: String): JSONObject
  fun diario(eq: EquipoLan, ip: String): JSONObject
  fun prueba(b: JSONObject, eq: EquipoLan, ip: String): RespLan
  fun imprimir(b: JSONObject, eq: EquipoLan, ip: String): RespLan
  // [LP-F2-M6] ruta sin el prefijo "/v1/tecnico/" (estado, buscar, prueba, identificar, cambiar_ip, quitar_equipo).
  // null = ruta desconocida (404).
  fun tecnico(metodo: String, ruta: String, b: JSONObject, eq: EquipoLan, ip: String): RespLan?
  fun log(t: String) {}
}

class ServidorLocal(
  private val emparejador: EmparejadorLan,
  private val version: String,
  private val m: ManejadoresLan
) {
  @Volatile var puerto: Int? = null
    private set
  @Volatile var error: String? = null
  private var server: ServerSocket? = null
  private var pool: ExecutorService? = null
  private var reloj: ScheduledExecutorService? = null
  private val abiertas: MutableSet<Socket> = java.util.Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

  val escuchando: Boolean get() = server?.isClosed == false

  companion object {
    const val CABECERAS_MS = 10000
    const val PEDIDO_MS = 30000L
    private const val MAX_LINEA = 8192
    private const val MAX_CABECERAS = 60

    private fun err(e: String, msg: String? = null): JSONObject =
      JSONObject().put("ok", false).put("error", e).also { if (msg != null) it.put("mensaje", msg) }

    // Cuerpo JSON (objeto). Vacío = {}. Lanza CuerpoMalo(400/413).
    class CuerpoMalo(val status: Int) : RuntimeException()
    fun leerJson(p: PedidoLan): JSONObject {
      if (p.muyGrande) throw CuerpoMalo(413)
      val c = p.cuerpo ?: return JSONObject()
      if (c.size > LanRed.MAX_CUERPO) throw CuerpoMalo(413)
      val txt = String(c, Charsets.UTF_8)
      if (txt.isBlank()) return JSONObject()
      val t = txt.trim()
      if (!t.startsWith("{")) throw CuerpoMalo(400)
      return try { JSONObject(t) } catch (_: Exception) { throw CuerpoMalo(400) }
    }
  }

  private fun cors(p: PedidoLan): Map<String, String> {
    val origin = p.cab["origin"] ?: return emptyMap()
    if (!LanRed.origenPermitido(origin)) return emptyMap()
    val h = linkedMapOf(
      "Access-Control-Allow-Origin" to origin,
      "Vary" to "Origin",
      "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
      "Access-Control-Allow-Headers" to "Authorization, Content-Type",
      "Access-Control-Max-Age" to "600"
    )
    // Chrome Private Network Access: el preflight hacia una IP privada pide este permiso.
    if (p.metodo == "OPTIONS") h["Access-Control-Allow-Private-Network"] = "true"
    return h
  }

  private fun json(p: PedidoLan, codigo: Int, o: JSONObject) = RespuestaLan(codigo, o, cors(p))

  private fun tokenDe(p: PedidoLan): String {
    val a = p.cab["authorization"] ?: ""
    return if (a.length >= 7 && a.substring(0, 7).equals("Bearer ", ignoreCase = true)) a.substring(7).trim() else ""
  }

  // Respuesta de un manejador sin la clave interna "status".
  // Como servidorLan.js: si el manejador puso "status" en el JSON, ese manda (y no va en el cuerpo).
  private fun deManejador(p: PedidoLan, r: RespLan): RespuestaLan {
    val st = r.json.optInt("status", 0).takeIf { it in 100..999 } ?: r.status
    r.json.remove("status")
    return json(p, st, r.json)
  }

  // ---- Lógica de un pedido (pura: la prueban sin sockets). Mismo orden que servidorLan.js. ----
  fun atender(p: PedidoLan, ip: String): RespuestaLan {
    // 1) solo la red del local (o este mismo equipo)
    if (!LanRed.origenIpPermitido(ip)) return RespuestaLan(403, null, emptyMap(), sinCuerpo = true)
    // 2) anti DNS rebinding
    if (!LanRed.hostPermitido(p.cab["host"])) return json(p, 421, err("HOST_NO_PERMITIDO"))
    // 3) una página de otro sitio no entra (el navegador manda Origin)
    val origin = p.cab["origin"]
    if (origin != null && !LanRed.origenPermitido(origin)) return json(p, 403, err("ORIGEN_NO_PERMITIDO"))
    if (p.metodo == "OPTIONS") return RespuestaLan(204, null, cors(p))
    try {
      if (p.metodo == "GET" && p.ruta == "/v1/hola") {
        // [QA BAJO-2] Sin token: nada del negocio (ni el nombre del local).
        val (equipo, emparejable) = m.hola()
        return json(p, 200, JSONObject().put("ok", true).put("app", "levoprint").put("version", version)
          .put("equipo", equipo.take(15).ifBlank { "Android" }).put("emparejable", emparejable))
      }
      if (m.bloqueado()) return json(p, 423, err("AGENTE_DESACTIVADO", "Este LevoPrint está desactivado en la consola de la app."))
      if (p.metodo == "POST" && !LanRed.esJson(p.cab["content-type"])) return json(p, 415, err("TIPO_CONTENIDO"))
      if (p.metodo == "POST" && p.ruta == "/v1/emparejar") {
        val b = leerJson(p)
        val r = emparejador.intentar(if (b.isNull("pin")) null else b.opt("pin")?.toString(), b.optString("nombre", ""), ip)
        // Nunca se escribe el token en el log.
        if (r.optBoolean("ok")) m.log("[lan] equipo emparejado: " + r.optJSONObject("equipo")?.optString("nombre") + " (" + ip + ")")
        else m.log("[lan] PIN rechazado desde " + ip + ": " + r.optString("error"))
        val e = r.optString("error")
        return json(p, if (r.optBoolean("ok")) 200 else if (e == "ESPERA") 429 else if (e == "PIN_BLOQUEADO") 423 else 401, r)
      }
      val eq = emparejador.validar(tokenDe(p))
        ?: return json(p, 401, err("NO_EMPAREJADO", "Este equipo no está emparejado con LevoPrint (o su permiso venció)."))
      // [QA MEDIO-2] El token que llegó por la nube solo lo usa la app en un navegador, que siempre manda Origin.
      if (eq.origen == "nube" && origin == null) return json(p, 403, err("ORIGEN_REQUERIDO"))
      // [QA BAJO-3] El token técnico solo abre /v1/tecnico/* (y /v1/hola, que no pide token).
      if (eq.tecnico && !p.ruta.startsWith("/v1/tecnico/")) return json(p, 403, err("TOKEN_TECNICO", "El emparejamiento técnico solo abre las herramientas técnicas."))

      // [LP-F2-M6] Rutas del técnico: solo con un token técnico (Emparejar técnico, 8 h).
      if (p.ruta.startsWith("/v1/tecnico/")) {
        if (!eq.tecnico) return json(p, 403, err("SOLO_TECNICO", "Esta opción es solo para el técnico (Emparejar técnico en LevoPrint)."))
        val sub = p.ruta.removePrefix("/v1/tecnico/")
        val b = if (p.metodo == "POST") leerJson(p) else JSONObject()
        val r = m.tecnico(p.metodo, sub, b, eq, ip) ?: return json(p, 404, err("NO_ENCONTRADO"))
        return deManejador(p, r)
      }
      if (p.metodo == "GET" && p.ruta == "/v1/estado") return json(p, 200, m.estado(eq, ip))
      if (p.metodo == "GET" && p.ruta == "/v1/diario") return json(p, 200, m.diario(eq, ip))
      if (p.metodo == "POST" && p.ruta == "/v1/prueba") return deManejador(p, m.prueba(leerJson(p), eq, ip))
      if (p.metodo == "POST" && p.ruta == "/v1/imprimir") {
        // [LP-F2-M6] Igual que el .exe: el token técnico no imprime papeles del negocio.
        if (eq.tecnico) return json(p, 403, err("TOKEN_TECNICO", "El emparejamiento técnico no imprime papeles del negocio."))
        return deManejador(p, m.imprimir(leerJson(p), eq, ip))
      }
      return json(p, 404, err("NO_ENCONTRADO"))
    } catch (e: CuerpoMalo) {
      return json(p, e.status, err(if (e.status == 413) "MUY_GRANDE" else "JSON_INVALIDO"))
    } catch (e: Exception) {
      m.log("[lan] " + (e.message ?: e.javaClass.simpleName))
      return json(p, 500, err("ERROR"))
    }
  }

  // ---- Socket ----

  private fun leerLinea(inp: InputStream): String? {
    val sb = StringBuilder()
    while (true) {
      val b = inp.read()
      if (b < 0) return if (sb.isEmpty()) null else sb.toString()
      if (b == '\n'.code) return sb.toString().trimEnd('\r')
      sb.append(b.toChar())
      if (sb.length > MAX_LINEA) throw CuerpoMalo(431)
    }
  }

  // Lee línea de pedido + cabeceras + cuerpo (si cabe). null = conexión vacía o rota.
  fun leer(inp: InputStream): PedidoLan? {
    val primera = leerLinea(inp) ?: return null
    val partes = primera.split(' ')
    if (partes.size < 3) return null
    val cab = HashMap<String, String>()
    while (true) {
      val l = leerLinea(inp) ?: return null
      if (l.isEmpty()) break
      val i = l.indexOf(':')
      if (i > 0) cab[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
      if (cab.size > MAX_CABECERAS) throw CuerpoMalo(431)
    }
    val metodo = partes[0].uppercase()
    val ruta = partes[1].substringBefore('?')
    // Sin soporte de cuerpo por trozos (los navegadores mandan Content-Length en un fetch con cuerpo de texto).
    if (cab["transfer-encoding"] != null) throw CuerpoMalo(411)
    val largo = cab["content-length"]?.trim()?.toLongOrNull() ?: 0L
    if (largo < 0) throw CuerpoMalo(400)
    if (largo > LanRed.MAX_CUERPO) return PedidoLan(metodo, ruta, cab, null, muyGrande = true)
    val buf = ByteArray(largo.toInt())
    var off = 0
    while (off < buf.size) { val n = inp.read(buf, off, buf.size - off); if (n < 0) break; off += n }
    return PedidoLan(metodo, ruta, cab, if (off == buf.size) buf else buf.copyOf(off), false)
  }

  private fun textoEstado(c: Int) = when (c) {
    200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
    404 -> "Not Found"; 409 -> "Conflict"; 411 -> "Length Required"; 413 -> "Payload Too Large"; 415 -> "Unsupported Media Type"
    421 -> "Misdirected Request"; 423 -> "Locked"; 429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"
    502 -> "Bad Gateway"; else -> "Error"
  }

  fun escribir(s: Socket, r: RespuestaLan) {
    val cuerpo = r.json?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
    val sb = StringBuilder("HTTP/1.1 " + r.codigo + " " + textoEstado(r.codigo) + "\r\nConnection: close\r\n")
    if (!r.sinCuerpo) {
      sb.append("Cache-Control: no-store\r\n")
      if (r.json != null) sb.append("Content-Type: application/json; charset=utf-8\r\n")
      for ((k, v) in r.cabeceras) sb.append(k).append(": ").append(v.replace("\r", "").replace("\n", "")).append("\r\n")
    }
    sb.append("Content-Length: ").append(cuerpo.size).append("\r\n\r\n")
    val out = s.getOutputStream()
    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    out.write(cuerpo)
    out.flush()
  }

  private fun atenderSocket(s: Socket) {
    val corte = reloj?.schedule({ try { s.close() } catch (_: Exception) {} }, PEDIDO_MS, TimeUnit.MILLISECONDS)
    try {
      s.use { sock ->
        sock.soTimeout = CABECERAS_MS
        val ip = LanRed.limpiarIp(sock.inetAddress?.hostAddress)
        // IP ajena: 403 sin cuerpo y sin leer nada más.
        if (!LanRed.origenIpPermitido(ip)) { escribir(sock, RespuestaLan(403, null, emptyMap(), true)); return }
        val p = try { leer(BufferedInputStream(sock.getInputStream())) } catch (e: CuerpoMalo) {
          escribir(sock, RespuestaLan(e.status, err(if (e.status == 411) "LARGO_REQUERIDO" else "PEDIDO_INVALIDO"), emptyMap()))
          return
        } ?: return
        escribir(sock, atender(p, ip))
      }
    } catch (_: Exception) {
      // Conexión cortada, cabeceras que no llegan en 10 s o pedido de más de 30 s: se cierra sin más.
    } finally {
      corte?.cancel(false)
      abiertas.remove(s)
    }
  }

  // Escucha en host:base y, si está ocupado, en base+1..base+4. Devuelve el puerto o lanza la última excepción.
  // base = 0 (solo pruebas): puerto libre cualquiera.
  @Synchronized fun iniciar(base: Int = LanRed.PUERTO_LAN, host: String = "0.0.0.0"): Int {
    puerto?.let { if (escuchando) return it }
    var ultimo: Exception? = null
    val intentos = if (base == 0) 1 else LanRed.PUERTOS_EXTRA + 1
    for (i in 0 until intentos) {
      try {
        val ss = ServerSocket()
        ss.reuseAddress = true
        try { ss.bind(java.net.InetSocketAddress(InetAddress.getByName(host), if (base == 0) 0 else base + i), 32) }
        catch (e: Exception) { try { ss.close() } catch (_: Exception) {}; throw e }
        server = ss
        val p = Executors.newFixedThreadPool(8)
        pool = p
        reloj = Executors.newSingleThreadScheduledExecutor()
        puerto = ss.localPort
        error = null
        Thread {
          while (!ss.isClosed) {
            val c = try { ss.accept() } catch (_: Exception) { break }
            abiertas.add(c)
            try { p.submit { atenderSocket(c) } } catch (_: Exception) { try { c.close() } catch (_: Exception) {}; abiertas.remove(c) }
          }
        }.also { it.isDaemon = true; it.name = "levoprint-lan"; it.start() }
        return ss.localPort
      } catch (e: BindException) { ultimo = e } catch (e: Exception) { ultimo = e; break }
    }
    error = if (ultimo is BindException) "Los puertos " + base + " a " + (base + LanRed.PUERTOS_EXTRA) + " están ocupados por otro programa."
      else "No se pudo abrir la impresión sin internet."
    throw ultimo ?: RuntimeException("sin puerto")
  }

  // Al apagar se cierran también las conexiones en curso (no quedan pedidos colgados).
  @Synchronized fun detener() {
    try { server?.close() } catch (_: Exception) {}
    for (c in abiertas.toList()) try { c.close() } catch (_: Exception) {}
    abiertas.clear()
    try { pool?.shutdownNow() } catch (_: Exception) {}
    try { reloj?.shutdownNow() } catch (_: Exception) {}
    server = null; pool = null; reloj = null; puerto = null
  }
}
