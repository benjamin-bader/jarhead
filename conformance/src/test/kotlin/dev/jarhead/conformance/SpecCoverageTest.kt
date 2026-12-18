package dev.jarhead.conformance

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** Marks a test as covering the listed requirement IDs from docs/spec. */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Spec(vararg val ids: String)

/** Keeps the written spec and the tests in step: every requirement is tested, every test cites a real requirement. */
class SpecCoverageTest {
    private val projectDir = Path.of(System.getProperty("conformance.projectDir"))
    private val specDir = projectDir.parent.resolve("docs/spec")

    private val specIds: Set<String> = Files.list(specDir).use { files ->
        files.filter { it.toString().endsWith(".md") }.toList()
    }.flatMap { Regex("""^- \*\*([A-Z]+-\d+)\.\*\*""", RegexOption.MULTILINE).findAll(Files.readString(it)).map { m -> m.groupValues[1] } }
        .filterNot { it.startsWith("PUB-") } // publish is spec-only until Phase 2
        .toSet()

    private val citedIds: Set<String> = Files.walk(projectDir.resolve("src/test")).use { files ->
        files.filter { it.toString().endsWith("Test.kt") }.toList()
    }.flatMap { Regex("""@Spec\(([^)]*)\)""").findAll(Files.readString(it)).flatMap { m ->
        Regex("\"([A-Z]+-\\d+)\"").findAll(m.groupValues[1]).map { id -> id.groupValues[1] }
    } }.toSet()

    @Test
    fun everyRequirementHasATest() {
        assertEquals(emptySet(), specIds - citedIds, "requirements in docs/spec with no @Spec test")
    }

    @Test
    fun everyCitedIdIsInTheSpec() {
        assertEquals(emptySet(), citedIds - specIds, "@Spec ids that are not in docs/spec")
    }
}
