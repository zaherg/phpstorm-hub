package dev.zaher.hub.acp

import dev.zaher.hub.domain.AgentAuthMode
import dev.zaher.hub.domain.AgentLaunchSpec
import dev.zaher.hub.domain.DiscoveredAgent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class AcpModelProbeServiceTest {

    @Test
    fun `concurrent probeAfterOptionChange for distinct values do not collide or poison base cache`(@TempDir tmp: Path) {
        val script = writeDynamicOptionMock(tmp.resolve("dynamic-probe.sh"), delaySeconds = "0.15")
        val agent = fakeAgent("acp.registry.dyn", script)
        val probeService = AcpModelProbeService()

        // Base probe caches default m0.
        val base = probeService.probe(agent, tmp)
        assertEquals("m0", base.modelOption()?.currentValue)
        assertEquals(listOf("default-thought"), base.thoughtLevelOption()?.choices?.map { it.value })

        // Launch overlapping option-change probes for m1 and m2 concurrently.
        val f1 = CompletableFuture.supplyAsync {
            probeService.probeAfterOptionChange(agent, tmp, "model", "m1")
        }
        val f2 = CompletableFuture.supplyAsync {
            probeService.probeAfterOptionChange(agent, tmp, "model", "m2")
        }

        val res1 = f1.get(10, TimeUnit.SECONDS)
        val res2 = f2.get(10, TimeUnit.SECONDS)

        assertEquals("m1", res1.modelOption()?.currentValue)
        assertEquals(listOf("thought-for-m1"), res1.thoughtLevelOption()?.choices?.map { it.value })

        assertEquals("m2", res2.modelOption()?.currentValue)
        assertEquals(listOf("thought-for-m2"), res2.thoughtLevelOption()?.choices?.map { it.value })

        // Base cache must remain m0 and not be overwritten by option-change probes.
        val stillBase = probeService.getCached(agent, tmp)
        assertEquals("m0", stillBase?.modelOption()?.currentValue)
    }

    @Test
    fun `expires cached probes after TTL and bounds cache sizes with LRU eviction`(@TempDir tmp: Path) {
        val countFile = tmp.resolve("spawn-count.txt")
        val script = writeDynamicOptionMock(tmp.resolve("ttl-probe.sh"), delaySeconds = "0", countFile = countFile)
        val clock = AtomicLong(10_000L)
        val probeService = AcpModelProbeService(
            clockMs = { clock.get() },
            maxCacheEntries = 2,
            maxOptionCacheEntries = 2,
        )

        val agent = fakeAgent("acp.registry.ttl", script)
        val cwd1 = tmp.resolve("proj1").also { Files.createDirectories(it) }
        val cwd2 = tmp.resolve("proj2").also { Files.createDirectories(it) }
        val cwd3 = tmp.resolve("proj3").also { Files.createDirectories(it) }

        probeService.probe(agent, cwd1)
        assertEquals(1, Files.readString(countFile).trim().toInt())

        // Still fresh before TTL.
        clock.addAndGet(AcpModelProbeService.CACHE_TTL_MS - 1_000L)
        assertTrue(probeService.getCached(agent, cwd1) != null)
        probeService.probe(agent, cwd1)
        assertEquals(1, Files.readString(countFile).trim().toInt())

        // Expired after TTL triggers re-probe.
        clock.addAndGet(2_000L)
        assertNull(probeService.getCached(agent, cwd1))
        probeService.probe(agent, cwd1)
        assertEquals(2, Files.readString(countFile).trim().toInt())

        // Base cache stays bounded to maxCacheEntries (2).
        probeService.probe(agent, cwd2)
        probeService.probe(agent, cwd3)
        assertEquals(2, probeService.baseCacheSize())
        assertNull(probeService.getCached(agent, cwd1))

        // Option cache stays bounded to maxOptionCacheEntries (2).
        probeService.probeAfterOptionChange(agent, cwd2, "model", "m1")
        probeService.probeAfterOptionChange(agent, cwd2, "model", "m2")
        probeService.probeAfterOptionChange(agent, cwd2, "model", "m3")
        assertEquals(2, probeService.optionCacheSize())
    }

    private fun fakeAgent(id: String, script: Path): DiscoveredAgent =
        DiscoveredAgent(
            id = id,
            displayName = id,
            version = "1.0.0",
            source = "Test",
            authMode = AgentAuthMode.MANAGED_EXTERNALLY,
            launchSpec = AgentLaunchSpec.Binary(script),
        )

    private fun writeDynamicOptionMock(path: Path, delaySeconds: String, countFile: Path? = null): Path {
        val countSnippet = if (countFile != null) {
            """
            c=0
            if [ -f "$countFile" ]; then c=${'$'}(cat "$countFile"); fi
            c=${'$'}((c + 1))
            printf '%s' "${'$'}c" > "$countFile"
            """.trimIndent()
        } else {
            ""
        }
        val sleepSnippet = if (delaySeconds != "0") "sleep $delaySeconds" else ""
        Files.writeString(
            path,
            """
            #!/bin/sh
            $countSnippet
            while IFS= read -r line; do
              id=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{}}}\n' "${'$'}id"
                  ;;
                *'"method":"session/new"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"probe-1","configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"m0","options":[{"value":"m0","name":"M0"},{"value":"m1","name":"M1"},{"value":"m2","name":"M2"},{"value":"m3","name":"M3"}]},{"id":"thought_level","name":"Thought","category":"thought_level","currentValue":"default-thought","options":[{"value":"default-thought","name":"Default"}]}]}}\n' "${'$'}id"
                  ;;
                *'"method":"session/set_config_option"'*)
                  val=${'$'}(printf '%s' "${'$'}line" | sed -n 's/.*"value":"\([^"]*\)".*/\1/p')
                  $sleepSnippet
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"%s","options":[{"value":"m0","name":"M0"},{"value":"m1","name":"M1"},{"value":"m2","name":"M2"},{"value":"m3","name":"M3"}]},{"id":"thought_level","name":"Thought","category":"thought_level","currentValue":"thought-for-%s","options":[{"value":"thought-for-%s","name":"Thought %s"}]}]}}\n' "${'$'}id" "${'$'}val" "${'$'}val" "${'$'}val" "${'$'}val"
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }
}
