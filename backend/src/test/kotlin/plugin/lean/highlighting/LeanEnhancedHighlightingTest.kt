package plugin.lean.highlighting

import com.google.gson.Gson
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.junit.Assert.assertThrows
import plugin.lean.tooling.InstalledToolchain
import plugin.lean.tooling.ToolCommand
import plugin.lean.tooling.highlighting.HighlightingCompiler
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LeanEnhancedHighlightingTest : BasePlatformTestCase() {
    private lateinit var temporary: Path
    private lateinit var toolchain: InstalledToolchain
    private lateinit var plain: ToolCommand
    private lateinit var compiler: HighlightingCompiler
    private val disabled = ConcurrentHashMap.newKeySet<String>()
    private val starts = mutableListOf<ToolCommand>()
    private val executed = mutableListOf<ToolCommand>()
    private var version = "4.35.0"
    private var commit = "original"
    private var probeError: Exception? = null
    private var buildError: Exception? = null
    private var loadError: Exception? = null
    private var startError: Exception? = null
    private var buildCount = 0
    private val restarts = AtomicInteger()

    override fun setUp() {
        super.setUp()
        temporary = Files.createTempDirectory("highlighting with spaces ")
        val home = Files.createDirectories(temporary.resolve("toolchain/bin")).parent
        val suffix = if (SystemInfo.isWindows) ".exe" else ""
        Files.writeString(home.resolve("bin/lean$suffix"), "toolchain executable")
        Files.writeString(home.resolve("bin/lake$suffix"), "toolchain executable")
        toolchain = InstalledToolchain("linked-toolchain", home)
        plain = ToolCommand(
            temporary.resolve("elan"), listOf("run", "--", toolchain.name(), "lake", "serve", "--", "project"),
            temporary, mapOf("LEAN_PATH" to "project libraries", "LEAN_CC" to "project compiler", "SAMPLE" to "kept")
        )
        val archive = checkNotNull(javaClass.getResourceAsStream("/lean/semantic-highlighting.zip"))
            .use { it.readBytes() }
        compiler = HighlightingCompiler(
            temporary.resolve("cache"), archive, { command, _ -> execute(command) }, {}, SystemInfo.isWindows
        )
    }

    override fun tearDown() {
        try {
            FileUtil.delete(temporary.toFile())
        } finally {
            super.tearDown()
        }
    }

    private fun execute(command: ToolCommand): String {
        executed.add(command)
        val arguments = command.argumentsList()
        val library = command.directory().resolve(".lake/build/lib/native library")
        return when {
            arguments.first() == "build" -> {
                buildCount++
                buildError?.let { throw it }
                Files.createDirectories(library.parent)
                Files.writeString(library, "native library")
                ""
            }
            arguments == listOf("run", "plugin-path") -> Gson().toJson(library.toString())
            else -> {
                if (arguments.any { it.startsWith("--plugin=") }) {
                    loadError?.let { throw it }
                } else {
                    probeError?.let { throw it }
                }
                Gson().toJson(mapOf("version" to version, "githash" to commit))
            }
        }
    }

    private fun session(onRestart: () -> Unit = {}) = HighlightingSession(
        { compiler }, disabled,
        { command ->
            starts.add(command)
            if (command.argumentsList().any { it.startsWith("--plugin=") }) startError?.let { throw it }
            StartedLeanProcess(object : Process() {
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
                override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                override fun waitFor() = 0
                override fun exitValue() = 0
                override fun destroy() = Unit
            }, "Lean")
        },
        { _, _ -> }, {
            restarts.incrementAndGet()
            onRestart()
        }
    )

    fun testCompatibilityComesFromBuildingAndLoadingIncludingPrereleasesAndLinkedToolchains() {
        val versions = listOf("4.36.0", "4.34.0-rc2", "4.99.0-nightly", "custom-build")
        for (reportedVersion in versions) {
            version = reportedVersion
            session().start(toolchain, plain, true)
            assertTrue(starts.last().argumentsList().last().startsWith("--plugin="))
        }
        assertEquals(versions.size, buildCount)
        assertEquals(versions.size, executed.count { command ->
            command.argumentsList().any { it.startsWith("--plugin=") }
        })
    }

    fun testDisabledFeatureDoesNotInspectOrBuildTheToolchain() {
        session().start(toolchain, plain, false)
        assertTrue(executed.isEmpty())
        assertSame(plain, starts.single())
    }

    fun testCacheIsReusedAndBuildEnvironmentDoesNotChangeTheServerEnvironment() {
        repeat(2) { session().start(toolchain, plain, true) }
        assertEquals(1, buildCount)
        assertTrue(executed.all { "LEAN_PATH" !in it.environmentMap() && "LEAN_CC" !in it.environmentMap() })
        assertTrue(executed.all { it.environmentMap()["SAMPLE"] == "kept" })
        for (command in starts) {
            assertEquals(plain.environmentMap(), command.environmentMap())
            assertEquals(plain.argumentsList(), command.argumentsList().dropLast(1))
            assertTrue(command.argumentsList().last().startsWith("--plugin="))
        }
        commit = "replaced toolchain"
        session().start(toolchain, plain, true)
        assertEquals(2, buildCount)
    }

    fun testBuildAndLoadFailuresStartThePlainServerAndDoNotRetryTheFailedBuild() {
        for (failure in listOf("build", "load")) {
            commit = failure
            buildError = if (failure == "build") IOException("compiler failed") else null
            loadError = if (failure == "load") IOException("library failed to load") else null
            val before = buildCount
            repeat(2) {
                session().start(toolchain, plain, true)
                assertSame(plain, starts.last())
            }
            assertEquals(before + 1, buildCount)
        }
        assertEquals(0, restarts.get())
    }

    fun testInspectionFailureStillStartsThePlainServer() {
        probeError = IOException("cannot inspect this installation")
        session().start(toolchain, plain, true)
        assertSame(plain, starts.single())
        assertEquals(0, buildCount)
    }

    fun testCachedLibraryLoadFailureFallsBackWithoutRebuilding() {
        session().start(toolchain, plain, true)
        loadError = IOException("cached library cannot be loaded")
        repeat(2) {
            session().start(toolchain, plain, true)
            assertSame(plain, starts.last())
        }
        assertEquals(1, buildCount)
    }

    fun testAugmentedProcessCreationFailureRetriesTheUnmodifiedCommand() {
        startError = IOException("process could not start")
        session().start(toolchain, plain, true)
        assertEquals(2, starts.size)
        assertSame(plain, starts.last())
        session().start(toolchain, plain, true)
        assertSame(plain, starts.last())
        assertEquals(3, starts.size)
    }

    fun testUnexpectedExitQuarantinesOnlyThatBuildAndRestartsOnce() {
        val session = session { session().start(toolchain, plain, true) }
        session.start(toolchain, plain, true)
        repeat(2) { session.stopped(false) }
        assertEquals(1, restarts.get())
        assertEquals(2, starts.size)
        assertSame(plain, starts.last())
        commit = "another toolchain"
        session().start(toolchain, plain, true)
        assertTrue(starts.last().argumentsList().last().startsWith("--plugin="))
    }

    fun testEachCrashedSessionRecoversEvenWhenAnotherSessionDisabledItsBuild() {
        val first = session()
        val second = session()
        first.start(toolchain, plain, true)
        second.start(toolchain, plain, true)
        first.stopped(false)
        second.stopped(false)
        assertEquals(2, restarts.get())
        assertEquals(1, buildCount)
        session().start(toolchain, plain, true)
        assertSame(plain, starts.last())
    }

    fun testConcurrentTransportAndProcessFailuresRecoverOnlyOnce() {
        val session = session()
        session.start(toolchain, plain, true)
        session.sent("""{"id":1,"method":"textDocument/semanticTokens/full"}""".toByteArray())
        val ready = CyclicBarrier(2)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val transport = workers.submit {
                ready.await(10, TimeUnit.SECONDS)
                session.received("""{"id":1,"error":{"code":-32902,"message":"crashed"}}""".toByteArray())
            }
            val process = workers.submit {
                ready.await(10, TimeUnit.SECONDS)
                session.stopped(false)
            }
            transport.get(10, TimeUnit.SECONDS)
            process.get(10, TimeUnit.SECONDS)
            assertEquals(1, restarts.get())
        } finally {
            workers.shutdownNow()
        }
    }

    fun testSemanticFailureRestartsButDiagnosticsAndCancellationDoNot() {
        val session = session()
        session.start(toolchain, plain, true)
        session.received("""
            {"method":"textDocument/publishDiagnostics","params":{"diagnostics":[{"severity":1}]}}
        """.trimIndent().toByteArray())
        for (code in listOf(-32800, -32801, -32802)) {
            session.sent("""{"id":1,"method":"textDocument/semanticTokens/full"}""".toByteArray())
            session.received("""{"id":1,"error":{"code":$code,"message":"cancelled"}}""".toByteArray())
        }
        assertEquals(0, restarts.get())
        session.sent("""{"id":2,"method":"textDocument/semanticTokens/range"}""".toByteArray())
        // A server-initiated request can legitimately use the same ID as our pending request.
        session.received("""{"id":2,"method":"workspace/semanticTokens/refresh"}""".toByteArray())
        session.received("""{"id":2,"error":{"code":-32603,"message":"classification failed"}}""".toByteArray())
        assertEquals(1, restarts.get())
        session().start(toolchain, plain, true)
        assertSame(plain, starts.last())
    }

    fun testEverySemanticTokenRequestKindRecoversWithThePlainServer() {
        for (kind in listOf("full", "full/delta", "range")) {
            commit = kind
            val session = session { session().start(toolchain, plain, true) }
            session.start(toolchain, plain, true)
            session.sent("""{"id":1,"method":"textDocument/semanticTokens/$kind"}""".toByteArray())
            session.received("""{"id":1,"error":{"code":-32603,"message":"failed"}}""".toByteArray())
            assertSame(plain, starts.last())
        }
        assertEquals(3, restarts.get())
    }

    fun testNormalShutdownAndExplicitRequestCancellationDoNotTriggerFallback() {
        val session = session()
        session.start(toolchain, plain, true)
        session.sent("""{"id":1,"method":"textDocument/semanticTokens/full"}""".toByteArray())
        session.sent("""{"method":"$/cancelRequest","params":{"id":1}}""".toByteArray())
        session.received("""{"id":1,"error":{"code":-32603,"message":"too late"}}""".toByteArray())
        session.sent("""{"id":2,"method":"textDocument/semanticTokens/full"}""".toByteArray())
        session.sent("""{"id":3,"method":"shutdown"}""".toByteArray())
        session.received("""{"id":2,"error":{"code":-32603,"message":"shutting down"}}""".toByteArray())
        session.stopped(true)
        assertEquals(0, restarts.get())
        assertTrue(disabled.isEmpty())
    }

    fun testWorkerCrashesReportedOnOtherRequestsAlsoTriggerFallback() {
        for (code in listOf(-32901, -32902)) {
            commit = "worker failure $code"
            val session = session()
            session.start(toolchain, plain, true)
            session.received("""{"id":42,"error":{"code":$code,"message":"worker failed"}}""".toByteArray())
        }
        assertEquals(2, restarts.get())
    }

    fun testPlainServerFailureDoesNotEnterARestartLoop() {
        val session = session()
        buildError = IOException("incompatible server API")
        session.start(toolchain, plain, true)
        session.stopped(false)
        assertSame(plain, starts.single())
        assertEquals(0, restarts.get())
    }

    fun testCancellationPropagatesWithoutStartingAnotherProcess() {
        buildError = ProcessCanceledException()
        assertThrows(ProcessCanceledException::class.java) { session().start(toolchain, plain, true) }
        assertTrue(starts.isEmpty())
        assertTrue(disabled.isEmpty())
    }
}
