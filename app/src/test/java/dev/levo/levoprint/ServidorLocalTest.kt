package dev.levo.levoprint

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

// [LP-O02 · APK] Servidor :9120: reglas de IP / Host / CORS / preflight / 415 / 413 / 401 / 423 y [LP-F2-M6]
// SOLO_TECNICO. Mismo contrato que agente/lib/servidorLan.js (prueba_lan.cjs).
class ServidorLocalTest {
  private class Doble : ManejadoresLan {
    var bloq = false
    var emparejable = false
    val tecnicoLlamadas = ArrayList<String>()
    val impresos = ArrayList<JSONObject>()
    override fun hola() = "Samsung Galaxy Tab A8 de la caja" to emparejable
    override fun bloqueado() = bloq
    override fun estado(eq: EquipoLan, ip: String): JSONObject = JSONObject().put("ok", true).put("equipo", eq.nombre)
    override fun diario(eq: EquipoLan, ip: String): JSONObject = JSONObject().put("ok", true)
    override fun prueba(b: JSONObject, eq: EquipoLan, ip: String) = RespLan(200, JSONObject().put("ok", true).put("via", "LAN"))
    override fun imprimir(b: JSONObject, eq: EquipoLan, ip: String): RespLan { impresos.add(b); return RespLan(200, JSONObject().put("ok", true).put("status", 999)) }
    override fun tecnico(metodo: String, ruta: String, b: JSONObject, eq: EquipoLan, ip: String): RespLan? {
      tecnicoLlamadas.add("$metodo $ruta"); return if (ruta == "estado") RespLan(200, JSONObject().put("ok", true).put("plataforma", "apk")) else null
    }
  }

  private val dir = java.nio.file.Files.createTempDirectory("lp-srv").toFile()
  private val emp = EmparejadorLan(File(dir, "eq.json"))
  private val doble = Doble()
  private val srv = ServidorLocal(emp, "1.10.0", doble)

  private fun pedido(metodo: String, ruta: String, cab: Map<String, String> = emptyMap(), cuerpo: String? = null, muyGrande: Boolean = false) =
    PedidoLan(metodo, ruta, mapOf("host" to "192.168.1.40:9120") + cab, cuerpo?.toByteArray(), muyGrande)
  private fun json(m: String = "POST") = mapOf("content-type" to "application/json")

  private fun token(tecnico: Boolean = false): String {
    emp.pedirPin(tecnico)
    return emp.intentar(emp.pinVigente()!!.valor, if (tecnico) "ERP" else "Mozo", "192.168.1.50").getString("token")
  }

  @Test fun reglasDeIp() {
    assertTrue(LanRed.origenIpPermitido("192.168.1.5"))
    assertTrue(LanRed.origenIpPermitido("10.1.2.3"))
    assertTrue(LanRed.origenIpPermitido("172.31.255.1"))
    assertTrue(LanRed.origenIpPermitido("127.0.0.1"))
    assertTrue(LanRed.origenIpPermitido("::ffff:192.168.0.9"))
    assertTrue(LanRed.origenIpPermitido("0:0:0:0:0:0:0:1"))
    for (ip in listOf("100.64.1.1", "169.254.3.3", "8.8.8.8", "172.32.0.1", "fe80::1", "", "192.168.1"))
      assertFalse(ip, LanRed.origenIpPermitido(ip))
    val r = srv.atender(pedido("GET", "/v1/hola"), "100.64.1.1")
    assertEquals(403, r.codigo)
    assertTrue(r.sinCuerpo)
    assertNull(r.json)
  }

