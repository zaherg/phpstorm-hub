package dev.zaher.hub.acp

import com.intellij.openapi.components.Service
import dev.zaher.hub.domain.AgentProbeResult
import dev.zaher.hub.domain.DiscoveredAgent
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.APP)
class AcpModelProbeService {
    private data class TimedResult(val result: AgentProbeResult, val timestampMs: Long)
    private data class ProbeKey(val agentId: String, val commandLine: List<String>, val cwd: String)
    private data class OptionCacheKey(val probeKey: ProbeKey, val configId: String, val value: String)

    private val cache = ConcurrentHashMap<ProbeKey, TimedResult>()
    private val optionCache = ConcurrentHashMap<OptionCacheKey, TimedResult>()
    // Single-flight gate per (agent, commandLine, cwd) so rapid UI clicks never spawn parallel probe storms
    private val inFlight = ConcurrentHashMap<ProbeKey, CompletableFuture<AgentProbeResult>>()

    fun getCached(agent: DiscoveredAgent, cwd: Path): AgentProbeResult? =
        cache[probeKey(agent, cwd)]?.result

    fun probe(agent: DiscoveredAgent, cwd: Path, forceRefresh: Boolean = false): AgentProbeResult {
        val key = probeKey(agent, cwd)
        val now = System.currentTimeMillis()
        val cached = cache[key]
        if (cached != null) {
            if (!forceRefresh) return cached.result
            if (now - cached.timestampMs < REFRESH_COOLDOWN_MS) return cached.result
        }

        return runSingleFlight(key) {
            AcpStdioClient.spawn(agent.launchSpec, cwd).use { client ->
                val init = client.initialize()
                val session = client.newSession(cwd)
                val result = AgentProbeResult(
                    agentId = agent.id,
                    configOptions = session.configOptions,
                    legacyModels = session.legacyModels,
                    supportsMcpServers = init.supportsMcpServers,
                )
                cache[key] = TimedResult(result, System.currentTimeMillis())
                result
            }
        }
    }

    fun probeAfterOptionChange(
        agent: DiscoveredAgent,
        cwd: Path,
        configId: String,
        value: String,
    ): AgentProbeResult {
        val key = probeKey(agent, cwd)
        val optKey = OptionCacheKey(key, configId, value)
        optionCache[optKey]?.let { return it.result }

        return runSingleFlight(key) {
            optionCache[optKey]?.let { return@runSingleFlight it.result }
            AcpStdioClient.spawn(agent.launchSpec, cwd).use { client ->
                val init = client.initialize()
                val session = client.newSession(cwd)
                val updatedOptions = runCatching {
                    client.setConfigOption(session.sessionId, configId, value)
                }.getOrDefault(session.configOptions)

                val result = AgentProbeResult(
                    agentId = agent.id,
                    configOptions = updatedOptions.ifEmpty { session.configOptions },
                    legacyModels = session.legacyModels,
                    supportsMcpServers = init.supportsMcpServers,
                )
                val ts = System.currentTimeMillis()
                optionCache[optKey] = TimedResult(result, ts)
                cache[key] = TimedResult(result, ts)
                result
            }
        }
    }

    private fun probeKey(agent: DiscoveredAgent, cwd: Path): ProbeKey =
        ProbeKey(
            agentId = agent.id,
            commandLine = agent.launchSpec.commandLine(),
            cwd = cwd.toAbsolutePath().normalize().toString(),
        )

    private fun runSingleFlight(key: ProbeKey, work: () -> AgentProbeResult): AgentProbeResult {
        val newFuture = CompletableFuture<AgentProbeResult>()
        val existing = inFlight.putIfAbsent(key, newFuture)
        if (existing != null) {
            return existing.join()
        }
        try {
            val res = work()
            newFuture.complete(res)
            return res
        } catch (e: Throwable) {
            newFuture.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key, newFuture)
        }
    }

    companion object {
        private const val REFRESH_COOLDOWN_MS = 10_000L
    }
}
