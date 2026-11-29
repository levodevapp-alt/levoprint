package dev.levo.levoprint

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

// [LP-O02 · APK] Diario anti-duplicado: mismas reglas que agente/lib/diario.js (prueba_lan.cjs).
class DiarioTest {
  private class Reloj(var t: Long = 1_800_000_000_000L) { fun ahora() = t }
  private fun tmp(): File = File(java.nio.file.Files.createTempDirectory("lp-diario").toFile(), "d.jsonl")

  private fun imprimir(d: Diario, job: String, est: String, origen: String = "LAN", pfx: String = "komo",
                       envios: AtomicInteger = AtomicInteger(), sellos: MutableList<Boolean> = ArrayList(),
                       falla: Exception? = null): Diario.Resultado =
    d.procesar(Diario.claveDe(job, est), job, est, pfx, origen, "COMANDA",
      render = { reimp -> sellos.add(reimp); "papel" + (if (reimp) " REIMPRESION" else "") },
      enviar = { envios.incrementAndGet(); if (falla != null) throw falla })

  @Test fun mismoPapelNoSaleDosVecesPeroEnOtraEstacionSi() {
    val d = Diario(tmp())
    val n = AtomicInteger()
    assertEquals("IMPRESO", imprimir(d, "cli-0001:cocina", "cocina", envios = n).estado)
    assertEquals("YA_IMPRESO", imprimir(d, "cli-0001:cocina", "cocina", envios = n).estado)
    assertEquals(1, n.get())
    assertEquals("IMPRESO", imprimir(d, "cli-0001:cocina", "barra", envios = n).estado)
    assertEquals(2, n.get())
  }

  @Test fun dudosoSaleConSelloYFalloSaleNormal() {
    val f = tmp()
    val d = Diario(f)
    val sellos = ArrayList<Boolean>()
    try { imprimir(d, "job-dudoso-1", "e1", sellos = sellos, falla = ErrorImpresion("ENVIO_CORTADO", dudoso = true)); fail() }
    catch (e: FalloDiario) { assertEquals("DUDOSO", e.estadoDiario) }
    // Si ahora falla SIN mandar nada, sigue DUDOSO (el primero pudo salir).
    try { imprimir(d, "job-dudoso-1", "e1", sellos = sellos, falla = ErrorImpresion("IMPRESORA_NO_RESPONDE", dudoso = false, antesDeEnviar = true)); fail() }
    catch (e: FalloDiario) { assertEquals("DUDOSO", e.estadoDiario) }
    val r = imprimir(d, "job-dudoso-1", "e1", sellos = sellos)
    assertTrue(r.reimpresion)
    assertEquals(listOf(false, true, true), sellos)

    sellos.clear()
    try { imprimir(d, "job-fallo-01", "e1", sellos = sellos, falla = ErrorImpresion("IMPRESORA_NO_RESPONDE", dudoso = false)); fail() }
    catch (e: FalloDiario) { assertEquals("FALLO", e.estadoDiario) }
    assertFalse(imprimir(d, "job-fallo-01", "e1", sellos = sellos).reimpresion)
    assertEquals(listOf(false, false), sellos)
  }

  @Test fun renderFallidoNoTocaElDiarioYEnviandoAlReiniciarEsDudoso() {
    val f = tmp()
    val d = Diario(f)
    try {
      d.procesar(Diario.claveDe("job-render-1", "e1"), "job-render-1", "e1", "komo", "LAN", "COMANDA",
        render = { throw IllegalStateException("papel roto") }, enviar = { fail("no debía enviar") })
      fail()
    } catch (e: IllegalStateException) {}
    assertEquals(null, d.estado(Diario.claveDe("job-render-1", "e1")))
    // Corte de luz con el papel ENVIANDO: al volver es DUDOSO (y la línea cortada se ignora).
    f.appendText(JSONObject().put("k", "job-corte-01|e1").put("j", "job-corte-01").put("est", "e1").put("e", "ENVIANDO").put("ts", System.currentTimeMillis()).toString() + "\n")
    f.appendText("{\"k\":\"cortad")
    val d2 = Diario(f)
    assertEquals("DUDOSO", d2.estado("job-corte-01|e1"))
    assertEquals(1, d2.lineasMalas)
    val sellos = ArrayList<Boolean>()
    imprimir(d2, "job-corte-01", "e1", sellos = sellos)
    assertEquals(listOf(true), sellos)
  }

