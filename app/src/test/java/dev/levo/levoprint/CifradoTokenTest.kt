package dev.levo.levoprint

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher

// [LP-F2-M1] Cifrado del token para el navegador (RSA-OAEP SHA-256 / MGF1 SHA-256) y ciclo de agente_vinculos.
class CifradoTokenTest {
  private fun par(bits: Int = 2048) = KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
  private fun b64(b: ByteArray) = java.util.Base64.getEncoder().encodeToString(b)
  private fun descifrar(priv: PrivateKey, cifradoB64: String): String {
    val c = Cipher.getInstance(CifradoToken.TRANSFORMACION)
    c.init(Cipher.DECRYPT_MODE, priv, CifradoToken.PARAMS)
    return String(c.doFinal(java.util.Base64.getDecoder().decode(cifradoB64)), Charsets.UTF_8)
  }

  @Test fun cifraYDescifraConLosMismosParametros() {
    val kp = par()
    val token = EmparejadorLan.tokenNuevo()
    val cif = CifradoToken.cifrar(b64(kp.public.encoded), token)
    assertEquals(token, descifrar(kp.private, cif))
    // Dos cifrados del mismo texto son distintos (OAEP lleva azar).
    assertFalse(cif == CifradoToken.cifrar(b64(kp.public.encoded), token))
  }

  @Test fun sinParametrosExplicitosJavaUsaMgf1Sha1YNoDescifra() {
    // Lo que se evita: Cipher.getInstance(...OAEPWithSHA-256AndMGF1Padding) sin OAEPParameterSpec usa MGF1-SHA1.
    val kp = par()
    val cif = CifradoToken.cifrar(b64(kp.public.encoded), "token-de-prueba-123456")
    val c = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
    c.init(Cipher.DECRYPT_MODE, kp.private)
    try { c.doFinal(java.util.Base64.getDecoder().decode(cif)); fail("con MGF1-SHA1 no debería descifrar") } catch (_: Exception) {}
  }

