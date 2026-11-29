package dev.levo.levoprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// [LP-O02 · APK] PIN y tokens de la red del local: mismas reglas que agente/lib/emparejar.js (prueba_lan.cjs),
// con reloj simulado. [LP-F2-M6] token técnico de 8 h. [LP-F2-M1] equipos de la nube por ref.
class EmparejarLanTest {
  private class Reloj(var t: Long = 1_800_000_000_000L) { fun ahora() = t }
  private fun tmp(): File = java.nio.file.Files.createTempDirectory("lp-emp").toFile()
  private fun pinDe(e: EmparejadorLan) = e.pinVigente()!!.valor
  private fun otro(p: String) = ((p.toInt() + 1) % 1000000).toString().padStart(6, '0')

  @Test fun sinEmparejarEquipoNoHayPinYElPinSirveUnaVez() {
    val r = Reloj(); val f = File(tmp(), "eq.json")
    val e = EmparejadorLan(f, r::ahora)
    assertNull(e.pinVigente())
    assertEquals("SIN_PIN", e.intentar("123456", "Mozo", "192.168.1.20").getString("error"))
    assertTrue(e.pedirPin().getBoolean("ok"))
    val pin = pinDe(e)
    assertEquals(6, pin.length)
    assertEquals("PIN_INVALIDO", e.intentar(otro(pin), "Mozo", "192.168.1.20").getString("error"))
    val ok = e.intentar(pin.substring(0, 3) + " " + pin.substring(3), "Mozo <Juan>", "192.168.1.20")
    assertTrue(ok.getBoolean("ok"))
    val token = ok.getString("token")
    assertEquals(43, token.length)                       // 32 bytes en base64url
    assertEquals("Mozo Juan", ok.getJSONObject("equipo").getString("nombre"))
    assertTrue(ok.getString("vence").endsWith("Z"))
    // Un solo uso: no se genera otro solo.
    assertNull(e.pinVigente())
    assertEquals("SIN_PIN", e.intentar(pin, "Otro", "192.168.1.21").getString("error"))
    assertNotNull(e.validar(token))
    assertNull(e.validar(token + "x"))
    assertNull(e.validar("corto"))
    // En disco solo el sha256.
    val disco = f.readText()
    assertFalse(disco.contains(token))
    assertTrue(disco.contains(EmparejadorLan.sha(token)))
    // Reiniciar LevoPrint: el token sigue valiendo.
    assertNotNull(EmparejadorLan(f, r::ahora).validar(token))
  }

  @Test fun pinVenceALosTresMinutosYUnoALaVez() {
    val r = Reloj()
    val e = EmparejadorLan(File(tmp(), "eq.json"), r::ahora)
    e.pedirPin()
    val p1 = pinDe(e)
    e.pedirPin()                                         // otro reemplaza al anterior
    val p2 = pinDe(e)
    if (p1 != p2) assertEquals("PIN_INVALIDO", e.intentar(p1, "x", "192.168.1.30").getString("error"))
    r.t += EmparejadorLan.PIN_MS + 1
    assertEquals("PIN_VENCIDO", e.intentar(p2, "x", "192.168.1.31").getString("error"))
    e.anularPin()                                        // apagar el interruptor
    assertEquals("SIN_PIN", e.intentar(p2, "x", "192.168.1.31").getString("error"))
  }

  @Test fun frenoPorIpYTopeGlobal() {
    val r = Reloj()
    val e = EmparejadorLan(File(tmp(), "eq.json"), r::ahora)
    e.pedirPin()
    val malo = otro(pinDe(e))
    repeat(5) { assertEquals("PIN_INVALIDO", e.intentar(malo, "x", "10.0.0.5").getString("error")) }
    val esp = e.intentar(pinDe(e), "x", "10.0.0.5")
    assertEquals("ESPERA", esp.getString("error"))            // ni el bueno entra durante la espera de esa IP
    assertTrue(esp.getInt("esperaS") in 1..60)
    // Global: 30 fallos por minuto entre todas las IP (el PIN no se anula).
    for (i in 0 until 25) e.intentar(malo, "x", "10.0.1." + i)
    assertEquals("ESPERA", e.intentar(malo, "x", "10.0.2.1").getString("error"))
    r.t += 61000
    assertTrue(e.intentar(pinDe(e), "Caja", "10.0.3.1").getBoolean("ok"))
  }

