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
    private data class OptionCacheKey(val agentId: String, val configId: String, val value: String)

    private val cache = ConcurrentHashMap<String, TimedResult>()
    private val optionCache = ConcurrentHashMap<OptionCacheKey, TimedResult>()
    // Single-flight gate per agentId so rapid UI clicks or dropdown changes never spawn parallel probe storms
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<AgentProbeResult>>()

    fun getCached(agentId: String): AgentProbeResult? = cache[agentId]?.result

    fun probe(agent: DiscoveredAgent, cwd: Path, forceRefresh: Boolean = false): AgentProbeResult {
        val now = System.currentTimeMillis()
        val cached = cache[agent.id]
        if (cached != null) {
            if (!forceRefresh) return cached.result
            if (now - cached.timestampMs < REFRESH_COOLDOWN_MS) return cached.result
        }

        return runSingleFlight(agent.id) {
            AcpStdioClient.spawn(agent.launchSpec, cwd).use { client ->
                val init = client.initialize()
                val session = client.newSession(cwd)
                val result = AgentProbeResult(
                    agentId = agent.id,
                    configOptions = session.configOptions,
                    legacyModels = session.legacyModels,
                    supportsMcpServers = init.supportsMcpServers,
                )
                cache[agent.id] = TimedResult(result, System.currentTimeMillis())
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
        val optKey = OptionCacheKey(agent.id, configId, value)
        optionCache[optKey]?.let { return it.result }

        return runSingleFlight(agent.id) {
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
                cache[agent.id] = TimedResult(result, ts)
                result
            }
        }
    }

    private fun runSingleFlight(agentId: String, work: () -> AgentProbeResult): AgentProbeResult {
        val newFuture = CompletableFuture<AgentProbeResult>()
        val existing = inFlight.putIfAbsent(agentId, newFuture)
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
            inFlight.remove(agentId, newFuture)
        }
    }

    companion object {
        private const val REFRESH_COOLDOWN_MS = 10_000L
    }
}
