package dev.jarhead.conformance

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** Marks a test as covering the listed requirement IDs from docs/spec. */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Spec(vararg val ids: String)

private val SPEC_ID = Regex("\"([A-Z]+-\\d+)\"")
private val ANNOTATED_CITATION = Regex("""@Spec\(([^)]*)\)""")
private val TABLE_CITATION = Regex("""covers\(([^)]*)\)""")

/** Keeps the written spec and the tests in step: every requirement is tested, every test cites a real requirement. */
class SpecCoverageTest {
    private val projectDir = Path.of(System.getProperty("conformance.projectDir"))
    private val specDir = projectDir.parent.resolve("docs/spec")

    private val specIds: Set<String> = Files.list(specDir).use { files ->
        files.filter { it.toString().endsWith(".md") }.toList()
    }.flatMap { Regex("""^- \*\*([A-Z]+-\d+)\.\*\*""", RegexOption.MULTILINE).findAll(Files.readString(it)).map { m -> m.groupValues[1] } }
        .filterNot { it.startsWith("PUB-") } // publish is spec-only until Phase 2
        .toSet()

    // Tests cite ids with @Spec(...); rows of the wire table cite them with covers(...). A table
    // file may also compute a row's ids (e.g. one row per checksum algorithm), so every quoted id
    // in a *Table.kt file counts as a citation.
    private val citedIds: Set<String> = Files.walk(projectDir.resolve("src/test")).use { files ->
        files.filter { it.toString().endsWith(".kt") }.toList()
    }.flatMap { source ->
        val text = Files.readString(source)
        val cited = if (source.fileName.toString().endsWith("Table.kt")) {
            SPEC_ID.findAll(text).toList()
        } else {
            (ANNOTATED_CITATION.findAll(text) + TABLE_CITATION.findAll(text))
                .flatMap { citation -> SPEC_ID.findAll(citation.groupValues[1]) }.toList()
        }
        cited.map { it.groupValues[1] }
    }.toSet()

    @Test
    fun everyRequirementHasATest() {
        assertEquals(emptySet(), specIds - citedIds, "requirements in docs/spec with no @Spec test")
    }

    @Test
    fun everyCitedIdIsInTheSpec() {
        assertEquals(emptySet(), citedIds - specIds, "@Spec ids that are not in docs/spec")
    }
}