  @Test fun hostYOrigenYCors() {
    assertEquals(421, srv.atender(PedidoLan("GET", "/v1/hola", mapOf("host" to "evil.com")), "192.168.1.9").codigo)
    assertEquals(421, srv.atender(PedidoLan("GET", "/v1/hola", emptyMap()), "192.168.1.9").codigo)
    assertEquals(200, srv.atender(PedidoLan("GET", "/v1/hola", mapOf("host" to "caja.local:9120")), "192.168.1.9").codigo)
    assertEquals(200, srv.atender(PedidoLan("GET", "/v1/hola", mapOf("host" to "localhost:9120")), "127.0.0.1").codigo)
    for (o in listOf("http://levodev.app", "https://levodev.app.evil.com", "https://evil.com", "null"))
      assertEquals(o, 403, srv.atender(pedido("GET", "/v1/hola", mapOf("origin" to o)), "192.168.1.9").codigo)
    val ok = srv.atender(pedido("GET", "/v1/hola", mapOf("origin" to "https://komo.levodev.app")), "192.168.1.9")
    assertEquals(200, ok.codigo)
    assertEquals("https://komo.levodev.app", ok.cabeceras["Access-Control-Allow-Origin"])
    assertEquals("Origin", ok.cabeceras["Vary"])
    assertNull(ok.cabeceras["Access-Control-Allow-Private-Network"])
    assertFalse(ok.cabeceras.values.contains("*"))
    // Preflight (Chrome PNA/LNA).
    val pre = srv.atender(pedido("OPTIONS", "/v1/imprimir", mapOf("origin" to "https://levodev.app")), "192.168.1.9")
    assertEquals(204, pre.codigo)
    assertEquals("true", pre.cabeceras["Access-Control-Allow-Private-Network"])
    assertEquals("https://levodev.app", pre.cabeceras["Access-Control-Allow-Origin"])
    assertEquals(403, srv.atender(pedido("OPTIONS", "/v1/imprimir", mapOf("origin" to "https://otra.com")), "192.168.1.9").codigo)
  }

  @Test fun holaSinDatosDelLocal() {
    val r = srv.atender(pedido("GET", "/v1/hola"), "192.168.1.9")
    assertEquals(setOf("ok", "app", "version", "equipo", "emparejable"), r.json!!.keySet())
    assertEquals("levoprint", r.json!!.getString("app"))
    assertEquals("1.10.0", r.json!!.getString("version"))
    assertEquals(15, r.json!!.getString("equipo").length)
    assertFalse(r.json!!.getBoolean("emparejable"))
  }

  @Test fun contenidoTamanoTokenYDesactivado() {
    assertEquals(415, srv.atender(pedido("POST", "/v1/emparejar", cuerpo = "{}"), "192.168.1.9").codigo)
    assertEquals(415, srv.atender(pedido("POST", "/v1/imprimir", mapOf("content-type" to "text/plain"), "{}"), "192.168.1.9").codigo)
    val sinPin = srv.atender(pedido("POST", "/v1/emparejar", json(), "{\"pin\":\"123456\"}"), "192.168.1.9")
    assertEquals(401, sinPin.codigo)
    assertEquals("SIN_PIN", sinPin.json!!.getString("error"))
    val noEmp = srv.atender(pedido("GET", "/v1/estado"), "192.168.1.9")
    assertEquals(401, noEmp.codigo)
    assertEquals("NO_EMPAREJADO", noEmp.json!!.getString("error"))
    val t = token()
    val auth = mapOf("authorization" to "Bearer $t") + json()
    assertEquals(200, srv.atender(pedido("GET", "/v1/estado", auth), "192.168.1.9").codigo)
    assertEquals(413, srv.atender(pedido("POST", "/v1/imprimir", auth, muyGrande = true), "192.168.1.9").codigo)
    assertEquals(400, srv.atender(pedido("POST", "/v1/imprimir", auth, "[1,2]"), "192.168.1.9").codigo)
    assertEquals("JSON_INVALIDO", srv.atender(pedido("POST", "/v1/imprimir", auth, "{malo"), "192.168.1.9").json!!.getString("error"))
    val imp = srv.atender(pedido("POST", "/v1/imprimir", auth, "{\"jobId\":\"abc12345\"}"), "192.168.1.9")
    assertEquals(999, imp.codigo)                  // el status del manejador manda y no va en el cuerpo
    assertFalse(imp.json!!.has("status"))
    assertEquals(404, srv.atender(pedido("GET", "/v1/nada", auth), "192.168.1.9").codigo)
    doble.bloq = true
    assertEquals(423, srv.atender(pedido("GET", "/v1/estado", auth), "192.168.1.9").codigo)
    assertEquals(423, srv.atender(pedido("POST", "/v1/emparejar", json(), "{}"), "192.168.1.9").codigo)
    assertEquals(200, srv.atender(pedido("GET", "/v1/hola"), "192.168.1.9").codigo)
  }

