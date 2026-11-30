package app.minimpos.tooling

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class CiScriptTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `CI runs the policy tests and complete gate before the release build with the lint exemption`() {
        val fixture = fixture()
        assertThat(run(fixture)).isEqualTo(0)
        assertThat(Files.readAllLines(fixture.resolve("calls")))
            .containsExactly(
                "python3 -m unittest discover -s .github",
                "qualityGate --continue",
                ":app:assembleRelease -PqualityGatePassed=true",
            ).inOrder()
    }

    @Test
    fun `failed policy tests stop CI before Gradle and keep their exit status`() {
        val fixture = fixture()
        assertThat(run(fixture, pythonExit = 5)).isEqualTo(5)
        assertThat(Files.readAllLines(fixture.resolve("calls"))).containsExactly("python3 -m unittest discover -s .github")
    }

    @Test
    fun `a failed gate never builds a release and keeps its exit status`() {
        val fixture = fixture()
        assertThat(run(fixture, gateExit = 7)).isEqualTo(7)
        assertThat(Files.readAllLines(fixture.resolve("calls")))
            .containsExactly("python3 -m unittest discover -s .github", "qualityGate --continue")
            .inOrder()
    }

    @Test
    fun `a failed release build keeps its exit status`() {
        val fixture = fixture()
        assertThat(run(fixture, releaseExit = 9)).isEqualTo(9)
        assertThat(Files.readAllLines(fixture.resolve("calls"))).hasSize(3)
    }

    @Test
    fun `local use is rejected before the gate and release lint exemption`() {
        val fixture = fixture()
        assertThat(run(fixture, ci = "false")).isEqualTo(2)
        assertThat(Files.exists(fixture.resolve("calls"))).isFalse()
    }

    private fun fixture(): Path {
        val root = temporary.newFolder("checkout with spaces").toPath()
        val scripts = Files.createDirectory(root.resolve("scripts"))
        Files.copy(Path.of(System.getProperty("minimpos.repository")).resolve("scripts/ci"), scripts.resolve("ci"))
        Files.writeString(
            root.resolve("gradlew"),
            """#!/usr/bin/env bash
            |printf '%s\n' "${'$'}*" >> "${'$'}CALLS"
            |case "${'$'}1" in
            |  qualityGate) exit "${'$'}GATE_EXIT" ;;
            |  :app:assembleRelease) exit "${'$'}RELEASE_EXIT" ;;
            |  *) exit 99 ;;
            |esac
            """.trimMargin(),
        )
        check(root.resolve("gradlew").toFile().setExecutable(true))
        val python = Files.createDirectory(root.resolve("bin")).resolve("python3")
        Files.writeString(
            python,
            """#!/usr/bin/env bash
            |[[ "${'$'}PYTHONDONTWRITEBYTECODE" == 1 ]] || exit 98
            |printf 'python3 %s\n' "${'$'}*" >> "${'$'}CALLS"
            |exit "${'$'}PYTHON_EXIT"
            """.trimMargin(),
        )
        check(python.toFile().setExecutable(true))
        return root
    }

    private fun run(
        root: Path,
        pythonExit: Int = 0,
        gateExit: Int = 0,
        releaseExit: Int = 0,
        ci: String = "true",
    ): Int =
        Cli
            .runCommand(
                listOf("bash", root.resolve("scripts/ci").toString()),
                temporary.root.toPath(),
                mapOf(
                    "CI" to ci,
                    "PATH" to "${root.resolve("bin")}:${System.getenv("PATH")}",
                    "CALLS" to root.resolve("calls").toString(),
                    "PYTHON_EXIT" to pythonExit.toString(),
                    "GATE_EXIT" to gateExit.toString(),
                    "RELEASE_EXIT" to releaseExit.toString(),
                ),
            ).code
}
