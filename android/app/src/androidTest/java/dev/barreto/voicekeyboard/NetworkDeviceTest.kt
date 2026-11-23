package dev.barreto.voicekeyboard

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class NetworkDeviceTest {
    @Test fun picksInstalledOllamaModelOnBothServers() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ditaWriting") == "true")
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val current = Prefs(target).load()
        val servers = current.availableComputers.take(2)
        assertEquals(2, servers.size)
        for (server in servers) {
            val settings = current.useComputer(server)
            val catalog = RelayClient.writingModels(settings, WritingAgent.OLLAMA)
            assertTrue(catalog.models.any { it.id == catalog.selected })
            val result = RelayClient.rewrite(settings, "oi, o deploy de hoje está pronto para o teste",
                WritingAgent.OLLAMA.wire, WritingTone.PROFESSIONAL, catalog.selected)
            assertTrue(result.isNotBlank())
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("ditaWriting", "${server.label}: ${catalog.models.size} modelos; reescrita com ${catalog.selected}")
            })
        }
    }

    /** Opt-in: o aparelho já precisa conhecer dois servidores reais. Só trafega texto sintético. */
    @Test fun switchesClipboardBetweenSavedServers() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ditaNetwork") == "true")
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = Prefs(target).load()
        val servers = settings.availableComputers
        assertTrue("O aparelho precisa de dois servidores configurados", servers.size >= 2)
        val ctx = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) = target.getSharedPreferences("test_network_$name", mode)
        }
        for (pc in servers.take(2)) {
            val s = settings.copy(clipServer = pc.url, clipReceive = true)
            assertEquals(settings.computer, s.computer)
            val marker = "Dita QA Android " + UUID.randomUUID()
            val seen = CompletableDeferred<Unit>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val link = ClipLink(ctx, scope) { batch, _ -> if (batch.any { item -> item.text == marker }) seen.complete(Unit) }
            try {
                withContext(Dispatchers.Main) { link.start(s) }
                assertNull(link.send(s, "$marker envio", "S24+"))
                // Um segundo cliente publica no mesmo servidor. O teclado deve entregar pelo SSE ou pela recuperação.
                val c = URL(pc.url + "/v1/clip").openConnection() as HttpURLConnection
                try {
                    Pairing.secure(c, pc.url, pc.pin.ifBlank { null })
                    c.requestMethod = "POST"
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 6000
                    c.readTimeout = 10000
                    c.doOutput = true
                    c.setRequestProperty("Authorization", "Bearer ${pc.token}")
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(JSONObject().put("text", marker).put("from", "computer").put("device", "Teste da rede").toString().toByteArray()) }
                    assertEquals(200, c.responseCode)
                } finally { c.disconnect() }
                withTimeout(15000) { seen.await() }
            } finally {
                withContext(Dispatchers.Main) { link.stop() }
                scope.cancel()
            }
        }
        target.deleteSharedPreferences("test_network_clip_share")
        assertEquals(settings.computer, Prefs(target).load().computer)
    }
}
