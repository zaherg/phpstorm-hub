package dev.zaher.hub.acp

import com.intellij.openapi.components.Service
import dev.zaher.hub.domain.AgentProbeResult
import dev.zaher.hub.domain.DiscoveredAgent
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.APP)
class AcpModelProbeService internal constructor(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxCacheEntries: Int = MAX_CACHE_ENTRIES,
    private val maxOptionCacheEntries: Int = MAX_OPTION_CACHE_ENTRIES,
) {
    @Suppress("unused")
    constructor() : this(System::currentTimeMillis, MAX_CACHE_ENTRIES, MAX_OPTION_CACHE_ENTRIES)

    private data class TimedResult(val result: AgentProbeResult, val timestampMs: Long)
    private data class ProbeKey(val agentId: String, val commandLine: List<String>, val cwd: String)
    private data class OptionCacheKey(val probeKey: ProbeKey, val configId: String, val value: String)
    private sealed interface FlightKey {
        data class Base(val probeKey: ProbeKey) : FlightKey
        data class Option(val optionKey: OptionCacheKey) : FlightKey
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<ProbeKey, TimedResult>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ProbeKey, TimedResult>?): Boolean =
            size > maxCacheEntries
    }
    private val optionCache = object : LinkedHashMap<OptionCacheKey, TimedResult>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<OptionCacheKey, TimedResult>?): Boolean =
            size > maxOptionCacheEntries
    }

    // Separate single-flight keys for base probes vs option-change probes so distinct option changes never collide.
    private val inFlight = ConcurrentHashMap<FlightKey, CompletableFuture<AgentProbeResult>>()

    fun getCached(agent: DiscoveredAgent, cwd: Path): AgentProbeResult? =
        readFreshBaseCache(probeKey(agent, cwd), clockMs())?.result

    fun probe(agent: DiscoveredAgent, cwd: Path, forceRefresh: Boolean = false): AgentProbeResult {
        val key = probeKey(agent, cwd)
        val now = clockMs()
        val cached = readFreshBaseCache(key, now)
        if (cached != null) {
            if (!forceRefresh) return cached.result
            if (now - cached.timestampMs < REFRESH_COOLDOWN_MS) return cached.result
        }

        return runSingleFlight(FlightKey.Base(key)) {
            AcpStdioClient.spawn(agent.launchSpec, cwd).use { client ->
                val init = client.initialize()
                val session = client.newSession(cwd)
                val result = AgentProbeResult(
                    agentId = agent.id,
                    configOptions = session.configOptions,
                    legacyModels = session.legacyModels,
                    supportsMcpServers = init.supportsMcpServers,
                )
                writeBaseCache(key, TimedResult(result, clockMs()))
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
        readFreshOptionCache(optKey, clockMs())?.let { return it.result }

        return runSingleFlight(FlightKey.Option(optKey)) {
            readFreshOptionCache(optKey, clockMs())?.let { return@runSingleFlight it.result }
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
                writeOptionCache(optKey, TimedResult(result, clockMs()))
                result
            }
        }
    }

    internal fun baseCacheSize(): Int = synchronized(cacheLock) { cache.size }
    internal fun optionCacheSize(): Int = synchronized(cacheLock) { optionCache.size }

    private fun readFreshBaseCache(key: ProbeKey, nowMs: Long): TimedResult? = synchronized(cacheLock) {
        val entry = cache[key] ?: return@synchronized null
        if (nowMs - entry.timestampMs >= CACHE_TTL_MS) {
            cache.remove(key)
            return@synchronized null
        }
        entry
    }

    private fun writeBaseCache(key: ProbeKey, entry: TimedResult) = synchronized(cacheLock) {
        cache[key] = entry
    }

    private fun readFreshOptionCache(key: OptionCacheKey, nowMs: Long): TimedResult? = synchronized(cacheLock) {
        val entry = optionCache[key] ?: return@synchronized null
        if (nowMs - entry.timestampMs >= CACHE_TTL_MS) {
            optionCache.remove(key)
            return@synchronized null
        }
        entry
    }

    private fun writeOptionCache(key: OptionCacheKey, entry: TimedResult) = synchronized(cacheLock) {
        optionCache[key] = entry
    }

    private fun probeKey(agent: DiscoveredAgent, cwd: Path): ProbeKey =
        ProbeKey(
            agentId = agent.id,
            commandLine = agent.launchSpec.commandLine(),
            cwd = cwd.toAbsolutePath().normalize().toString(),
        )

    private fun runSingleFlight(key: FlightKey, work: () -> AgentProbeResult): AgentProbeResult {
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
        internal const val REFRESH_COOLDOWN_MS = 10_000L
        internal const val CACHE_TTL_MS = 30 * 60 * 1_000L
        internal const val MAX_CACHE_ENTRIES = 64
        internal const val MAX_OPTION_CACHE_ENTRIES = 256
    }
}