  @Test fun emparejarPorElServidorTopeGlobalYPinBloqueado() {
    emp.pedirPin()
    val pin = emp.pinVigente()!!.valor
    val malo = ((pin.toInt() + 1) % 1000000).toString().padStart(6, '0')
    assertEquals(401, srv.atender(pedido("POST", "/v1/emparejar", json(), "{\"pin\":\"$malo\",\"nombre\":\"Mozo\"}"), "192.168.1.9").codigo)
    val ok = srv.atender(pedido("POST", "/v1/emparejar", json(), "{\"pin\":\"$pin\",\"nombre\":\"Mozo\"}"), "192.168.1.9")
    assertEquals(200, ok.codigo)
    assertTrue(ok.json!!.getString("token").length == 43)
    // Tope global: 30 fallos por minuto entre todas las IP -> 429 ESPERA.
    emp.pedirPin()
    val malo2 = ((emp.pinVigente()!!.valor.toInt() + 1) % 1000000).toString().padStart(6, '0')
    var ultimo = 0
    for (i in 0 until 29) ultimo = srv.atender(pedido("POST", "/v1/emparejar", json(), "{\"pin\":\"$malo2\"}"), "192.168.2." + i).codigo
    assertEquals(401, ultimo)
    assertEquals(429, srv.atender(pedido("POST", "/v1/emparejar", json(), "{\"pin\":\"$malo2\"}"), "192.168.3.1").codigo)
  }

  @Test fun pinBloqueadoResponde423() {
    var t = 1_800_000_000_000L
    val e = EmparejadorLan(File(dir, "eq2.json")) { t }
    val s = ServidorLocal(e, "1.10.0", doble)
    e.pedirPin()
    val malo = ((e.pinVigente()!!.valor.toInt() + 1) % 1000000).toString().padStart(6, '0')
    for (i in 0 until 50) { if (i == 25) t += 61000; e.intentar(malo, "x", "10.9.0." + i) }
    val r = s.atender(pedido("POST", "/v1/emparejar", json(), "{\"pin\":\"$malo\"}"), "192.168.1.9")
    assertEquals(423, r.codigo)
    assertEquals("PIN_BLOQUEADO", r.json!!.getString("error"))
  }

  @Test fun rutasDelTecnico() {
    val normal = token()
    val r = srv.atender(pedido("GET", "/v1/tecnico/estado", mapOf("authorization" to "Bearer $normal")), "192.168.1.9")
    assertEquals(403, r.codigo)
    assertEquals("SOLO_TECNICO", r.json!!.getString("error"))
    assertTrue(doble.tecnicoLlamadas.isEmpty())
    val tec = token(tecnico = true)
    val ok = srv.atender(pedido("GET", "/v1/tecnico/estado", mapOf("authorization" to "Bearer $tec")), "192.168.1.9")
    assertEquals(200, ok.codigo)
    assertEquals("apk", ok.json!!.getString("plataforma"))
    assertEquals(404, srv.atender(pedido("POST", "/v1/tecnico/otra", mapOf("authorization" to "Bearer $tec") + json(), "{}"), "192.168.1.9").codigo)
    assertEquals(415, srv.atender(pedido("POST", "/v1/tecnico/buscar", mapOf("authorization" to "Bearer $tec")), "192.168.1.9").codigo)
    assertEquals(401, srv.atender(pedido("GET", "/v1/tecnico/estado"), "192.168.1.9").codigo)
    // [QA BAJO-3] el token técnico solo abre /v1/tecnico/*
    val est = srv.atender(pedido("GET", "/v1/estado", mapOf("authorization" to "Bearer $tec")), "192.168.1.9")
    assertEquals(403, est.codigo)
    assertEquals("TOKEN_TECNICO", est.json!!.getString("error"))
  }