  @Test fun cincuentaFallosAnulanYBloqueanDiezMinutosHastaOtroPin() {
    val r = Reloj()
    val f = File(tmp(), "eq.json")
    val e = EmparejadorLan(f, r::ahora)
    e.pedirPin()
    val malo = otro(pinDe(e))
    var ultimo = ""
    for (i in 0 until 50) {
      if (i > 0 && i % 25 == 0) r.t += 61000                // sin pasar el tope global
      ultimo = e.intentar(malo, "x", "192.168.5." + i).getString("error")
    }
    assertEquals("PIN_ANULADO", ultimo)
    assertEquals("PIN_BLOQUEADO", e.intentar(malo, "x", "192.168.6.1").getString("error"))
    assertFalse(e.pedirPin().getBoolean("ok"))
    assertFalse(e.pedirOtroPin().getBoolean("ok"))
    // Reiniciar no lo borra.
    val e2 = EmparejadorLan(f, r::ahora)
    assertTrue(e2.estadoBloqueo().bloqueado)
    r.t += EmparejadorLan.BLOQUEO_PIN_MS + 1000
    assertFalse("pasados los 10 min no se genera otro solo", e2.pedirPin().getBoolean("ok"))
    assertTrue(e2.pedirOtroPin().getBoolean("ok"))
    assertFalse(e2.estadoBloqueo().bloqueado)
    assertNotNull(e2.pinVigente())
  }

  @Test fun acumuladoEntrePinsBloqueaYSobreviveAlReinicio() {
    val r = Reloj()
    val f = File(tmp(), "eq.json")
    var e = EmparejadorLan(f, r::ahora)
    var res = ""
    var acumulado = false
    for (i in 0 until 100) {
      if (i % 20 == 0) { r.t += 61000; assertTrue(e.pedirPin().getBoolean("ok")) }   // muchos PIN, pocos intentos por PIN
      if (i == 50) e = EmparejadorLan(f, r::ahora).also { it.pedirPin() }              // reiniciar no limpia el contador
      val x = e.intentar(otro(pinDe(e)), "x", "172.16.0." + i)
      res = x.getString("error"); acumulado = x.optBoolean("acumulado")
    }
    assertEquals("PIN_BLOQUEADO", res)
    assertTrue(acumulado)
    val e2 = EmparejadorLan(f, r::ahora)
    assertTrue(e2.estadoBloqueo().acumulado)
    assertFalse("«Emparejar equipo» no lo levanta", e2.pedirPin().getBoolean("ok"))
    assertTrue("«Otro PIN» sí", e2.pedirOtroPin().getBoolean("ok"))
    assertEquals(0, e2.fallosAcumulados().semana)
  }

  // [Re-QA BAJO-2] El token del PIN vence a los 30 días sin uso (antes 90); cada uso lo renueva.
  @Test fun tokenVenceATreintaDiasSinUsoYElUsoLoRenueva() {
    val r = Reloj()
    val e = EmparejadorLan(File(tmp(), "eq.json"), r::ahora)
    e.pedirPin()
    val t1 = e.intentar(pinDe(e), "A", "192.168.1.2").getString("token")
    e.pedirPin()
    val t2 = e.intentar(pinDe(e), "B", "192.168.1.3").getString("token")
    r.t += 25L * 86400000L
    assertNotNull(e.validar(t1))                         // uso: renueva t1
    r.t += 10L * 86400000L
    assertNotNull(e.validar(t1))
    assertNull(e.validar(t2))                            // 35 días sin uso
    assertEquals(1, e.lista().size)
    assertTrue(e.quitar(e.lista()[0].id))
    assertNull(e.validar(t1))
  }

