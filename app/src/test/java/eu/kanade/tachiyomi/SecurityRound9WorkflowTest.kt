package eu.kanade.tachiyomi

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Round 9: CI/CD workflow hardening. The release-128 main line reintroduced
 * mutable action tags, a broad top-level `contents: write`, and direct
 * `${{ github.* }}` interpolation into shell steps; these tests lock the
 * pinned/permission/env-injection shape so a future merge cannot regress it.
 */
class SecurityRound9WorkflowTest {

    private val pinnedUse = Regex("""uses:\s+\S+@[0-9a-f]{40}(?:\s|$)""")
    private val anyUse = Regex("""uses:\s+(\S+)""")

    private fun workflowDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: error("user.dir unavailable")).absoluteFile
        return requireNotNull(
            generateSequence(cwd) { it.parentFile }
                .flatMap { dir ->
                    sequenceOf(File(dir, ".github/workflows"), File(dir, "Yakuyomi/.github/workflows"))
                }
                .firstOrNull { it.isDirectory },
        ) { "Missing .github/workflows walking up from $cwd" }
    }

    private fun appRepoRoot(): File = requireNotNull(workflowDir().parentFile?.parentFile) {
        "Missing repository root for ${workflowDir()}"
    }

    private fun engineWorkflowsOrNull(): File? {
        val engineRoot = File(appRepoRoot(), "yakuyomi-engine")
        val workflows = File(engineRoot, ".github/workflows")
        if (workflows.isDirectory) return workflows
        check(!engineRoot.isDirectory) { "Missing engine workflows directory: $workflows" }
        return null
    }

    @Test
    fun `every workflow action reference is pinned to a 40-hex commit sha`() {
        val yakuyomiWorkflows = workflowDir()
        val dirs = listOfNotNull(yakuyomiWorkflows, engineWorkflowsOrNull())
        val workflows = dirs.flatMap { dir ->
            dir.listFiles { file -> file.name.endsWith(".yml") }.orEmpty().toList()
        }
        workflows.isNotEmpty() shouldBe true
        for (workflow in workflows) {
            val text = workflow.readText().replace("\r\n", "\n")
            val uses = anyUse.findAll(text).map { it.groupValues[1] }.toList()
            uses.isNotEmpty() shouldBe true
            for (reference in uses) {
                pinnedUse.containsMatchIn("uses: $reference") shouldBe true
            }
        }
    }

    @Test
    fun `release workflow scopes write permission and avoids raw ref interpolation in shell`() {
        val release = File(workflowDir(), "release.yml").readText().replace("\r\n", "\n")

        // Top-level permissions stay empty; only the release job gets contents: write.
        release.substringBefore("\njobs:") shouldContain "permissions: {}"
        release shouldContain "permissions:\n      contents: write"

        // checkout keeps the token out of the workspace.
        release shouldContain "persist-credentials: false"

        // Shell steps consume ref/type/repository through env, never inline ${{ }}.
        release shouldContain "REF_TYPE: \${{ github.ref_type }}"
        release shouldContain "REF_NAME: \${{ github.ref_name }}"
        release shouldNotContain """[ "${'$'}{{ github.ref_type }}"""
        release shouldNotContain """[ "${'$'}{{ github.ref_name }}"""
        release shouldNotContain """[ "${'$'}{{ github.repository }}"""

        // The verify step references $REPOSITORY under set -u and must declare it in its own env.
        val verifyStep = release.substringAfter("id: verify").substringBefore("\n      - name:")
        verifyStep shouldContain "REPOSITORY: \${{ github.repository }}"
        verifyStep shouldContain """elif [ "${'$'}REPOSITORY" = "vaporlocomotive-dev/Yomitori" ]"""
    }

    @Test
    fun `app and engine ci workflows scope permissions and restrict self-hosted dispatch to main`() {
        val appCi = File(workflowDir(), "ci.yml")
        appCi.isFile shouldBe true
        val engineCi = engineWorkflowsOrNull()?.let { File(it, "ci.yml") }
        if (engineCi != null) engineCi.isFile shouldBe true
        val targets = listOfNotNull(appCi, engineCi)
        for (workflow in targets) {
            val text = workflow.readText().replace("\r\n", "\n")
            text.substringBefore("\njobs:") shouldContain "permissions: {}"
            text shouldContain "permissions:\n      contents: read"
            text shouldContain "persist-credentials: false"
            text shouldNotContain """[ "${'$'}{{ github.event_name }}"""
            text shouldNotContain """[ "${'$'}{{ github.ref }}"""
            text shouldContain """[ "${'$'}EVENT_NAME" = "pull_request" ] || [ "${'$'}REF" != "refs/heads/main" ]"""
        }
    }
}