  // [QA MEDIO-2] El token que llegó por la nube exige Origin (la app en un navegador siempre lo manda).
  @Test fun tokenDeLaNubeExigeOrigin() {
    val (nube, _) = emp.crearDeNube("komo", "abababababababab", "Mozo nube")!!
    val sin = srv.atender(pedido("GET", "/v1/estado", mapOf("authorization" to "Bearer $nube")), "192.168.1.9")
    assertEquals(403, sin.codigo)
    assertEquals("ORIGEN_REQUERIDO", sin.json!!.getString("error"))
    val con = srv.atender(pedido("GET", "/v1/estado", mapOf("authorization" to "Bearer $nube", "origin" to "https://komo.levodev.app")), "192.168.1.9")
    assertEquals(200, con.codigo)
    assertEquals(200, srv.atender(pedido("GET", "/v1/estado", mapOf("authorization" to "Bearer ${token()}")), "192.168.1.9").codigo)
  }

  // Socket de verdad en 127.0.0.1: Connection: close, 413 sin leer el cuerpo y puerto ocupado -> el siguiente.
  private fun http(puerto: Int, crudo: String): String = Socket().use { s ->
    s.connect(InetSocketAddress("127.0.0.1", puerto), 2000)
    s.soTimeout = 5000
    s.getOutputStream().write(crudo.toByteArray(Charsets.ISO_8859_1))
    s.getOutputStream().flush()
    String(s.getInputStream().readBytes(), Charsets.UTF_8)
  }

  @Test fun socketDeVerdad() {
    val p = srv.iniciar(0, "127.0.0.1")
    try {
      val r = http(p, "GET /v1/hola HTTP/1.1\r\nHost: 127.0.0.1:$p\r\nOrigin: https://levodev.app\r\n\r\n")
      assertTrue(r, r.startsWith("HTTP/1.1 200 OK"))
      assertTrue(r.contains("Connection: close"))
      assertTrue(r.contains("Access-Control-Allow-Origin: https://levodev.app"))
      assertTrue(r.contains("\"app\":\"levoprint\""))
      val t = token()
      val g = http(p, "POST /v1/imprimir HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $t\r\nContent-Type: application/json\r\nContent-Length: 70000\r\n\r\n{")
      assertTrue(g, g.startsWith("HTTP/1.1 413"))
      val ch = http(p, "POST /v1/imprimir HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n")
      assertTrue(ch, ch.startsWith("HTTP/1.1 411"))
      val okImp = http(p, "POST /v1/imprimir HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $t\r\nContent-Type: application/json\r\nContent-Length: 20\r\n\r\n{\"jobId\":\"abcdefgh\"}")
      assertTrue(okImp, okImp.startsWith("HTTP/1.1 999"))
      assertEquals("abcdefgh", doble.impresos.last().getString("jobId"))
    } finally { srv.detener() }
    assertFalse(srv.escuchando)
    // Puerto ocupado: prueba el siguiente.
    val ocupa = java.net.ServerSocket()
    ocupa.reuseAddress = false
    ocupa.bind(InetSocketAddress("127.0.0.1", 0))
    val base = ocupa.localPort
    try {
      val otro = ServidorLocal(emp, "1.10.0", doble)
      val p2 = try { otro.iniciar(base, "127.0.0.1") } catch (_: Exception) { -1 }
      // En Linux/Android un puerto en uso salta al siguiente; en Windows SO_REUSEADDR puede dejar compartirlo.
      try { if (p2 != -1) assertTrue(p2 in base..(base + 4)) } finally { otro.detener() }
    } finally { ocupa.close() }
  }
}