  @Test fun retencionDeSieteDiasYArchivoBinario() {
    val r = Reloj()
    val f = tmp()
    val d = Diario(f, ahora = r::ahora)
    imprimir(d, "job-viejo-01", "e1")
    r.t += 8L * 86400000L
    imprimir(d, "job-nuevo-01", "e1")
    val d2 = Diario(f, ahora = r::ahora)
    assertEquals(null, d2.estado("job-viejo-01|e1"))
    assertEquals("IMPRESO", d2.estado("job-nuevo-01|e1"))
    f.writeBytes(ByteArray(300) { (it * 7).toByte() })
    val d3 = Diario(f, ahora = r::ahora)
    assertEquals(0, d3.recientes().length())
  }

  @Test fun carreraDeDosPedidosConLaMismaClaveSaleUnaVez() {
    val d = Diario(tmp())
    val n = AtomicInteger()
    val listo = CountDownLatch(1)
    val hilos = (1..4).map { Thread { listo.await(); imprimir(d, "job-carrera-1", "e1", envios = n) } }
    hilos.forEach { it.start() }
    listo.countDown()
    hilos.forEach { it.join() }
    assertEquals(1, n.get())
  }

  @Test fun claveDeLaNubeSoloCruzaComandaYPrecuenta() {
    val com = JSONObject().put("id", 77).put("tipo", "COMANDA").put("estacion", "e1").put("payload", JSONObject().put("jobId", "cli-1234:e1"))
    assertEquals("cli-1234:e1|e1" to "cli-1234:e1", Diario.claveDeNube("komo", com))
    val tic = JSONObject().put("id", 78).put("tipo", "TICKET").put("estacion", "e1").put("payload", JSONObject().put("jobId", "cli-1234:e1"))
    assertEquals("nube:komo:78|e1" to "nube:komo:78", Diario.claveDeNube("komo", tic))
    val sin = JSONObject().put("id", "u-9").put("tipo", "PRECUENTA").put("estacion", "e2").put("payload", JSONObject())
    assertEquals("nube:kipu:u-9", Diario.claveDeNube("kipu", sin).second)
    assertFalse(Diario.jobIdValido("nube:komo:1"))
    assertFalse(Diario.jobIdValido("corto"))
    assertFalse(Diario.jobIdValido("con espacio 123"))
    assertTrue(Diario.jobIdValido("a1b2c3d4-uuid.x_y:z"))
    // Lo impreso por la nube no se reporta a agente_lan.
    val d = Diario(tmp())
    imprimir(d, "cli-1234:e1", "e1", origen = "NUBE")
    assertEquals(0, d.sinReportar("komo").size)
  }

  @Test fun sinReportarYRespuestaPorFilaClaveEstacion() {
    val r = Reloj()
    val f = tmp()
    val d = Diario(f, ahora = r::ahora)
    imprimir(d, "job-a-00001", "e1"); r.t += 1000
    imprimir(d, "job-a-00001", "e2"); r.t += 1000
    imprimir(d, "job-b-00001", "e1"); r.t += 1000
    imprimir(d, "job-otra-app", "e1", pfx = "kipu")
    val lote = d.sinReportar("komo")
    assertEquals(listOf("job-b-00001", "job-a-00001", "job-a-00001"), lote.map { it.clave })   // más reciente primero
    assertEquals(listOf("e1", "e2", "e1"), lote.map { it.estacion })
    // Detallada: el mismo jobId registrado en e1 y rechazado en e2.
    val c = d.marcarRespuesta(lote, JSONObject()
      .put("registrados_det", JSONArray().put(JSONObject().put("clave", "job-a-00001").put("estacion", "e1")))
      .put("rechazados_det", JSONArray().put(JSONArray().put("job-a-00001").put("e2"))))
    assertEquals(1, c.registrados); assertEquals(1, c.rechazados)
    assertEquals(listOf("job-b-00001"), d.sinReportar("komo").map { it.clave })
    // Compatible (solo claves): marca las filas de ESTE lote con esa clave.
    assertEquals(1, d.marcarRespuesta(d.sinReportar("komo"), JSONObject().put("registrados", JSONArray().put("job-b-00001"))).registrados)
    assertEquals(0, d.sinReportar("komo").size)
    // «rechazado» sigue tras reiniciar.
    assertEquals(0, Diario(f, ahora = r::ahora).sinReportar("komo").size)
    assertEquals(1, d.sinReportar("kipu").size)
  }

  @Test fun topeDeVeinteEnviosSinRespuesta() {
    val d = Diario(tmp())
    imprimir(d, "job-tope-001", "e1")
    for (i in 1..19) d.marcarRespuesta(d.sinReportar("komo"), JSONObject())
    assertEquals(1, d.sinReportar("komo").size)
    assertEquals(1, d.marcarRespuesta(d.sinReportar("komo"), JSONObject()).agotados)
    assertEquals(0, d.sinReportar("komo").size)
  }
}
