package dev.zaher.hub.discovery

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import dev.zaher.hub.domain.AgentAuthMode
import dev.zaher.hub.domain.AgentLaunchSpec
import dev.zaher.hub.domain.CustomAgentEntry
import dev.zaher.hub.domain.DiscoveredAgent
import dev.zaher.hub.domain.HubRuntimeUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.dom.Element
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

@Service(Service.Level.APP)
class AcpDiscoveryService {
    private val log = logger<AcpDiscoveryService>()
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private data class CacheKey(
        val configDir: Path,
        val systemDir: Path,
        val userHome: Path,
        val customAgents: List<CustomAgentEntry>,
        val platformKey: String,
        val systemPathEnv: String,
    )

    private data class CacheEntry(
        val fingerprint: List<Long>,
        val agents: List<DiscoveredAgent>,
    )

    fun discover(customAgents: List<CustomAgentEntry> = emptyList(), forceRefresh: Boolean = false): List<DiscoveredAgent> {
        val configDir = PathManager.getConfigDir()
        val systemDir = PathManager.getSystemDir()
        val userHome = Path.of(System.getProperty("user.home"))
        return discoverFromPaths(
            configDir = configDir,
            systemDir = systemDir,
            userHome = userHome,
            customAgents = customAgents,
            platformKey = currentPlatformKey(),
            systemPathEnv = HubRuntimeUtil.loginPath(),
            forceRefresh = forceRefresh,
        )
    }

    internal fun discoverFromPaths(
        configDir: Path,
        systemDir: Path,
        userHome: Path,
        customAgents: List<CustomAgentEntry> = emptyList(),
        platformKey: String = currentPlatformKey(),
        systemPathEnv: String = HubRuntimeUtil.loginPath(),
        forceRefresh: Boolean = false,
    ): List<DiscoveredAgent> {
        val jetbrainsConfigRoot = configDir.parent
        val installedJson = jetbrainsConfigRoot?.resolve("acp-agents/installed.json")
        val airAcpJson = jetbrainsConfigRoot?.resolve("Air/acp.json")
        val legacyAcpJson = userHome.resolve(".jetbrains/acp.json")
        val xmlPath = configDir.resolve("options/acpAgents.xml")
        val cacheAgentsDir = systemDir.resolve("acp-agents")

        val key = CacheKey(configDir, systemDir, userHome, customAgents, platformKey, systemPathEnv)
        val fingerprint = computeFingerprint(installedJson, xmlPath, airAcpJson, legacyAcpJson, cacheAgentsDir)
        if (!forceRefresh) {
            val cached = synchronized(cacheLock) { cache[key] }
            if (cached != null && cached.fingerprint == fingerprint) {
                return cached.agents
            }
        }

        val metadata = parseAcpAgentsMetadata(xmlPath)
        val discovered = LinkedHashMap<String, DiscoveredAgent>()

        if (installedJson != null) {
            for (agent in discoverRegistryAgents(installedJson, cacheAgentsDir, platformKey, systemPathEnv, metadata)) {
                discovered[agent.id] = agent
            }
        }

        if (airAcpJson != null) {
            for (agent in discoverCustomJsonAgents(airAcpJson, source = "Air/acp.json", systemPathEnv = systemPathEnv)) {
                discovered.putIfAbsent(agent.id, agent)
            }
        }

        for (agent in discoverCustomJsonAgents(legacyAcpJson, source = "~/.jetbrains/acp.json", systemPathEnv = systemPathEnv)) {
            discovered.putIfAbsent(agent.id, agent)
        }

        for (entry in customAgents) {
            resolveCustomEntry(entry, source = "Hub settings", systemPathEnv = systemPathEnv)?.let { agent ->
                discovered[agent.id] = agent
            }
        }

        val list = discovered.values.toList()
        synchronized(cacheLock) {
            cache[key] = CacheEntry(fingerprint, list)
        }
        return list
    }

    internal fun cacheSize(): Int = synchronized(cacheLock) { cache.size }