  @Test fun tokenTecnicoVenceALasOchoHorasSinRenovarse() {
    val r = Reloj()
    val e = EmparejadorLan(File(tmp(), "eq.json"), r::ahora)
    e.pedirPin(tecnico = true)
    assertTrue(e.pinVigente()!!.tecnico)
    val ok = e.intentar(pinDe(e), "ERP", "192.168.1.9")
    assertTrue(ok.getBoolean("tecnico"))
    val t = ok.getString("token")
    assertTrue(e.validar(t)!!.tecnico)
    r.t += 7L * 3600000L
    assertNotNull(e.validar(t))                          // usado a las 7 h: NO se renueva
    r.t += 3600000L + 1000L
    assertNull(e.validar(t))
    // El PIN normal da token normal.
    e.pedirPin()
    assertFalse(e.validar(e.intentar(pinDe(e), "Mozo", "192.168.1.10").getString("token"))!!.tecnico)
  }

  @Test fun equiposDeLaNubePorRefYArchivoConBasura() {
    val r = Reloj()
    val f = File(tmp(), "eq.json")
    val e = EmparejadorLan(f, r::ahora)
    val (a, _) = e.crearDeNube("komo", "0123456789abcdef", "Mozo")!!
    val (b, vb) = e.crearDeNube("komo", "0123456789abcdef", "Mozo")!!
    val (c, _) = e.crearDeNube("kipu", "0123456789abcdef", "Caja")!!
    // [QA MEDIO-2] el de la nube vence a las 24 h
    assertEquals(r.ahora() + EmparejadorLan.VIDA_NUBE_MS, vb)
    // [Re-QA BAJO-1] el anterior sigue en gracia hasta que se usa el nuevo
    assertTrue(e.validar(a)!!.gracia)
    assertEquals("nube", e.validar(b)!!.origen)
    assertNull(e.validar(a))
    // y si el nuevo no se usa, el anterior vence a los 10 min
    val (g1, _) = e.crearDeNube("komo", "9999999999999999", "G")!!
    val (g2, _) = e.crearDeNube("komo", "9999999999999999", "G")!!
    assertNotNull(e.validar(g1))
    r.t += EmparejadorLan.GRACIA_REEMPLAZO_MS + 1
    assertNull(e.validar(g1))
    assertNotNull(e.validar(g2))
    // [Re-QA2 BAJO-1] cifrado fallido: fuera el nuevo y el anterior recupera su vencimiento sin gracia
    val (d1, v1) = e.crearDeNube("komo", "8888888888888888", "D")!!
    val (d2, _) = e.crearDeNube("komo", "8888888888888888", "D")!!
    assertTrue(e.validar(d1)!!.gracia)
    e.deshacerNube("komo", "8888888888888888", d2)
    assertNull(e.validar(d2))
    val eq1 = e.validar(d1)!!
    assertFalse(eq1.gracia)
    assertEquals(v1, eq1.vence)
    assertNotNull(e.validar(c))
    assertTrue(e.quitarRef("komo", "0123456789abcdef"))
    assertNull(e.validar(b))
    assertNotNull(e.validar(c))
    f.writeText("{basura no json")
    assertEquals(0, EmparejadorLan(f, r::ahora).lista().size)
    f.writeText("""{"equipos":[{"id":"x","hash":"no-hex","vence":1}],"fallos":["a",1,9999999999999999],"bloqueo":{"hasta":"x"}}""")
    val e3 = EmparejadorLan(f, r::ahora)
    assertEquals(0, e3.lista().size)
    assertFalse(e3.estadoBloqueo().bloqueado)
  }
}
