package dev.jarhead.conformance

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.UnexpectedBuildFailure
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Outcome of running a real client: its exit status, output, and the files it resolved. */
class Resolved(val success: Boolean, val output: String, val files: List<File>) {
    fun fileNamed(name: String) = files.singleOrNull { it.name == name }
        ?: error("expected one resolved file named $name, got ${files.map { it.name }}\n$output")
}

object Harness {
    val workDir: Path = Path.of(System.getProperty("conformance.workDir")).also { Files.createDirectories(it) }
    val projectDir: Path = Path.of(System.getProperty("conformance.projectDir")).parent
    fun tempDir(prefix: String): Path = Files.createTempDirectory(workDir, prefix)
}

/** Runs the real Maven distribution (the floor version, 3.9.x). */
object MavenClient {
    private val home = Path.of(System.getProperty("conformance.maven.home"))
    private val dependencyPlugin = "org.apache.maven.plugins:maven-dependency-plugin:" +
        System.getProperty("conformance.maven.dependencyPlugin")

    /** A local repo with the dependency plugin already downloaded, shared read-only by every run. */
    private val warm: Path by lazy {
        val dir = Harness.workDir.resolve("maven-warm")
        if (!Files.exists(dir.resolve("done"))) {
            val project = Harness.tempDir("maven-warm-project")
            Files.writeString(project.resolve("pom.xml"), pom(emptyList(), repoUrl = null, mirror = false))
            val result = run(project, dir, tail = null, "$dependencyPlugin:build-classpath", "-Dmdep.outputFile=cp.txt")
            check(result.first == 0) { "could not warm the Maven plugin cache:\n${result.second}" }
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("done"), "")
        }
        dir
    }

    /**
     * Resolve [dependencies] (`group:artifact:version[:classifier]`) from [repoUrl].
     * With [asMirror] the repository replaces Maven Central entirely (mirrorOf `*`).
     */
    fun resolve(
        repoUrl: String,
        dependencies: List<String>,
        strictChecksums: Boolean = false,
        asMirror: Boolean = false,
        updateSnapshots: Boolean = false,
        localRepo: Path = Harness.tempDir("maven-local"),
    ): Resolved {
        val project = Harness.tempDir("maven-project")
        Files.writeString(project.resolve("pom.xml"), pom(dependencies, repoUrl, asMirror))
        Files.writeString(project.resolve("settings.xml"), settings(repoUrl, asMirror))
        val args = buildList {
            add("$dependencyPlugin:build-classpath"); add("-Dmdep.outputFile=cp.txt"); add("-s"); add("settings.xml")
            if (strictChecksums) add("--strict-checksums")
            if (updateSnapshots) add("--update-snapshots")
        }
        val (code, output) = run(project, localRepo, tail = warm, *args.toTypedArray())
        val classpath = project.resolve("cp.txt")
        val files = if (code == 0 && Files.exists(classpath)) {
            Files.readString(classpath).split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)
        } else emptyList()
        return Resolved(code == 0, output, files)
    }

    private fun run(project: Path, localRepo: Path, tail: Path?, vararg args: String): Pair<Int, String> {
        val command = buildList {
            add(home.resolve("bin/mvn").toString()); add("--batch-mode"); add("--no-transfer-progress")
            add("-Dmaven.repo.local=$localRepo")
            if (tail != null) add("-Dmaven.repo.local.tail=$tail")
            addAll(args)
        }
        val process = ProcessBuilder(command).directory(project.toFile()).redirectErrorStream(true)
            .also { it.environment()["JAVA_HOME"] = System.getProperty("java.home") }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mvn timed out:\n$output" }
        return process.exitValue() to output
    }

    private fun dependencyXml(coordinates: String): String {
        val p = coordinates.split(':')
        return "<dependency><groupId>${p[0]}</groupId><artifactId>${p[1]}</artifactId><version>${p[2]}</version>" +
            (p.getOrNull(3)?.let { "<classifier>$it</classifier>" } ?: "") + "</dependency>"
    }

    private fun pom(dependencies: List<String>, repoUrl: String?, mirror: Boolean) = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>conformance</groupId><artifactId>client</artifactId><version>1</version>
          ${if (repoUrl != null && !mirror) "<repositories><repository><id>under-test</id><url>$repoUrl</url>" +
        "<releases><enabled>true</enabled></releases><snapshots><enabled>true</enabled><updatePolicy>always</updatePolicy></snapshots></repository></repositories>" else ""}
          <dependencies>${dependencies.joinToString("") { dependencyXml(it) }}</dependencies>
        </project>
    """.trimIndent()

    private fun settings(repoUrl: String, mirror: Boolean) = """
        <settings>
          ${if (mirror) "<mirrors><mirror><id>under-test</id><mirrorOf>*</mirrorOf><url>$repoUrl</url></mirror></mirrors>" else ""}
        </settings>
    """.trimIndent()
}

/** Runs real Gradle (the version running the build, 9.x) through TestKit. */
object GradleClient {
    private val testKitDir: Path by lazy { Harness.workDir.resolve("gradle-testkit").also { Files.createDirectories(it) } }

    /** Resolve [dependencies] (Gradle notation, e.g. `g:a:1.0`, `g:a:1.0:sources@jar`) from [repoUrl]. */
    fun resolve(repoUrl: String, dependencies: List<String>): Resolved {
        val project = Harness.tempDir("gradle-project")
        Files.writeString(project.resolve("settings.gradle"), "rootProject.name = 'client'\n")
        Files.writeString(
            project.resolve("build.gradle"),
            """
            repositories { maven { url = uri('$repoUrl'); allowInsecureProtocol = true } }
            configurations { resolveMe }
            dependencies { ${dependencies.joinToString("\n") { "resolveMe '$it'" }} }
            tasks.register('resolveAll') {
                def files = configurations.resolveMe
                doLast { files.files.each { println 'RESOLVED ' + it.absolutePath } }
            }
            """.trimIndent(),
        )
        val runner = GradleRunner.create()
            .withProjectDir(project.toFile())
            .withTestKitDir(testKitDir.toFile())
            .withArguments("resolveAll", "--console=plain", "--quiet", "--refresh-dependencies")
        val (success, output) = try {
            true to runner.build().output
        } catch (e: UnexpectedBuildFailure) {
            false to e.buildResult.output
        }
        val files = output.lines().filter { it.startsWith("RESOLVED ") }.map { File(it.removePrefix("RESOLVED ")) }
        return Resolved(success, output, files)
    }
}
