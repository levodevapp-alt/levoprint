package dev.levo.levoprint

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// ============================================================
// [LP-O02 · APK] Imprimir sin internet por la red del local (:9120), enganchado al APK.
// ------------------------------------------------------------
// Equivale al bloque [LP-O02] de agente/index.js: la caja / el mozo emparejados (PIN o vínculo de la nube, M1)
// mandan el papel directo a este equipo (ServidorLocal.kt), que lo imprime con lo mismo que usa la nube:
// Impresoras.destino + Impresoras.imprimir (red / Bluetooth / USB de este equipo, candado por impresora) y el
// render común (Agent.render). El diario (Diario.kt) evita el papel repetido al volver internet.
// APAGADO por defecto (Prefs.getLan): lo enciende el interruptor «Imprimir sin internet» de la pantalla.
// El servidor vive dentro de PrintService (servicio en primer plano con wake lock; mientras escucha, además un
// WifiLock) para que Android no mate el puerto con la pantalla apagada.
// Datos en filesDir (privado de la app; allowBackup=false en el manifiesto):
//   levoprint-diario.jsonl · levoprint-equipos.json (solo sha256 de los tokens) · levoprint-estaciones.json
//   (última config de estaciones y destinos por app; el token del vínculo NO va: va una huella) · levoprint-huellas.json (M3).
// Contrato y reglas: docs/LP_O02_IMPRESION_LAN.md §2-§3 y docs/F2_IMPRESION_LOCAL.md §12 (M1, M3, M4, M6).
// ============================================================
object Lan {
  // [QA MEDIO-2] Por la LAN solo papeles sin valor fiscal ni de caja (CPE, CIERRE, TURNO... solo por la nube).
  val TIPOS_LAN = setOf("COMANDA", "PRECUENTA", "TICKET", "PRUEBA")
  const val LAN_CADA_MS = 10 * 60000L
  private fun version() = "apk/" + Agent.VERSION

  @Volatile private var ctx: Context? = null
  private lateinit var diarioI: Diario
  private lateinit var emparejadorI: EmparejadorLan
  private lateinit var huellasI: Huellas
  @Volatile private var servidor: ServidorLocal? = null
  @Volatile var error: String? = null
    private set
  @Volatile var ultimoTomarOk = 0L
  private var wifiLock: WifiManager.WifiLock? = null

  // Estado del latido agente_lan por vínculo (prefijo|device).
  private class Latido { var informado: String? = null; var informadoTs = 0L; var ausenteHasta = 0L }
  private val latidos = ConcurrentHashMap<String, Latido>()
  private val vinculosNube = ConcurrentHashMap<String, VinculosNube>()

  @Synchronized fun iniciar(c: Context) {
    if (ctx != null) return
    val app = c.applicationContext
    val dir = app.filesDir
    diarioI = Diario(File(dir, "levoprint-diario.jsonl"))
    emparejadorI = EmparejadorLan(File(dir, "levoprint-equipos.json"))
    huellasI = Huellas(File(dir, "levoprint-huellas.json"))
    ctx = app
    if (diarioI.lineasMalas > 0) PrintService.ultimoLog = "[diario] " + diarioI.lineasMalas + " líneas ilegibles ignoradas (corte de luz o archivo dañado)."
    cargarRutas(app)
  }
  fun diario(c: Context): Diario { iniciar(c); return diarioI }
  fun emparejador(c: Context): EmparejadorLan { iniciar(c); return emparejadorI }
  fun huellas(c: Context): Huellas { iniciar(c); return huellasI }

  val escuchando: Boolean get() = servidor?.escuchando == true
  val puerto: Int? get() = servidor?.takeIf { it.escuchando }?.puerto

  // ---- Encender / apagar ----

  // Deja el servidor como dice el interruptor (lo llama el servicio en cada vuelta: barato).
  @Synchronized fun sincronizar(c: Context) {
    iniciar(c)
    val on = Prefs.getLan(c)
    if (on && !escuchando) encender(c) else if (!on && servidor != null) apagar()
  }