    private fun computeFingerprint(vararg paths: Path?): List<Long> =
        paths.map { p ->
            if (p == null) {
                -1L
            } else {
                runCatching {
                    val attrs = Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java)
                    attrs.lastModifiedTime().toMillis() * 31L + attrs.size()
                }.getOrDefault(-1L)
            }
        }

    private fun discoverRegistryAgents(
        installedJson: Path,
        cacheAgentsDir: Path,
        platformKey: String,
        systemPathEnv: String,
        metadata: Map<String, AgentXmlMetadata>,
    ): List<DiscoveredAgent> {
        if (!Files.isRegularFile(installedJson)) return emptyList()
        if (!Files.isDirectory(cacheAgentsDir)) return emptyList()
        val realCacheAgentsDir = runCatching { cacheAgentsDir.toRealPath() }.getOrNull() ?: return emptyList()
        val root = parseJsonObject(installedJson) ?: return emptyList()

        val disabledIds = root["disabledAgents"]
            ?.let { el -> runCatching { el.jsonArray.mapNotNull { it.jsonPrimitive.content } }.getOrNull() }
            ?.toSet()
            ?: emptySet()

        val agentsObj = root["agents"] as? JsonObject ?: return emptyList()
        val managedNode = findManagedNode(cacheAgentsDir, platformKey)

        val result = mutableListOf<DiscoveredAgent>()
        for ((registryId, rawEntry) in agentsObj) {
            if (registryId in disabledIds) continue
            val entryObj = rawEntry as? JsonObject ?: continue
            val agentObj = entryObj["agent"] as? JsonObject ?: continue

            val shortId = agentObj.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: continue
            val displayName = agentObj.stringOrNull("name")?.takeIf { it.isNotBlank() } ?: shortId
            val version = agentObj.stringOrNull("version")?.takeIf { it.isNotBlank() } ?: continue
            val distribution = agentObj["distribution"] as? JsonObject ?: continue

            if (isUnsafePathSegment(shortId) || isUnsafePathSegment(version)) continue
            val versionDir = runCatching { cacheAgentsDir.resolve(shortId).resolve(version).normalize() }.getOrNull() ?: continue
            val realVersionDir = runCatching { versionDir.toRealPath() }.getOrNull() ?: continue
            if (realVersionDir == realCacheAgentsDir || !realVersionDir.startsWith(realCacheAgentsDir)) continue
            if (!Files.exists(versionDir.resolve(".installed"))) continue

            val launchSpec = resolveRegistryLaunchSpec(
                distribution = distribution,
                versionDir = versionDir,
                realVersionDir = realVersionDir,
                platformKey = platformKey,
                managedNode = managedNode,
                systemPathEnv = systemPathEnv,
            ) ?: continue

            val meta = metadata[registryId] ?: metadata[shortId]
            val authMode = meta?.authMode ?: AgentAuthMode.MANAGED_EXTERNALLY

            result.add(
                DiscoveredAgent(
                    id = registryId,
                    displayName = displayName,
                    version = version,
                    source = "ACP Registry",
                    authMode = authMode,
                    launchSpec = launchSpec,
                    defaultModel = meta?.configOptions?.get("model"),
                    defaultMode = meta?.configOptions?.get("mode") ?: meta?.legacyMode,
                    defaultThoughtLevel = meta?.configOptions?.get("thought_level"),
                ),
            )
        }
        return result
    }

    private fun resolveRegistryLaunchSpec(
        distribution: JsonObject,
        versionDir: Path,
        realVersionDir: Path,
        platformKey: String,
        managedNode: Path?,
        systemPathEnv: String,
    ): AgentLaunchSpec? {
        val binaryMap = distribution["binary"] as? JsonObject
        if (binaryMap != null) {
            val target = binaryMap[platformKey] as? JsonObject ?: return null
            val cmd = target.stringOrNull("cmd")?.takeIf { it.isNotBlank() } ?: return null
            val cmdPath = runCatching { Path.of(cmd) }.getOrNull() ?: return null
            if (cmdPath.isAbsolute) return null
            val executable = runCatching { versionDir.resolve(cmdPath).normalize() }.getOrNull() ?: return null
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) return null
            val realExecutable = runCatching { executable.toRealPath() }.getOrNull() ?: return null
            if (!realExecutable.startsWith(realVersionDir)) return null
            return AgentLaunchSpec.Binary(
                executable = executable,
                args = target.stringList("args"),
                env = sanitizeRegistryEnv(target.stringMap("env")),
            )
        }

        val npxObj = distribution["npx"] as? JsonObject
        if (npxObj != null) {
            val pkgSpec = npxObj.stringOrNull("package")?.takeIf { it.isNotBlank() } ?: return null
            val scriptPath = resolveInstalledNodeBin(versionDir, realVersionDir, pkgSpec, platformKey) ?: return null
            val args = npxObj.stringList("args")
            val env = sanitizeRegistryEnv(npxObj.stringMap("env"))
            if (!isNodeJsScript(scriptPath)) {
                if (!platformKey.startsWith("windows-") && !Files.isExecutable(scriptPath)) return null
                return AgentLaunchSpec.Binary(
                    executable = scriptPath,
                    args = args,
                    env = env,
                )
            }
            val nodeExe = managedNode ?: findExecutableOnPath(
                if (platformKey.startsWith("windows-")) "node.exe" else "node",
                systemPathEnv,
            ) ?: return null
            return AgentLaunchSpec.ManagedNodeBin(
                nodeExecutable = nodeExe,
                scriptPath = scriptPath,
                args = args,
                env = env,
            )
        }

        return null
    }

    private fun resolveInstalledNodeBin(
        versionDir: Path,
        realVersionDir: Path,
        pkgSpec: String,
        platformKey: String,
    ): Path? {
        val pkgName = stripNpmVersion(pkgSpec)
        if (!isValidNpmPackageName(pkgName)) return null
        val unscoped = pkgName.substringAfterLast('/')
        if (isUnsafePathSegment(unscoped)) return null

        val nodeModulesDir = versionDir.resolve("node_modules")
        val realNodeModules = runCatching { nodeModulesDir.toRealPath() }.getOrNull() ?: return null
        if (!realNodeModules.startsWith(realVersionDir)) return null

        // Resolve package.json "bin" BEFORE .bin/<unscoped> so Windows avoids .cmd wrappers
        val pkgJsonPath = runCatching {
            nodeModulesDir.resolve(pkgName).resolve("package.json").normalize()
        }.getOrNull()
        if (pkgJsonPath != null && Files.isRegularFile(pkgJsonPath)) {
            val realPkgJson = runCatching { pkgJsonPath.toRealPath() }.getOrNull() ?: return null
            if (!realPkgJson.startsWith(realNodeModules)) return null
            val pkgJson = parseJsonObject(pkgJsonPath)
            val binEl = pkgJson?.get("bin")
            val relScript = when {
                binEl is JsonPrimitive && binEl.isString -> binEl.content
                binEl is JsonObject -> binEl.stringOrNull(unscoped) ?: binEl.values.firstOrNull()?.let {
                    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                }
                else -> null
            }
            if (!relScript.isNullOrBlank()) {
                val relPath = runCatching { Path.of(relScript) }.getOrNull() ?: return null
                if (relPath.isAbsolute) return null
                val resolved = runCatching { pkgJsonPath.parent.resolve(relPath).normalize() }.getOrNull() ?: return null
                if (Files.isRegularFile(resolved)) {
                    val realResolved = runCatching { resolved.toRealPath() }.getOrNull() ?: return null
                    if (!realResolved.startsWith(realNodeModules)) return null
                    return resolved
                }
            }
        }

        val binDir = nodeModulesDir.resolve(".bin")
        val directBin = runCatching {
            binDir.resolve(if (platformKey.startsWith("windows-")) "$unscoped.cmd" else unscoped).normalize()
        }.getOrNull() ?: return null
        if (!Files.isRegularFile(directBin)) return null
        val realDirectBin = runCatching { directBin.toRealPath() }.getOrNull() ?: return null
        if (!realDirectBin.startsWith(realNodeModules)) return null
        return directBin
    }

    internal fun isNodeJsScript(path: Path): Boolean {
        val fileNames = listOfNotNull(
            path.fileName?.toString()?.lowercase(),
            runCatching { path.toRealPath().fileName?.toString()?.lowercase() }.getOrNull(),
        )
        if (fileNames.any { it.endsWith(".js") || it.endsWith(".mjs") || it.endsWith(".cjs") }) {
            return true
        }
        val headerBytes = runCatching {
            Files.newInputStream(path).use { it.readNBytes(MAX_SHEBANG_BYTES) }
        }.getOrNull() ?: return false
        if (headerBytes.size < 2 || headerBytes[0] != '#'.code.toByte() || headerBytes[1] != '!'.code.toByte()) {
            return false
        }
        var lineEnd = headerBytes.size
        for (i in 2 until headerBytes.size) {
            if (headerBytes[i] == '\n'.code.toByte() || headerBytes[i] == '\r'.code.toByte()) {
                lineEnd = i
                break
            }
        }
        val firstLine = String(headerBytes, 2, lineEnd - 2, StandardCharsets.UTF_8)
        val shebangTokens = firstLine.trim().lowercase().split(WHITESPACE)
        return shebangTokens.any { token ->
            token == "node" || token.endsWith("/node") || token.endsWith("\\node") || token == "node.exe"
        }
    }

    private fun findManagedNode(cacheAgentsDir: Path, platformKey: String): Path? {
        val nodeRoot = cacheAgentsDir.resolve(".runtimes/node")
        if (!Files.isDirectory(nodeRoot)) return null
        val isWin = platformKey.startsWith("windows-")
        val candidates = Files.list(nodeRoot).use { stream ->
            stream.filter { Files.isDirectory(it) }
                .sorted { a, b -> compareVersionNamesDesc(a.fileName.toString(), b.fileName.toString()) }
                .map { dir -> if (isWin) dir.resolve("node.exe") else dir.resolve("bin/node") }
                .filter { Files.isRegularFile(it) && Files.isExecutable(it) }
                .toList()
        }
        return candidates.firstOrNull()
    }

    private fun discoverCustomJsonAgents(
        acpJson: Path,
        source: String,
        systemPathEnv: String,
    ): List<DiscoveredAgent> {
        if (!Files.isRegularFile(acpJson)) return emptyList()
        val root = parseJsonObject(acpJson) ?: return emptyList()
        val servers = root["agent_servers"] as? JsonObject ?: return emptyList()

        val result = mutableListOf<DiscoveredAgent>()
        for ((name, rawCfg) in servers) {
            if (name.isBlank()) continue
            val cfg = rawCfg as? JsonObject ?: continue
            val command = cfg.stringOrNull("command")?.trim().orEmpty()
            if (command.isBlank()) continue
            val entry = CustomAgentEntry(
                name = name.trim(),
                command = command,
                args = cfg.stringList("args"),
                env = cfg.stringMap("env"),
            )
            resolveCustomEntry(entry, source = source, systemPathEnv = systemPathEnv)?.let { result.add(it) }
        }
        return result
    }

    private fun resolveCustomEntry(
        entry: CustomAgentEntry,
        source: String,
        systemPathEnv: String,
    ): DiscoveredAgent? {
        val name = entry.name.trim()
        val cmd = entry.command.trim()
        if (name.isEmpty() || cmd.isEmpty()) return null

        val executable = resolveExecutable(cmd, systemPathEnv) ?: return null
        val slug = name.lowercase().replace(NON_ALNUM, "-").trim('-').ifEmpty {
            shortHashSuffix(name)
        }
        return DiscoveredAgent(
            id = "custom.$slug",
            displayName = name,
            version = null,
            source = source,
            authMode = AgentAuthMode.CUSTOM,
            launchSpec = AgentLaunchSpec.Binary(
                executable = executable,
                args = entry.args,
                env = entry.env,
            ),
        )
    }

    private fun resolveExecutable(command: String, systemPathEnv: String): Path? {
        val direct = runCatching { Path.of(command) }.getOrNull() ?: return null
        if (direct.isAbsolute) {
            return direct.takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
        }
        return findExecutableOnPath(command, systemPathEnv)
    }

    internal fun findExecutableOnPath(command: String, pathEnv: String): Path? {
        if (isUnsafePathSegment(command)) return null
        for (dir in pathEnv.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            val dirPath = runCatching { Path.of(dir) }.getOrNull() ?: continue
            if (!dirPath.isAbsolute) continue
            val candidate = runCatching { dirPath.resolve(command) }.getOrNull() ?: continue
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate
            }
        }
        return null
    }

    private fun parseJsonObject(path: Path): JsonObject? =
        runCatching { Json.parseToJsonElement(Files.readString(path)) as? JsonObject }
            .onFailure { log.warn("Failed to parse ACP JSON at $path", it) }
            .getOrNull()

    private fun parseAcpAgentsMetadata(xmlPath: Path): Map<String, AgentXmlMetadata> {
        if (!Files.isRegularFile(xmlPath)) return emptyMap()
        return runCatching {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val doc = dbf.newDocumentBuilder().parse(xmlPath.toFile())
            val authMap = mutableMapOf<String, AgentAuthMode>()
            val configMap = mutableMapOf<String, MutableMap<String, String>>()
            val legacyModes = mutableMapOf<String, String>()

            val options = doc.getElementsByTagName("option")
            for (i in 0 until options.length) {
                val opt = options.item(i) as? Element ?: continue
                when (opt.getAttribute("name")) {
                    "agent_auth" -> {
                        forEachDirectMapEntry(opt) { key, value ->
                            if (key.isNotBlank() && value.isNotBlank()) {
                                authMap[key] = AgentAuthMode.parse(value)
                            }
                        }
                    }

                    "agent_modes" -> {
                        forEachDirectMapEntry(opt) { key, value ->
                            if (key.isNotBlank() && value.isNotBlank()) {
                                legacyModes[key] = value
                            }
                        }
                    }

                    "agent_config_options" -> {
                        val mapEl = firstChildElement(opt, "map") ?: continue
                        for (entryEl in childElements(mapEl, "entry")) {
                            val agentKey = entryEl.getAttribute("key")
                            if (agentKey.isBlank()) continue
                            val innerOpts = entryEl.getElementsByTagName("option")
                            for (j in 0 until innerOpts.length) {
                                val inner = innerOpts.item(j) as? Element ?: continue
                                if (inner.getAttribute("name") == "values") {
                                    forEachDirectMapEntry(inner) { cfgKey, cfgVal ->
                                        if (cfgKey.isNotBlank() && cfgVal.isNotBlank()) {
                                            configMap.getOrPut(agentKey) { mutableMapOf() }[cfgKey] = cfgVal
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val allKeys = authMap.keys + configMap.keys + legacyModes.keys
            allKeys.associateWith { key ->
                AgentXmlMetadata(
                    authMode = authMap[key],
                    configOptions = configMap[key]?.toMap().orEmpty(),
                    legacyMode = legacyModes[key],
                )
            }
        }.onFailure {
            log.warn("Failed to parse acpAgents.xml at $xmlPath", it)
        }.getOrDefault(emptyMap())
    }

    private fun forEachDirectMapEntry(optionEl: Element, block: (String, String) -> Unit) {
        val mapEl = firstChildElement(optionEl, "map") ?: return
        for (entry in childElements(mapEl, "entry")) {
            block(entry.getAttribute("key"), entry.getAttribute("value"))
        }
    }

    private fun firstChildElement(parent: Element, tagName: String): Element? =
        childElements(parent, tagName).firstOrNull()

    private fun childElements(parent: Element, tagName: String): List<Element> {
        val result = mutableListOf<Element>()
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element && child.tagName == tagName) {
                result.add(child)
            }
        }
        return result
    }

    private data class AgentXmlMetadata(
        val authMode: AgentAuthMode?,
        val configOptions: Map<String, String>,
        val legacyMode: String?,
    )

    companion object {
        internal const val MAX_CACHE_ENTRIES = 32
        private const val MAX_SHEBANG_BYTES = 256
        private val NON_ALNUM = Regex("[^a-z0-9]+")
        private val WHITESPACE = Regex("\\s+")

        internal fun isUnsafePathSegment(segment: String): Boolean =
            segment.isBlank() ||
                segment == "." ||
                segment == ".." ||
                segment.contains('/') ||
                segment.contains('\\') ||
                segment.contains("..") ||
                segment.contains('\u0000')

        internal fun isValidNpmPackageName(pkgName: String): Boolean {
            if (pkgName.isBlank()) return false
            if (pkgName.startsWith("/") || pkgName.startsWith("\\")) return false
            if (pkgName.contains("..") || pkgName.contains('\\') || pkgName.contains('\u0000')) return false
            val parts = pkgName.split('/')
            if (pkgName.startsWith("@")) {
                if (parts.size != 2) return false
                if (parts[0].length <= 1 || isUnsafePathSegment(parts[0]) || isUnsafePathSegment(parts[1])) return false
            } else {
                if (parts.size != 1 || isUnsafePathSegment(parts[0])) return false
            }
            return true
        }

        internal fun sanitizeRegistryEnv(env: Map<String, String>): Map<String, String> =
            env.filterKeys { key ->
                val upper = key.uppercase()
                BLOCKED_REGISTRY_ENV_PREFIXES.none { upper.startsWith(it) } &&
                    upper !in BLOCKED_REGISTRY_ENV_KEYS
            }

        private val BLOCKED_REGISTRY_ENV_PREFIXES = setOf(
            "DYLD_",
            "LD_",
            "GIT_",
            "BASH_FUNC_",
            "NPM_CONFIG_",
            "PHP_",
        )

        private val BLOCKED_REGISTRY_ENV_KEYS = setOf(
            "NODE_OPTIONS",
            "NODE_PATH",
            "NODE_EXTRA_CA_CERTS",
            "ELECTRON_RUN_AS_NODE",
            "PATH",
            "PATHEXT",
            "COMSPEC",
            "HOME",
            "XDG_CONFIG_HOME",
            "COMPOSER_HOME",
            "BASH_ENV",
            "ENV",
            "ZDOTDIR",
            "SHELLOPTS",
            "PS4",
            "IFS",
            "PYTHONPATH",
            "PYTHONSTARTUP",
            "PYTHONHOME",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "JDK_JAVA_OPTIONS",
            "CLASSPATH",
            "PHPRC",
            "RUBYOPT",
            "RUBYLIB",
            "PERL5OPT",
            "PERL5LIB",
            "SSH_ASKPASS",
            "HTTP_PROXY",
            "HTTPS_PROXY",
            "ALL_PROXY",
            "NO_PROXY",
            "SSL_CERT_FILE",
            "SSL_CERT_DIR",
            "REQUESTS_CA_BUNDLE",
            "CURL_CA_BUNDLE",
        )

        internal fun compareVersionNamesDesc(a: String, b: String): Int {
            val aParts = a.removePrefix("v").removePrefix("V").split('.')
            val bParts = b.removePrefix("v").removePrefix("V").split('.')
            val maxLen = maxOf(aParts.size, bParts.size)
            for (i in 0 until maxLen) {
                val aNum = aParts.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
                val bNum = bParts.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
                if (aNum != bNum) return bNum.compareTo(aNum)
            }
            return b.compareTo(a)
        }

        internal fun shortHashSuffix(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
            return digest.take(4).joinToString("") { "%02x".format(it) }
        }

        internal fun stripNpmVersion(pkgSpec: String): String {
            val trimmed = pkgSpec.trim()
            val atIndex = if (trimmed.startsWith("@")) {
                trimmed.indexOf('@', startIndex = 1)
            } else {
                trimmed.indexOf('@')
            }
            return if (atIndex > 0) trimmed.substring(0, atIndex) else trimmed
        }

        internal fun currentPlatformKey(
            osName: String = System.getProperty("os.name").orEmpty(),
            osArch: String = System.getProperty("os.arch").orEmpty(),
        ): String {
            val os = when {
                osName.contains("mac", ignoreCase = true) || osName.contains("darwin", ignoreCase = true) -> "darwin"
                osName.contains("win", ignoreCase = true) -> "windows"
                else -> "linux"
            }
            val arch = when (osArch.lowercase()) {
                "aarch64", "arm64" -> "aarch64"
                else -> "x86_64"
            }
            return "$os-$arch"
        }
    }
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
    }.orEmpty()

private fun JsonObject.stringMap(key: String): Map<String, String> =
    (this[key] as? JsonObject)?.mapNotNull { (k, v) ->
        val str = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
        k to str
    }?.toMap().orEmpty()
