package netboot.build

import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.process.ExecSpec

/**
 * Cross-compiles the WinPE helper that prepares the installation media inside Windows PE.
 * It is a plain Go program, so it needs no C toolchain and stays reproducible with the Go
 * version pinned by go.mod.
 */
@CacheableTask
abstract class BuildWinMountTask @Inject constructor(
    private val execOps: ExecOperations,
) : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val goModFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val goSumFile: RegularFileProperty

    @get:OutputDirectory
    abstract val assetDirectory: DirectoryProperty

    @get:Input
    abstract val executablePath: Property<String>

    @get:Input
    abstract val inheritedPath: Property<String>

    @TaskAction
    fun build() {
        val output = File(assetDirectory.get().asFile, "winmount.exe")
        output.parentFile.mkdirs()
        output.delete()
        execOps.exec {
            workingDir(sourceDirectory.get().asFile)
            executable(executablePath.get())
            environment("GOTOOLCHAIN", "auto")
            environment("GOOS", "windows")
            environment("GOARCH", "amd64")
            environment("CGO_ENABLED", "0")
            setPath(inheritedPath.get())
            args("build", "-trimpath", "-ldflags=-s -w", "-o", output.absolutePath, "./winmount")
        }
        check(output.isFile && output.length() > 0) {
            "go build produced no WinPE helper at $output"
        }
    }

    /** Set both spellings: POSIX requires PATH, while Windows names are case-insensitive. */
    private fun ExecSpec.setPath(value: String) {
        environment("PATH", value)
        environment("Path", value)
    }
}