  // Interoperabilidad: un cifrado hecho por WebCrypto (el del navegador) se descifra con los parámetros de Java.
  @Test fun descifraUnVectorDeWebCrypto() {
    val priv = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(VectorWebCrypto.PKCS8)))
    assertEquals(VectorWebCrypto.TEXTO, descifrar(priv, VectorWebCrypto.CIFRADO))
    // Y lo que cifra el APK con esa llave pública se descifra con la privada de WebCrypto (Java aquí; Node en QA:
    // se deja en build/m1_vector_apk.json para comprobarlo con crypto.subtle).
    val cif = CifradoToken.cifrar(VectorWebCrypto.SPKI, VectorWebCrypto.TEXTO)
    assertEquals(VectorWebCrypto.TEXTO, descifrar(priv, cif))
    try { java.io.File("build").mkdirs(); java.io.File("build/m1_vector_apk.json").writeText(JSONObject().put("cifrado", cif).put("texto", VectorWebCrypto.TEXTO).toString()) } catch (_: Exception) {}
  }

  @Test fun llavesQueNoSirven() {
    for (mala in listOf(null, "", "no-es-base64!!", b64(ByteArray(40)), b64(par(1024).public.encoded), "A".repeat(1300))) {
      try { CifradoToken.cifrar(mala, "x"); fail("debió rechazar: " + mala?.take(20)) } catch (_: CifradoToken.ClaveInvalida) {}
    }
    val ec = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    try { CifradoToken.cifrar(b64(ec.public.encoded), "x"); fail("EC no es RSA") } catch (_: CifradoToken.ClaveInvalida) {}
  }

  // ---- VinculosNube: ciclo de <pfx>_agente_vinculos ----
  private class Reloj(var t: Long = 1_800_000_000_000L) { fun ahora() = t }

  @Test fun pendienteCreaEquipoYEntregaEnLaSiguienteLlamada() {
    val reloj = Reloj()
    val dir = java.nio.file.Files.createTempDirectory("lp-m1").toFile()
    val emp = EmparejadorLan(java.io.File(dir, "eq.json"), reloj::ahora)
    val v = VinculosNube("komo", emp, reloj::ahora)
    val kp = par()
    val llamadas = ArrayList<JSONObject>()
    val rpc = { fn: String, p: JSONObject ->
      assertEquals("komo_agente_vinculos", fn)
      llamadas.add(JSONObject(p.toString()))
      if (llamadas.size == 1) JSONObject().put("ok", true).put("pendientes", JSONArray()
        .put(JSONObject().put("id", "v1").put("ref", "0123456789abcdef").put("nombre", "Mozo <1>").put("clave_pub", b64(kp.public.encoded)))
        .put(JSONObject().put("id", "v2").put("ref", "fedcba9876543210").put("nombre", "Caja").put("clave_pub", "basura")))
        .put("revocados", JSONArray())
      else JSONObject().put("ok", true).put("pendientes", JSONArray()).put("revocados", JSONArray())
    }
    val r = v.ciclo("dev-1", "apk/1.10.0", rpc)!!
    assertEquals(1, r.creados)
    assertEquals(2, llamadas.size)
    assertFalse(llamadas[0].has("entregas"))
    assertEquals("apk/1.10.0", llamadas[0].getString("version"))
    val ent = llamadas[1].getJSONArray("entregas")
    assertEquals(2, ent.length())
    val e1 = ent.getJSONObject(0)
    assertEquals("v1", e1.getString("id"))
    assertTrue(e1.getString("vence").endsWith("Z"))
    val token = descifrar(kp.private, e1.getString("cifrado"))
    val eq = emp.validar(token)
    assertNotNull(eq)
    assertEquals("nube", eq!!.origen)
    assertEquals("Mozo 1", eq.nombre)
    assertEquals("CLAVE_INVALIDA", ent.getJSONObject(1).getString("error"))
    assertEquals(1, emp.lista().size)            // la llave mala no creó equipo
    // El token no queda en disco (solo su sha256).
    val disco = java.io.File(dir, "eq.json").readText()
    assertFalse(disco.contains(token))
    assertTrue(disco.contains(EmparejadorLan.sha(token)))

    // Mismo ref otra vez: REEMPLAZA (el token viejo deja de servir) y revocados lo quita.
    llamadas.clear()
    reloj.t += 61000
    val kp2 = par()
    var paso = 0
    v.ciclo("dev-1", "apk/1.10.0", { _, p ->
      paso++
      if (paso == 1) JSONObject().put("ok", true).put("pendientes", JSONArray().put(JSONObject().put("id", "v3").put("ref", "0123456789abcdef").put("nombre", "Mozo 1").put("clave_pub", b64(kp2.public.encoded))))
      else { llamadas.add(p); JSONObject().put("ok", true) }
    })
    val token2 = descifrar(kp2.private, llamadas[0].getJSONArray("entregas").getJSONObject(0).getString("cifrado"))
    // [Re-QA BAJO-1] El viejo sigue en gracia hasta que se usa el nuevo; al usarse el nuevo, el viejo deja de servir.
    assertTrue(emp.validar(token)!!.gracia)
    assertNotNull(emp.validar(token2))
    assertNull(emp.validar(token))
    reloj.t += 61000
    v.ciclo("dev-1", "apk/1.10.0", { _, _ -> JSONObject().put("ok", true).put("revocados", JSONArray().put("0123456789abcdef")) })
    assertNull(emp.validar(token2))
    assertEquals(0, emp.lista().size)
  }

  @Test fun rpcAusenteEsperaDiezMinutosYCadaSesentaSegundos() {
    val reloj = Reloj()
    val emp = EmparejadorLan(java.io.File(java.nio.file.Files.createTempDirectory("lp-m1").toFile(), "eq.json"), reloj::ahora)
    val v = VinculosNube("kipu", emp, reloj::ahora)
    var n = 0
    val ausente = { _: String, _: JSONObject -> n++; throw RpcError("kipu_agente_vinculos", 404, "Could not find the function", "{}", "PGRST202") }
    assertTrue(v.ciclo("d", "apk/1.10.0", ausente)!!.ausente)
    reloj.t += 9 * 60000
    assertNull(v.ciclo("d", "apk/1.10.0", ausente, forzar = true))
    assertEquals(1, n)
    reloj.t += 61000
    v.ciclo("d", "apk/1.10.0", ausente)
    assertEquals(2, n)
    // Con la RPC presente: no más de una vuelta cada 60 s (salvo forzar).
    reloj.t += 11 * 60000
    var m = 0
    val ok = { _: String, _: JSONObject -> m++; JSONObject().put("ok", true) }
    v.ciclo("d", "apk/1.10.0", ok); v.ciclo("d", "apk/1.10.0", ok)
    assertEquals(1, m)
  }
}
