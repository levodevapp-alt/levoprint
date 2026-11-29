package dev.levo.levoprint

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// [LP-F2-M3] Huellas y movidas · [LP-F2-M4 · M6] identificar (marca) y validaciones de cambiar_ip.
class TecnicoHuellasTest {
  private class Reloj(var t: Long = 1_800_000_000_000L) { fun ahora() = t }
  private fun tmp(): File = java.nio.file.Files.createTempDirectory("lp-tec").toFile()
  private val ifaces = listOf("192.168.1.40" to 24)

  @Test fun marcaPorTituloServidorOGsI() {
    assertEquals("epson", Tecnico.marcaDe("EPSON TM-T20III", null, null, null, true))
    assertEquals("epson", Tecnico.marcaDe(null, null, "EPSON", "TM-m30", false))
    assertEquals("star", Tecnico.marcaDe("Star Micronics TSP100", null, null, null, true))
    assertEquals("star", Tecnico.marcaDe(null, "StarPRNT", null, null, true))
    assertEquals("xprinter", Tecnico.marcaDe("XPrinter XP-N160II", null, null, null, true))
    assertEquals("generica", Tecnico.marcaDe("Printer Web", "lwIP/1.4", null, null, true))
    assertEquals("desconocida", Tecnico.marcaDe(null, null, null, null, false))
  }

  @Test fun validacionesDeCambiarIp() {
    assertNull(Tecnico.validarCambio("192.168.1.50", "192.168.1.60", null, null, ifaces))
    assertNull(Tecnico.validarCambio("192.168.1.50", "192.168.1.60", "255.255.255.0", "192.168.1.1", ifaces))
    assertEquals("IP_INVALIDA", Tecnico.validarCambio("192.168.1.50", "192.168.1.255", null, null, ifaces))
    assertEquals("IP_INVALIDA", Tecnico.validarCambio("192.168.1.50", "192.168.1.0", null, null, ifaces))
    assertEquals("IP_INVALIDA", Tecnico.validarCambio("192.168.1.50", "192.168.1.40", null, null, ifaces))   // la de este equipo
    assertEquals("IP_INVALIDA", Tecnico.validarCambio("192.168.1.50", "192.168.1.50", null, null, ifaces))
    assertEquals("IP_INVALIDA", Tecnico.validarCambio("192.168.1.50", "8.8.8.8", null, null, ifaces))
    assertEquals("IP_INVALIDA", Tecnico.validarCambio("192.168.1.50", "192.168.1.60", "255.0.255.0", null, ifaces))
    assertEquals("IP_INVALIDA", Tecnico.validarCambio(null, "192.168.1.60", null, null, ifaces))
    assertEquals("OTRA_RED", Tecnico.validarCambio("192.168.1.50", "192.168.2.60", null, null, ifaces))
    assertEquals("OTRA_RED", Tecnico.validarCambio("192.168.1.50", "192.168.1.60", null, "192.168.9.1", ifaces))
    assertEquals("OTRA_RED", Tecnico.validarCambio("192.168.1.50", "192.168.1.60", null, null, emptyList()))
    assertTrue(Tecnico.mascaraValida("255.255.252.0"))
    assertFalse(Tecnico.mascaraValida("255.255.255.255"))
  }

  @Test fun cambiarIpHoyDaLosPasosPorMarca() {
    val b = JSONObject().put("ip", "192.168.1.50").put("nueva", "192.168.1.60")
    val idEpson = { _: String -> JSONObject().put("ok", true).put("marca", "epson").put("web", "http://192.168.1.50/") }
    val r = Tecnico.cambiarIp(b, ifaces, null, responde = { true }, ocupada = { false }, identificar = idEpson)
    assertEquals("MARCA_SIN_HERRAMIENTA", r.getString("error"))
    assertEquals("epson", r.getString("marca"))
    assertEquals("http://192.168.1.50/", r.getString("web"))
    assertTrue(r.getJSONArray("pasos").length() >= 3)
    assertTrue(Tecnico.HERRAMIENTAS.isEmpty())   // ningún comando automático sin probarlo con la impresora real
    assertEquals("IP_OCUPADA", Tecnico.cambiarIp(b, ifaces, null, { true }, { true }, idEpson).getString("error"))
    assertEquals("IMPRESORA_NO_RESPONDE", Tecnico.cambiarIp(b, ifaces, null, { false }, { false }, idEpson).getString("error"))
    assertEquals("OTRA_RED", Tecnico.cambiarIp(JSONObject().put("ip", "10.0.0.5").put("nueva", "10.0.0.6"), ifaces, null, { true }, { false }, idEpson).getString("error"))
    for (m in listOf("star", "xprinter", "generica", "desconocida")) assertTrue(Tecnico.pasos(m, "192.168.1.50", null, false).length() >= 2)
  }

  @Test fun identificarRechazaIpQueNoEsDelLocal() {
    assertEquals("IP_INVALIDA", Tecnico.identificar("8.8.8.8", null).getString("error"))
  }

  @Test fun huellaCoincidePorNombreOSerieNoPorModelo() {
    assertTrue(Huellas.coincide(Huella("epson1a2b.lan"), Huella("EPSON1A2B.LAN")))
    assertTrue(Huellas.coincide(Huella(serie = "X5ZK001234"), Huella("otra", serie = "X5ZK001234")))
    assertFalse(Huellas.coincide(Huella(modelo = "TM-T20III"), Huella(modelo = "TM-T20III")))
    assertFalse(Huellas.coincide(Huella("a.lan"), null))
  }

  @Test fun movidaPersisteVenceYBarridoCadaDosMinutos() {
    val r = Reloj()
    val f = File(tmp(), "h.json")
    val h = Huellas(f, r::ahora)
    h.aprender("192.168.1.50", 9100, Huella("epson1a2b.lan"))
    h.mover("192.168.1.50", 9100, "192.168.1.77", 9100)
    val h2 = Huellas(f, r::ahora)
    assertEquals("192.168.1.77", h2.movidaDe("192.168.1.50", 9100)!!.ip)
    assertEquals("epson1a2b.lan", h2.huella("192.168.1.77", 9100)!!.nombre)
    assertTrue(h2.puedeBarrer("192.168.1.50", 9100))
    assertFalse(h2.puedeBarrer("192.168.1.50", 9100))
    r.t += Huellas.BARRIDO_CADA_MS + 1
    assertTrue(h2.puedeBarrer("192.168.1.50", 9100))
    r.t += Huellas.VIDA_MOVIDA_MS + 1
    assertNull(h2.movidaDe("192.168.1.50", 9100))
    assertNull(Huellas(f, r::ahora).movidaDe("192.168.1.50", 9100))
    h2.mover("192.168.1.50", 9100, "192.168.1.78", 9100)
    h2.quitarMovida("192.168.1.50", 9100)
    assertNull(h2.movidaDe("192.168.1.50", 9100))
    assertNotNull(h2.huella("192.168.1.50", 9100))
    f.writeText("basura")
    assertTrue(Huellas(f, r::ahora).todas().isEmpty())
  }
}