  @Synchronized private fun encender(c: Context) {
    val s = ServidorLocal(emparejadorI, Agent.VERSION, Manejadores(c.applicationContext))
    try {
      val p = s.iniciar()
      servidor = s
      error = null
      tomarWifi(c)
      PrintService.ultimoLog = "[lan] impresión sin internet encendida en " +
        (Red.ipsPropias(c).joinToString(" · ") { "http://$it:$p" }.ifBlank { "puerto $p" })
    } catch (e: Exception) {
      error = s.error ?: "No se pudo abrir la impresión sin internet."
      PrintService.ultimoLog = "[lan] " + error
      try { s.detener() } catch (_: Exception) {}
    }
  }

  @Synchronized fun apagar() {
    servidor?.let { try { it.detener() } catch (_: Exception) {}; PrintService.ultimoLog = "[lan] impresión sin internet apagada." }
    servidor = null
    soltarWifi()
    if (ctx != null) emparejadorI.anularPin()
  }

  // Interruptor de la pantalla. Encender NO crea PIN ([QA MEDIO-1]). Avisa a la nube en otro hilo.
  fun cambiar(c: Context, on: Boolean) {
    iniciar(c)
    Prefs.setLan(c, on)
    if (on && PrintService.activo) sincronizar(c) else if (!on) apagar()
    val app = c.applicationContext
    Thread {
      for (cfg in Prefs.leerVinculos(app)) try { latidoLan(app, cfg) } catch (_: Exception) { /* sin red: va en el próximo latido */ }
    }.start()
  }

