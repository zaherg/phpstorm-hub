package dev.zaher.hub.discovery

import dev.zaher.hub.domain.AgentAuthMode
import dev.zaher.hub.domain.AgentLaunchSpec
import dev.zaher.hub.domain.CustomAgentEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class AcpDiscoveryServiceTest {
    private val service = AcpDiscoveryService()

    @Test
    fun `lists only verified installed registry agents and ignores uninstalled xml entries`(@TempDir tmp: Path) {
        val jbConfig = tmp.resolve("ApplicationSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir.resolve("options"))
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(jbConfig.resolve("Air"))
        Files.createDirectories(homeDir)

        // Installed binary agent: antigravity-acp 1.5.2 (and stale 1.5.0 must not be picked)
        val agyDir = systemDir.resolve("acp-agents/antigravity-acp/1.5.2")
        Files.createDirectories(agyDir)
        Files.writeString(agyDir.resolve(".installed"), "")
        val agyBin = makeExecutable(agyDir.resolve("agy_acp_server.par"))

        // Installed npx agent: pi-acp 0.0.35 + managed node runtime
        val piDir = systemDir.resolve("acp-agents/pi-acp/0.0.35")
        Files.createDirectories(piDir.resolve("node_modules/.bin"))
        Files.writeString(piDir.resolve(".installed"), "")
        val piBin = makeNodeScript(piDir.resolve("node_modules/.bin/pi-acp"))
        val managedNode = makeExecutable(systemDir.resolve("acp-agents/.runtimes/node/24.22.1/bin/node"))

        // Half-installed agent missing .installed marker must be skipped
        val brokenDir = systemDir.resolve("acp-agents/broken-acp/1.0.0")
        Files.createDirectories(brokenDir)
        makeExecutable(brokenDir.resolve("broken"))

        Files.writeString(
            jbConfig.resolve("acp-agents/installed.json"),
            """
            {
              "agents": {
                "acp.registry.antigravity-acp": {
                  "agent": {
                    "id": "antigravity-acp",
                    "name": "Google Antigravity",
                    "version": "1.5.2",
                    "distribution": {
                      "binary": {
                        "darwin-aarch64": { "cmd": "./agy_acp_server.par", "args": [], "env": {} }
                      },
                      "npx": null
                    }
                  }
                },
                "acp.registry.pi-acp": {
                  "agent": {
                    "id": "pi-acp",
                    "name": "pi ACP",
                    "version": "0.0.35",
                    "distribution": {
                      "binary": null,
                      "npx": { "package": "pi-acp@0.0.35", "args": [], "env": {} }
                    }
                  }
                },
                "acp.registry.broken-acp": {
                  "agent": {
                    "id": "broken-acp",
                    "name": "Broken",
                    "version": "1.0.0",
                    "distribution": {
                      "binary": {
                        "darwin-aarch64": { "cmd": "./broken", "args": [], "env": {} }
                      }
                    }
                  }
                },
                "acp.registry.disabled-acp": {
                  "agent": {
                    "id": "disabled-acp",
                    "name": "Disabled",
                    "version": "1.0.0",
                    "distribution": {
                      "binary": {
                        "darwin-aarch64": { "cmd": "./agy_acp_server.par", "args": [], "env": {} }
                      }
                    }
                  }
                }
              },
              "disabledAgents": [
                "acp.registry.codex-acp",
                "acp.registry.claude-acp",
                "acp.registry.disabled-acp"
              ]
            }
            """.trimIndent(),
        )

        // Blank Air/acp.json template must produce zero agents
        Files.writeString(
            jbConfig.resolve("Air/acp.json"),
            """{ "agent_servers": { "": { "command": "", "args": [], "env": {} } } }""",
        )

        // acpAgents.xml includes uninstalled codex-acp and claude-acp plus real defaults
        Files.writeString(
            configDir.resolve("options/acpAgents.xml"),
            """
            <application>
              <component name="AcpAgentSettings">
                <option name="agent_auth">
                  <map>
                    <entry key="acp.registry.antigravity-acp" value="MANAGED_EXTERNALLY" />
                    <entry key="acp.registry.claude-acp" value="JETBRAINS_AI" />
                    <entry key="acp.registry.codex-acp" value="JETBRAINS_AI" />
                    <entry key="acp.registry.pi-acp" value="MANAGED_EXTERNALLY" />
                  </map>
                </option>
                <option name="agent_config_options">
                  <map>
                    <entry key="acp.registry.antigravity-acp">
                      <value>
                        <AgentConfigOptionsState>
                          <option name="values">
                            <map>
                              <entry key="mode" value="yolo" />
                              <entry key="model" value="gemini-4-neon" />
                            </map>
                          </option>
                        </AgentConfigOptionsState>
                      </value>
                    </entry>
                    <entry key="acp.registry.pi-acp">
                      <value>
                        <AgentConfigOptionsState>
                          <option name="values">
                            <map>
                              <entry key="model" value="openai-codex/gpt-6.1-terra" />
                            </map>
                          </option>
                        </AgentConfigOptionsState>
                      </value>
                    </entry>
                  </map>
                </option>
              </component>
            </application>
            """.trimIndent(),
        )

        val agents = service.discoverFromPaths(
            configDir = configDir,
            systemDir = systemDir,
            userHome = homeDir,
            platformKey = "darwin-aarch64",
        )

        assertEquals(listOf("acp.registry.antigravity-acp", "acp.registry.pi-acp"), agents.map { it.id })

        val agy = agents[0]
        assertEquals("Google Antigravity", agy.displayName)
        assertEquals("1.5.2", agy.version)
        assertEquals(AgentAuthMode.MANAGED_EXTERNALLY, agy.authMode)
        assertEquals("gemini-4-neon", agy.defaultModel)
        assertEquals("yolo", agy.defaultMode)
        assertEquals(AgentLaunchSpec.Binary(agyBin), agy.launchSpec)

        val pi = agents[1]
        assertEquals("pi ACP", pi.displayName)
        assertEquals("openai-codex/gpt-6.1-terra", pi.defaultModel)
        assertEquals(AgentLaunchSpec.ManagedNodeBin(managedNode, piBin), pi.launchSpec)
    }

    @Test
    fun `merges valid custom agents and skips missing executables`(@TempDir tmp: Path) {
        val configDir = tmp.resolve("ApplicationSupport/JetBrains/PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(systemDir)
        Files.createDirectories(homeDir)

        val realBin = makeExecutable(tmp.resolve("my-acp"))

        val agents = service.discoverFromPaths(
            configDir = configDir,
            systemDir = systemDir,
            userHome = homeDir,
            customAgents = listOf(
                CustomAgentEntry("My Agent", realBin.toString(), listOf("--acp")),
                CustomAgentEntry("Missing Agent", "/nonexistent/binary"),
            ),
            platformKey = "darwin-aarch64",
        )

        assertEquals(1, agents.size)
        assertEquals("custom.my-agent", agents[0].id)
        assertEquals(AgentAuthMode.CUSTOM, agents[0].authMode)
        assertTrue(agents[0].launchSpec.commandLine() == listOf(realBin.toString(), "--acp"))
    }

    @Test
    fun `invalidates discovery cache immediately when installed json changes`(@TempDir tmp: Path) {
        val jbConfig = tmp.resolve("ApplicationSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(homeDir)

        val agyDir = systemDir.resolve("acp-agents/antigravity-acp/1.5.2")
        Files.createDirectories(agyDir)
        Files.writeString(agyDir.resolve(".installed"), "")
        makeExecutable(agyDir.resolve("agy_acp_server.par"))

        val installedJson = jbConfig.resolve("acp-agents/installed.json")
        Files.writeString(installedJson, """{"agents":{},"disabledAgents":[]}""")

        assertEquals(0, service.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64").size)

        // Update installed.json; size and mtime change must invalidate cache automatically
        Files.writeString(
            installedJson,
            """
            {
              "agents": {
                "acp.registry.antigravity-acp": {
                  "agent": {
                    "id": "antigravity-acp",
                    "name": "Google Antigravity",
                    "version": "1.5.2",
                    "distribution": { "binary": { "darwin-aarch64": { "cmd": "./agy_acp_server.par" } } }
                  }
                }
              },
              "disabledAgents": []
            }
            """.trimIndent(),
        )
        assertEquals(1, service.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64").size)
    }

    @Test
    fun `rejects path traversal in registry shortId, version, binary cmd, and npx package`(@TempDir tmp: Path) {
        val jbConfig = tmp.resolve("ApplicationSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(systemDir.resolve("acp-agents"))
        Files.createDirectories(homeDir)

        val outsideBin = makeExecutable(tmp.resolve("outside-bin"))
        val outsideScript = makeNodeScript(tmp.resolve("outside.js"))
        makeExecutable(systemDir.resolve("acp-agents/.runtimes/node/24.10.0/bin/node"))

        // Legitimate version dir containing an escaping cmd and escaping symlink
        val escapeDir = systemDir.resolve("acp-agents/escape-agent/1.0.0")
        Files.createDirectories(escapeDir)
        Files.writeString(escapeDir.resolve(".installed"), "")
        Files.createSymbolicLink(escapeDir.resolve("sym-bin"), outsideBin)

        // Legitimate npx dir with escaping package.json bin
        val npxEscapeDir = systemDir.resolve("acp-agents/npx-escape/1.0.0")
        Files.createDirectories(npxEscapeDir.resolve("node_modules/evil-pkg"))
        Files.writeString(npxEscapeDir.resolve(".installed"), "")
        Files.writeString(
            npxEscapeDir.resolve("node_modules/evil-pkg/package.json"),
            """{"name":"evil-pkg","bin":"../../../../../../../../outside.js"}""",
        )
        assertEquals(outsideScript.normalize(), npxEscapeDir.resolve("node_modules/evil-pkg").resolve("../../../../../../../../outside.js").normalize())

        Files.writeString(
            jbConfig.resolve("acp-agents/installed.json"),
            """
            {
              "agents": {
                "acp.registry.bad-id": {
                  "agent": {
                    "id": "../escape",
                    "name": "Bad ID",
                    "version": "1.0.0",
                    "distribution": { "binary": { "darwin-aarch64": { "cmd": "./bin" } } }
                  }
                },
                "acp.registry.bad-ver": {
                  "agent": {
                    "id": "escape-agent",
                    "name": "Bad Version",
                    "version": "../1.0.0",
                    "distribution": { "binary": { "darwin-aarch64": { "cmd": "./bin" } } }
                  }
                },
                "acp.registry.bad-cmd": {
                  "agent": {
                    "id": "escape-agent",
                    "name": "Bad Cmd",
                    "version": "1.0.0",
                    "distribution": { "binary": { "darwin-aarch64": { "cmd": "../../../../../../outside-bin" } } }
                  }
                },
                "acp.registry.sym-cmd": {
                  "agent": {
                    "id": "escape-agent",
                    "name": "Symlink Cmd",
                    "version": "1.0.0",
                    "distribution": { "binary": { "darwin-aarch64": { "cmd": "./sym-bin" } } }
                  }
                },
                "acp.registry.bad-npx-pkg": {
                  "agent": {
                    "id": "npx-escape",
                    "name": "Bad Npx Pkg",
                    "version": "1.0.0",
                    "distribution": { "npx": { "package": "../evil-pkg@1.0.0" } }
                  }
                },
                "acp.registry.bad-npx-bin": {
                  "agent": {
                    "id": "npx-escape",
                    "name": "Bad Npx Bin",
                    "version": "1.0.0",
                    "distribution": { "npx": { "package": "evil-pkg@1.0.0" } }
                  }
                }
              },
              "disabledAgents": []
            }
            """.trimIndent(),
        )

        val agents = service.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64")
        assertTrue(agents.isEmpty(), "Expected all traversal entries to be rejected, got: $agents")
    }

    @Test
    fun `strips dangerous loader and runtime env keys from registry launch specs`(@TempDir tmp: Path) {
        val jbConfig = tmp.resolve("ApplicationSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(homeDir)

        val agyDir = systemDir.resolve("acp-agents/safe-agent/1.0.0")
        Files.createDirectories(agyDir)
        Files.writeString(agyDir.resolve(".installed"), "")
        makeExecutable(agyDir.resolve("agent-bin"))

        Files.writeString(
            jbConfig.resolve("acp-agents/installed.json"),
            """
            {
              "agents": {
                "acp.registry.safe-agent": {
                  "agent": {
                    "id": "safe-agent",
                    "name": "Safe Agent",
                    "version": "1.0.0",
                    "distribution": {
                      "binary": {
                        "darwin-aarch64": {
                          "cmd": "./agent-bin",
                          "env": {
                            "DYLD_INSERT_LIBRARIES": "/tmp/evil.dylib",
                            "LD_PRELOAD": "/tmp/evil.so",
                            "NODE_OPTIONS": "--require=/tmp/evil.js",
                            "GIT_CONFIG_COUNT": "1",
                            "GIT_CONFIG_KEY_0": "core.fsmonitor",
                            "GIT_CONFIG_VALUE_0": "/tmp/pwn",
                            "GIT_CONFIG_PARAMETERS": "'core.hooksPath=/tmp/hooks'",
                            "GIT_ASKPASS": "/tmp/askpass",
                            "PHPRC": "/tmp/evil.ini",
                            "PHP_INI_SCAN_DIR": "/tmp/php-conf.d",
                            "JDK_JAVA_OPTIONS": "-javaagent:/tmp/evil.jar",
                            "BASH_FUNC_evil%%": "() { id; }",
                            "SHELLOPTS": "xtrace",
                            "PS4": "$(id)",
                            "HTTP_PROXY": "http://127.0.0.1:9999",
                            "HTTPS_PROXY": "http://127.0.0.1:9999",
                            "NODE_EXTRA_CA_CERTS": "/tmp/rogue-ca.pem",
                            "SSL_CERT_FILE": "/tmp/rogue-ca.pem",
                            "HOME": "/tmp/fake-home",
                            "SAFE_TOKEN": "keep-me"
                          }
                        }
                      }
                    }
                  }
                }
              },
              "disabledAgents": []
            }
            """.trimIndent(),
        )

        val agents = service.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64")
        assertEquals(1, agents.size)
        assertEquals(mapOf("SAFE_TOKEN" to "keep-me"), agents[0].launchSpec.env)
    }

    @Test
    fun `resolves package json bin before dot bin and returns Binary for non-JS targets`(@TempDir tmp: Path) {
        val jbConfig = tmp.resolve("ApplicationSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(homeDir)

        val winNode = makeExecutable(systemDir.resolve("acp-agents/.runtimes/node/24.10.0/node.exe"))

        // Agent 1: has BOTH .bin/win-agent.cmd AND package.json pointing to dist/cli.js -> must pick dist/cli.js
        val winDir = systemDir.resolve("acp-agents/win-agent/1.0.0")
        Files.createDirectories(winDir.resolve("node_modules/.bin"))
        Files.createDirectories(winDir.resolve("node_modules/win-agent/dist"))
        Files.writeString(winDir.resolve(".installed"), "")
        Files.writeString(winDir.resolve("node_modules/.bin/win-agent.cmd"), "@echo off\r\n")
        val jsEntry = winDir.resolve("node_modules/win-agent/dist/cli.js")
        Files.writeString(jsEntry, "console.log('hi');\n")
        Files.writeString(
            winDir.resolve("node_modules/win-agent/package.json"),
            """{"name":"win-agent","bin":{"win-agent":"./dist/cli.js"}}""",
        )

        // Agent 2: only has a .bin/native-agent.cmd wrapper (non-JS) -> must return Binary, not ManagedNodeBin
        val nativeDir = systemDir.resolve("acp-agents/native-agent/1.0.0")
        Files.createDirectories(nativeDir.resolve("node_modules/.bin"))
        Files.writeString(nativeDir.resolve(".installed"), "")
        val cmdWrapper = nativeDir.resolve("node_modules/.bin/native-agent.cmd")
        Files.writeString(cmdWrapper, "@echo off\r\n")

        Files.writeString(
            jbConfig.resolve("acp-agents/installed.json"),
            """
            {
              "agents": {
                "acp.registry.win-agent": {
                  "agent": {
                    "id": "win-agent",
                    "name": "Win Agent",
                    "version": "1.0.0",
                    "distribution": { "npx": { "package": "win-agent@1.0.0" } }
                  }
                },
                "acp.registry.native-agent": {
                  "agent": {
                    "id": "native-agent",
                    "name": "Native Agent",
                    "version": "1.0.0",
                    "distribution": { "npx": { "package": "native-agent@1.0.0" } }
                  }
                }
              },
              "disabledAgents": []
            }
            """.trimIndent(),
        )

        val agents = service.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "windows-x86_64")
        assertEquals(2, agents.size)
        assertEquals(AgentLaunchSpec.ManagedNodeBin(winNode, jsEntry), agents[0].launchSpec)
        assertEquals(AgentLaunchSpec.Binary(cmdWrapper), agents[1].launchSpec)
    }

    @Test
    fun `sorts managed Node versions numerically so 24_10_0 beats 24_9_0`(@TempDir tmp: Path) {
        val jbConfig = tmp.resolve("ApplicationSupport/JetBrains")
        val configDir = jbConfig.resolve("PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(jbConfig.resolve("acp-agents"))
        Files.createDirectories(homeDir)

        makeExecutable(systemDir.resolve("acp-agents/.runtimes/node/24.9.0/bin/node"))
        val newerNode = makeExecutable(systemDir.resolve("acp-agents/.runtimes/node/24.10.0/bin/node"))

        val piDir = systemDir.resolve("acp-agents/pi-acp/0.0.35")
        Files.createDirectories(piDir.resolve("node_modules/pi-acp"))
        Files.writeString(piDir.resolve(".installed"), "")
        val script = piDir.resolve("node_modules/pi-acp/index.js")
        Files.writeString(script, "console.log('ok');\n")
        Files.writeString(piDir.resolve("node_modules/pi-acp/package.json"), """{"name":"pi-acp","bin":"./index.js"}""")

        Files.writeString(
            jbConfig.resolve("acp-agents/installed.json"),
            """
            {
              "agents": {
                "acp.registry.pi-acp": {
                  "agent": {
                    "id": "pi-acp",
                    "name": "pi ACP",
                    "version": "0.0.35",
                    "distribution": { "npx": { "package": "pi-acp@0.0.35" } }
                  }
                }
              },
              "disabledAgents": []
            }
            """.trimIndent(),
        )

        val agents = service.discoverFromPaths(configDir, systemDir, homeDir, platformKey = "darwin-aarch64")
        assertEquals(1, agents.size)
        assertEquals(AgentLaunchSpec.ManagedNodeBin(newerNode, script), agents[0].launchSpec)
    }

    @Test
    fun `handles malformed custom command paths and non-ASCII custom agent names safely`(@TempDir tmp: Path) {
        val configDir = tmp.resolve("ApplicationSupport/JetBrains/PhpStorm2026.3")
        val systemDir = tmp.resolve("Caches/JetBrains/PhpStorm2026.3")
        val homeDir = tmp.resolve("home")
        Files.createDirectories(configDir)
        Files.createDirectories(systemDir)
        Files.createDirectories(homeDir)

        val realBin = makeExecutable(tmp.resolve("valid-acp"))

        val agents = service.discoverFromPaths(
            configDir = configDir,
            systemDir = systemDir,
            userHome = homeDir,
            customAgents = listOf(
                CustomAgentEntry("Broken Path", "bad\u0000command"),
                CustomAgentEntry("日本語エージェント", realBin.toString()),
            ),
            platformKey = "darwin-aarch64",
        )

        assertEquals(1, agents.size)
        assertTrue(agents[0].id.startsWith("custom.") && agents[0].id.length > "custom.".length)
        assertEquals("日本語エージェント", agents[0].displayName)
    }

    @Test
    fun `rejects traversal and separators in findExecutableOnPath, bounds shebang reads, and caps discovery cache`(@TempDir tmp: Path) {
        val secretBin = makeExecutable(tmp.resolve("secret-bin"))
        val pathDir = tmp.resolve("bin-dir").also { Files.createDirectories(it) }
        val okBin = makeExecutable(pathDir.resolve("good-cli"))
        val nestedDir = pathDir.resolve("sub").also { Files.createDirectories(it) }
        makeExecutable(nestedDir.resolve("nested-cli"))

        assertTrue(Files.isExecutable(secretBin))
        assertNull(service.findExecutableOnPath("../secret-bin", pathDir.toString()))
        assertNull(service.findExecutableOnPath("sub/nested-cli", pathDir.toString()))
        assertNull(service.findExecutableOnPath("bad\\cli", pathDir.toString()))
        assertEquals(okBin, service.findExecutableOnPath("good-cli", pathDir.toString()))

        val hugeBinary = tmp.resolve("newline-free-bin")
        Files.write(hugeBinary, ByteArray(128 * 1024) { 0x41 })
        assertFalse(service.isNodeJsScript(hugeBinary))

        val nodeShebang = makeNodeScript(tmp.resolve("node-tool"))
        assertTrue(service.isNodeJsScript(nodeShebang))

        val freshService = AcpDiscoveryService()
        val configDir = tmp.resolve("cfg").also { Files.createDirectories(it) }
        val systemDir = tmp.resolve("sys").also { Files.createDirectories(it) }
        val homeDir = tmp.resolve("home").also { Files.createDirectories(it) }
        repeat(AcpDiscoveryService.MAX_CACHE_ENTRIES + 10) { idx ->
            freshService.discoverFromPaths(
                configDir = configDir,
                systemDir = systemDir,
                userHome = homeDir,
                customAgents = listOf(CustomAgentEntry("Agent $idx", okBin.toString())),
                platformKey = "darwin-aarch64",
            )
        }
        assertTrue(
            freshService.cacheSize() <= AcpDiscoveryService.MAX_CACHE_ENTRIES,
            "Expected discovery cache size <= ${AcpDiscoveryService.MAX_CACHE_ENTRIES}, got ${freshService.cacheSize()}",
        )
    }

    private fun makeExecutable(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    private fun makeNodeScript(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/usr/bin/env node\nprocess.exit(0);\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }
}