  @Suppress("DEPRECATION")
  private fun tomarWifi(c: Context) {
    try {
      val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
      val w = wifiLock ?: wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "levoprint:lan").also { it.setReferenceCounted(false); wifiLock = it }
      if (!w.isHeld) w.acquire()
    } catch (_: Exception) {}
  }
  private fun soltarWifi() { try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {} }

  // ---- Pantalla (MainActivity) ----

  data class EstadoPantalla(
    val activo: Boolean, val escuchando: Boolean, val puerto: Int?, val error: String?, val urls: List<String>,
    val pin: String?, val pinVenceS: Int, val pinTecnico: Boolean, val bloqueado: Boolean, val bloqueoS: Int,
    val acumulado: Boolean, val equipos: List<EquipoLan>
  )

  fun estadoPantalla(c: Context): EstadoPantalla {
    iniciar(c)
    val pin = if (escuchando) emparejadorI.pinVigente() else null
    val b = emparejadorI.estadoBloqueo()
    val p = puerto
    return EstadoPantalla(Prefs.getLan(c), escuchando, p, error,
      if (p != null) Red.ipsPropias(c).map { "http://$it:$p" } else emptyList(),
      pin?.valor, if (pin != null) maxOf(0, Math.ceil((pin.expira - System.currentTimeMillis()) / 1000.0).toInt()) else 0,
      pin?.tecnico == true, b.bloqueado, b.esperaS, b.acumulado, emparejadorI.lista())
  }

  // «Emparejar equipo» / «Emparejar técnico» / «Otro PIN». Devuelve null si salió el PIN; si no, el aviso.
  fun pedirPin(c: Context, tecnico: Boolean, otro: Boolean): String? {
    iniciar(c)
    if (!escuchando) return "Primero enciende «Imprimir sin internet»."
    val r = if (otro) emparejadorI.pedirOtroPin(tecnico) else emparejadorI.pedirPin(tecnico)
    return if (r.optBoolean("ok")) null else r.optString("mensaje", "No se pudo crear el PIN.")
  }

  fun quitarEquipo(c: Context, id: String): Boolean { iniciar(c); return emparejadorI.quitar(id) }

  // ---- Estaciones y destinos en disco: imprimir tras reiniciar sin red ----

  private fun huellaDevice(d: String) = EmparejadorLan.sha(d).take(16)   // el token del vínculo no va al archivo
  private var rutasMd5 = ""

  private fun destinoJson(d: Destino) = JSONObject().put("estacion", d.estacion).put("nombre", d.nombre).put("transporte", d.transporte)
    .put("ip", d.ip ?: JSONObject.NULL).put("puerto", d.puerto).put("btMac", d.btMac ?: JSONObject.NULL)
    .put("usbId", d.usbId ?: JSONObject.NULL).put("impresoraNombre", d.impresoraNombre).put("propio", d.propio)

  @Synchronized fun guardarRutas(c: Context) {
    val lista = JSONArray()
    for (cfg in Prefs.leerVinculos(c)) {
      val st = Impresoras.app(cfg)
      if (st.estaciones.isEmpty()) continue
      lista.put(JSONObject().put("prefijo", cfg.prefijo).put("dev", huellaDevice(cfg.device))
        .put("estaciones", JSONArray().also { a -> for (e in st.estaciones.values) a.put(JSONObject().put("id", e.id).put("nombre", e.nombre).put("ip", e.ip ?: JSONObject.NULL).put("puerto", e.puerto)) })
        .put("destinos", JSONArray().also { a -> for (d in st.destinos.values) a.put(destinoJson(d)) }))
    }
    val txt = lista.toString()
    val md5 = BusquedaLogica.md5Lista(listOf(Encontrada("x", txt, "")))
    if (md5 == rutasMd5) return
    try {
      escribirAtomico(File(c.applicationContext.filesDir, "levoprint-estaciones.json"),
        JSONObject().put("v", 1).put("ts", System.currentTimeMillis()).put("vinculos", lista).toString())
      rutasMd5 = md5
    } catch (_: Exception) {}
  }

  private fun cargarRutas(c: Context) {
    val j = try { JSONObject(File(c.filesDir, "levoprint-estaciones.json").readText(Charsets.UTF_8)) } catch (_: Exception) { return }
    val arr = j.optJSONArray("vinculos") ?: return
    val vs = Prefs.leerVinculos(c)
    for (i in 0 until arr.length()) {
      val g = arr.optJSONObject(i) ?: continue
      val cfg = vs.firstOrNull { it.prefijo == g.optString("prefijo") && huellaDevice(it.device) == g.optString("dev") } ?: continue
      val st = Impresoras.app(cfg)
      if (st.estaciones.isNotEmpty()) continue
      val ests = LinkedHashMap<String, Estacion>()
      g.optJSONArray("estaciones")?.let { a ->
        for (k in 0 until a.length()) {
          val e = a.optJSONObject(k) ?: continue
          val id = e.optString("id").ifBlank { null } ?: continue
          ests[id] = Estacion(id, e.optString("nombre"), if (e.isNull("ip")) null else e.optString("ip").ifBlank { null }, e.optInt("puerto", 9100))
        }
      }
      st.estaciones = ests
      st.destinos = BusquedaLogica.parseDestinos(g.optJSONArray("destinos"))
      PrintService.ultimoLog = "[rutas " + cfg.prefijo + "] " + ests.size + " estaciones leídas del disco (última config de la nube)."
    }
  }

  // ---- Ciclo del servicio ----

  // En el refresco de config (~60 s por app): rutas a disco, latido LAN y movidas pendientes de corregir en la nube.
  fun cicloConfig(c: Context, cfg: Cfg) {
    iniciar(c)
    guardarRutas(c)
    try { latidoLan(c, cfg) } catch (e: RpcError) { if (e.agenteInvalido) throw e } catch (_: Exception) {}
    try { corregirMovidas(c, cfg) } catch (_: Exception) {}
  }

  // En cada vuelta: vínculos de la nube (M1) con su propio tope de 60 s; solo con el interruptor encendido.
  fun cicloVinculos(c: Context, cfg: Cfg) {
    iniciar(c)
    if (!Prefs.getLan(c) || !escuchando) return
    val v = vinculosNube.getOrPut(cfg.prefijo + "|" + cfg.device) { VinculosNube(cfg.prefijo, emparejadorI) }
    val r = try { v.ciclo(cfg.device, version(), { fn, p -> Agent.rpc(cfg, fn, p) }) } catch (e: RpcError) { if (e.agenteInvalido) throw e; null } catch (_: Exception) { null }
    // Nunca el token ni el cifrado en el log: solo cuántos.
    if (r != null && (r.creados > 0 || r.revocados > 0)) {
      PrintService.ultimoLog = "[vinculos " + cfg.prefijo + "] " + r.creados + " equipos vinculados desde la app" +
        (if (r.revocados > 0) ", " + r.revocados + " quitados" else "")
    }
  }

  // <pfx>_agente_lan: IPs + puerto + impresos por la LAN. Solo si hay algo que decir (ver el .exe).
  fun latidoLan(c: Context, cfg: Cfg) {
    iniciar(c)
    val st = latidos.getOrPut(cfg.prefijo + "|" + cfg.device) { Latido() }
    synchronized(st) {
      val t = System.currentTimeMillis()
      if (st.ausenteHasta > t) return
      val impresos = diarioI.sinReportar(cfg.prefijo, 100)
      val p = puerto
      // Apagado: lan:{ips:[], puerto:null} -> la nube borra la IP (la app deja de intentar la LAN).
      val ips = if (p != null) Red.ipsPropias(c) else emptyList()
      val info = JSONObject().put("ips", JSONArray(ips)).put("puerto", p ?: JSONObject.NULL)
      val huella = info.toString()
      if (impresos.isEmpty()) {
        if (p == null && st.informado == huella) return
        if (huella == st.informado && t - st.informadoTs < LAN_CADA_MS) return
      }
      val cuerpo = JSONObject().put("device", cfg.device).put("version", version()).put("lan", info)
        .put("impresos", JSONArray().also { a -> for (x in impresos) a.put(JSONObject().put("clave", x.clave).put("estacion", x.estacion ?: JSONObject.NULL).put("ts", x.ts)) })
      val r = try { Agent.rpc(cfg, cfg.prefijo + "_agente_lan", cuerpo) } catch (e: RpcError) {
        if (e.ausente) { st.ausenteHasta = t + LAN_CADA_MS; return }
        throw e
      }
      st.ausenteHasta = 0L
      if (r.has("ok") && !r.optBoolean("ok", true)) {
        // [QA MEDIO-1] Respuesta sin nada útil: cuenta un envío por fila (tope Diario.MAX_ENVIOS_LAN).
        if (impresos.isNotEmpty()) diarioI.marcarRespuesta(impresos, JSONObject())
        return
      }
      st.informado = huella; st.informadoTs = t
      if (impresos.isNotEmpty()) {
        val k = diarioI.marcarRespuesta(impresos, r)
        if (k.registrados > 0) PrintService.ultimoLog = "[lan " + cfg.prefijo + "] " + k.registrados + " papeles impresos sin internet avisados a la nube."
        if (k.rechazados > 0) PrintService.ultimoLog = "[lan " + cfg.prefijo + "] la nube rechazó " + k.rechazados + " papeles impresos sin internet: no se vuelven a mandar."
      }
    }
  }

  // ---- [LP-F2-M3] Huellas y movidas ----

  // Papel que salió bien por red: aprende el nombre DNS (como mucho cada 10 min por impresora, en otro hilo).
  fun alSalirBien(c: Context, ip: String, puerto: Int) {
    val hs = huellas(c)
    if (!hs.tocaAprender(ip, puerto)) return
    Thread { try { aprenderHuella(ip, puerto, conGsI = false) } catch (_: Exception) {} }.start()
  }

  // conGsI = true solo al asignar y en Técnico (riesgo de papel basura en impresoras baratas: ver Huellas.kt).
  fun aprenderHuella(ip: String, puerto: Int, conGsI: Boolean) {
    val hs = huellasI
    val nombre = Huellas.nombreDns(ip)
    val (fab, mod, ser) = if (conGsI) Huellas.gsI(ip, puerto) else Triple(null, null, null)
    hs.aprender(ip, puerto, Huella(nombre, fab, mod, ser, System.currentTimeMillis()))
  }

  // Tras una movida: corregir en la nube ya mismo (en otro hilo; sin red queda para el ciclo de config).
  fun alMoverse(c: Context) {
    val app = c.applicationContext
    Thread { for (cfg in Prefs.leerVinculos(app)) try { corregirMovidas(app, cfg) } catch (_: Exception) {} }.start()
  }

  // Estaciones de esta app cuya impresora de red se mudó: <pfx>_agente_estacion_elegir (red, IP nueva). Al quedar
  // todas, la movida sobra (se borra) y el destino local se actualiza sin esperar al próximo informar.
  @Synchronized fun corregirMovidas(c: Context, cfg: Cfg) {
    val hs = huellas(c)
    val movidas = hs.todasMovidas()
    if (movidas.isEmpty()) return
    val st = Impresoras.app(cfg)
    for (m in movidas.values) {
      val (ipVieja, pv) = m.desde.substringBeforeLast(':') to (m.desde.substringAfterLast(':').toIntOrNull() ?: 9100)
      var fallo = false
      for (e in st.estaciones.values) {
        val d = Impresoras.destino(cfg, e.id) ?: continue
        if (d.transporte != "red" || d.ip != ipVieja || d.puerto != pv) continue
        val p = JSONObject().put("device", cfg.device).put("estacion", e.id).put("transporte", "red")
          .put("nombre", (d.impresoraNombre.ifBlank { "Impresora en " + m.ip }).take(80)).put("ip", m.ip).put("puerto", m.puerto)
        val ok = try { Agent.rpc(cfg, cfg.prefijo + "_agente_estacion_elegir", p).optBoolean("ok") } catch (_: Exception) { false }
        if (ok) {
          st.destinos = st.destinos.toMutableMap().also { it[e.id] = d.copy(ip = m.ip, puerto = m.puerto) }
          if (st.estaciones[e.id]?.ip == ipVieja) st.estaciones = st.estaciones.toMutableMap().also { it[e.id] = e.copy(ip = m.ip, puerto = m.puerto) }
          PrintService.ultimoLog = "[huella " + cfg.prefijo + "] " + e.nombre + " ahora imprime en " + m.ip + " (corregido en la app)."
        } else fallo = true
      }
      // Solo se borra si ninguna estación de ningún vínculo apunta todavía a la IP vieja.
      if (!fallo && Prefs.leerVinculos(c).none { v -> Impresoras.app(v).estaciones.keys.any { id ->
          Impresoras.destino(v, id)?.let { it.transporte == "red" && it.ip == ipVieja && it.puerto == pv } == true } }) hs.quitarMovida(ipVieja, pv)
    }
  }

  // ---- Destino para la LAN ----

  // Destino de la estación, con el respaldo de la 1.6 (estación de red sin IP + impresora Bluetooth general).
  fun destinoEfectivo(c: Context, cfg: Cfg, estacion: String): Destino? {
    val d = Impresoras.destino(cfg, estacion)
    val btMac = Prefs.getBtMac(c)
    if ((d == null || (d.transporte == "red" && d.ip == null)) && Prefs.getBluetooth(c) && btMac.isNotBlank())
      return Destino(estacion, d?.nombre ?: "Bluetooth general", "bluetooth", null, 9100, btMac, null, "", true)
    return d
  }

  fun nubeEnLinea(): Boolean = System.currentTimeMillis() - ultimoTomarOk < 30000L

  // ---- Manejadores del servidor :9120 ----

  private class Manejadores(private val c: Context) : ManejadoresLan {
    private fun err(status: Int, e: String, msg: String? = null) = RespLan(status, JSONObject().put("ok", false).put("error", e).also { if (msg != null) it.put("mensaje", msg) })

    override fun log(t: String) { PrintService.ultimoLog = t }

    override fun hola(): Pair<String, Boolean> =
      Impresoras.equipo() to (Prefs.getLan(c) && !emparejadorI.estadoBloqueo().bloqueado && emparejadorI.pinVigente() != null)

    override fun bloqueado(): Boolean {
      val vs = Prefs.leerVinculos(c)
      return vs.isNotEmpty() && vs.all { Impresoras.app(it).desactivado }
    }

    private fun estacionLan(id: Any?, app: Any?): Cfg? {
      if (id !is String || id.isEmpty() || id.length > 64) return null
      val pfx = (app as? String)?.lowercase() ?: ""
      return Prefs.leerVinculos(c).firstOrNull { (pfx.isEmpty() || it.prefijo == pfx) && Impresoras.app(it).estaciones.containsKey(id) }
    }

    // ¿Este equipo puede imprimir en esa estación? null = sí; si no, la respuesta de error.
    private fun errorDestino(cfg: Cfg, id: String): RespLan? {
      if (Impresoras.app(cfg).desactivado) return err(423, "AGENTE_DESACTIVADO", "Este LevoPrint está desactivado en la consola de la app.")
      val d = destinoEfectivo(c, cfg, id)
      if (d != null && (d.transporte == "usb" || d.transporte == "bluetooth") && !d.propio)
        return err(409, "OTRO_EQUIPO", "La impresora de " + d.nombre.ifBlank { "esa estación" } + " está conectada a otro equipo.")
      if (d == null || !d.imprimible) return err(409, "SIN_DESTINO", "Esa estación no tiene impresora en este equipo.")
      return null
    }

    private fun estaciones(): JSONArray {
      val a = JSONArray()
      for (cfg in Prefs.leerVinculos(c)) for (e in Impresoras.app(cfg).estaciones.values) {
        val d = destinoEfectivo(c, cfg, e.id)
        a.put(JSONObject().put("id", e.id).put("nombre", e.nombre).put("app", cfg.prefijo).put("transporte", d?.transporte ?: "red")
          .put("listo", errorDestino(cfg, e.id) == null))
      }
      return a
    }

    override fun estado(eq: EquipoLan, ip: String): JSONObject = JSONObject().put("ok", true).put("version", Agent.VERSION)
      .put("nube", nubeEnLinea()).put("equipo", eq.nombre).put("estaciones", estaciones())

    override fun diario(eq: EquipoLan, ip: String): JSONObject = JSONObject().put("ok", true).put("recientes", diarioI.recientes(50))

    private fun textoPrueba(cfg: Cfg) = Agent.render(JSONObject().put("tipo", "PRUEBA").put("payload", JSONObject()), cfg.ancho, cfg.prefijo, Prefs.getImagen(c))

    override fun prueba(b: JSONObject, eq: EquipoLan, ip: String): RespLan {
      val id = b.opt("estacion")
      val cfg = estacionLan(id, b.opt("app")) ?: return err(404, "ESTACION_DESCONOCIDA", "LevoPrint no conoce esa estación (ábrelo una vez con internet).")
      errorDestino(cfg, id as String)?.let { return it }
      val d = destinoEfectivo(c, cfg, id)!!
      return try {
        Impresoras.imprimir(c, d, textoPrueba(cfg))
        RespLan(200, JSONObject().put("ok", true).put("via", "LAN"))
      } catch (e: Exception) {
        PrintService.ultimoLog = "[lan] prueba en " + d.nombre + " no salió: " + e.message
        RespLan(502, JSONObject().put("ok", false).put("via", "LAN").put("error", "IMPRESORA_NO_RESPONDE").put("mensaje", "La impresora no respondió: revisa que esté encendida y conectada."))
      }
    }

    override fun imprimir(b: JSONObject, eq: EquipoLan, ip: String): RespLan {
      val jobId = b.opt("jobId")
      if (!Diario.jobIdValido(jobId)) return err(400, "JOBID_INVALIDO", "Falta el jobId del papel.")
      jobId as String
      val tipo = b.opt("tipo")
      if (tipo !is String || tipo !in TIPOS_LAN) return err(400, "TIPO_INVALIDO")
      val id = b.opt("estacion")
      val cfg = estacionLan(id, b.opt("app")) ?: return err(404, "ESTACION_DESCONOCIDA", "LevoPrint no conoce esa estación (ábrelo una vez con internet).")
      id as String
      errorDestino(cfg, id)?.let { return it }
      val d = destinoEfectivo(c, cfg, id)!!
      val payload = b.optJSONObject("payload")?.let { JSONObject(it.toString()) } ?: JSONObject()
      if (b.opt("reimpresion") == true) payload.put("reimpresion", true)   // solo el sello: la dedupe sigue
      val job = JSONObject().put("id", "lan:$jobId").put("estacion", id).put("tipo", tipo).put("payload", payload)
      return try {
        val r = diarioI.procesar(Diario.claveDe(jobId, id), jobId, id, cfg.prefijo, "LAN", tipo,
          render = { reimp ->
            val jr = if (reimp) JSONObject(job.toString()).also { it.getJSONObject("payload").put("reimpresion", true) } else job
            Agent.render(jr, cfg.ancho, cfg.prefijo, Prefs.getImagen(c))
          },
          enviar = { texto -> Impresoras.imprimir(c, d, texto) })
        PrintService.ultimoLog = if (r.estado == "IMPRESO") "OK LAN " + eq.nombre + ": " + tipo + " -> " + d.nombre + (if (r.reimpresion) " (REIMPRESION)" else "")
          else "LAN " + eq.nombre + ": ese papel ya había salido: no se repite."
        RespLan(200, JSONObject().put("ok", true).put("via", "LAN").put("estado", r.estado).put("jobId", jobId).also { if (r.reimpresion) it.put("reimpresion", true) })
      } catch (e: FalloDiario) {
        PrintService.ultimoLog = "ERR LAN " + tipo + " -> " + d.nombre + ": " + e.causa.message
        if (e.estadoDiario == "DUDOSO") RespLan(502, JSONObject().put("ok", false).put("via", "LAN").put("estado", "DUDOSO").put("dudoso", true)
          .put("error", "DUDOSO").put("jobId", jobId).put("mensaje", "La impresora pudo haberlo sacado. Reintenta con el mismo papel: si sale, sale marcado REIMPRESION."))
        else RespLan(502, JSONObject().put("ok", false).put("via", "LAN").put("error", "IMPRESORA_NO_RESPONDE").put("jobId", jobId)
          .put("mensaje", "La impresora no respondió: revisa que esté encendida y conectada."))
      } catch (e: Exception) {
        // El render falló: el diario no se tocó.
        PrintService.ultimoLog = "ERR LAN " + tipo + ": no se pudo armar el papel (" + e.message + ")"
        RespLan(400, JSONObject().put("ok", false).put("via", "LAN").put("error", "PAPEL_INVALIDO").put("jobId", jobId).put("mensaje", "LevoPrint no pudo armar ese papel."))
      }
    }

    // ---- [LP-F2-M6] /v1/tecnico/* ----
    override fun tecnico(metodo: String, ruta: String, b: JSONObject, eq: EquipoLan, ip: String): RespLan? = when {
      metodo == "GET" && ruta == "estado" -> RespLan(200, tecnicoEstado(c))
      metodo == "POST" && ruta == "buscar" -> RespLan(200, tecnicoBuscar(c))
      metodo == "POST" && ruta == "prueba" -> deJson(tecnicoPrueba(c, b))
      metodo == "POST" && ruta == "identificar" -> deJson(Tecnico.identificar((b.opt("ip") as? String)?.trim() ?: "", huellasI))
      metodo == "POST" && ruta == "cambiar_ip" -> deJson(Tecnico.cambiarIp(b, Red.interfaces(c), huellasI))
      metodo == "POST" && ruta == "quitar_equipo" -> {
        val id = b.opt("id") as? String
        // [QA BAJO-3] Igual que el .exe: un equipo de la caja o del mozo solo se quita con {confirmar:true}.
        val objetivo = emparejadorI.lista().firstOrNull { it.id == id }
        if (objetivo != null && !objetivo.tecnico && !b.optBoolean("confirmar")) {
          err(409, "CONFIRMAR", "Ese equipo es de la caja o de un mozo: confirma para quitarlo.")
        } else if (id != null && emparejadorI.quitar(id)) RespLan(200, JSONObject().put("ok", true))
        else err(404, "NO_EXISTE", "Ese equipo ya no está emparejado.")
      }
      else -> null
    }
  }

  // status dentro del JSON (Tecnico.*) -> RespLan.
  private fun deJson(o: JSONObject): RespLan {
    val st = if (o.has("status")) o.optInt("status", 200) else if (o.optBoolean("ok")) 200 else 502
    o.remove("status")
    return RespLan(st, o)
  }

  // GET /v1/tecnico/estado (y la sección Técnico de la pantalla).
  fun tecnicoEstado(c: Context): JSONObject {
    iniciar(c)
    val ests = JSONArray()
    for (cfg in Prefs.leerVinculos(c)) for (e in Impresoras.app(cfg).estaciones.values) {
      val d = destinoEfectivo(c, cfg, e.id)
      val dest = JSONObject()
      if (d != null) { d.ip?.let { dest.put("ip", it).put("puerto", d.puerto) }; d.usbId?.let { dest.put("usbId", it) }; d.btMac?.let { dest.put("btMac", it) } }
      val ipRed = if (d != null && d.transporte == "red") d.ip else null
      val h = if (d != null && ipRed != null) huellasI.huella(ipRed, d.puerto) else null
      val m = if (d != null && ipRed != null) huellasI.movidaDe(ipRed, d.puerto) else null
      ests.put(JSONObject().put("id", e.id).put("nombre", e.nombre).put("app", cfg.prefijo).put("transporte", d?.transporte ?: "red")
        .put("destino", dest).put("huella", h?.publica() ?: JSONObject.NULL)
        .put("movida", m?.let { JSONObject().put("desde", it.desde).put("ip", it.ip).put("puerto", it.puerto) } ?: JSONObject.NULL)
        .put("listo", d != null && d.imprimible && !Impresoras.app(cfg).desactivado))
    }
    val eqs = JSONArray()
    for (q in emparejadorI.lista()) eqs.put(JSONObject().put("id", q.id).put("nombre", q.nombre).put("origen", q.origen)
      .put("tecnico", q.tecnico).put("visto", q.visto).put("vence", q.vence))
    return JSONObject().put("ok", true).put("version", Agent.VERSION).put("equipo", Impresoras.equipo()).put("plataforma", "apk")
      .put("ips", JSONArray(Red.ipsPropias(c))).put("estaciones", ests).put("equipos", eqs)
  }

  // POST /v1/tecnico/buscar: búsqueda completa (red, Bluetooth emparejadas, USB) con la huella si se conoce.
  fun tecnicoBuscar(c: Context): JSONObject {
    iniciar(c)
    try { Impresoras.buscar(c.applicationContext, false) } catch (_: Exception) {}
    val a = JSONArray()
    for (e in Impresoras.encontradas()) {
      val o = JSONObject().put("transporte", e.transporte).put("ref", e.ref).put("nombre", e.nombre)
      if (e.transporte == "red") BusquedaLogica.refRed(e.ref)?.let { (ip, p) -> huellasI.huella(ip, p)?.let { o.put("huella", it.publica()) } }
      a.put(o)
    }
    return JSONObject().put("ok", true).put("impresoras", a)
  }

  // POST /v1/tecnico/prueba: {ref:'ip:puerto'} o {estacion, app?}.
  fun tecnicoPrueba(c: Context, b: JSONObject): JSONObject {
    iniciar(c)
    val vs = Prefs.leerVinculos(c)
    val cfg0 = vs.firstOrNull()
    val ref = b.opt("ref") as? String
    val d: Destino
    val cfg: Cfg
    if (ref != null) {
      val rr = BusquedaLogica.refRed(ref)
      if (rr == null || !LanRed.esIpLan(rr.first)) return JSONObject().put("ok", false).put("error", "DESTINO_INVALIDO").put("status", 400)
      cfg = cfg0 ?: return JSONObject().put("ok", false).put("error", "DESTINO_INVALIDO").put("status", 400)
      d = Destino("", "Impresora en " + rr.first, "red", rr.first, rr.second, null, null, "", true)
    } else {
      val id = b.opt("estacion") as? String
      val pfx = (b.opt("app") as? String)?.lowercase() ?: ""
      cfg = vs.firstOrNull { id != null && (pfx.isEmpty() || it.prefijo == pfx) && Impresoras.app(it).estaciones.containsKey(id) }
        ?: return JSONObject().put("ok", false).put("error", "DESTINO_INVALIDO").put("status", 404)
      d = destinoEfectivo(c, cfg, id!!)?.takeIf { it.imprimible } ?: return JSONObject().put("ok", false).put("error", "DESTINO_INVALIDO").put("status", 409)
    }
    return try {
      Impresoras.imprimir(c, d, Agent.render(JSONObject().put("tipo", "PRUEBA").put("payload", JSONObject()), cfg.ancho, cfg.prefijo, Prefs.getImagen(c)))
      JSONObject().put("ok", true)
    } catch (_: Exception) {
      JSONObject().put("ok", false).put("error", "IMPRESORA_NO_RESPONDE").put("status", 502)
    }
  }
}
