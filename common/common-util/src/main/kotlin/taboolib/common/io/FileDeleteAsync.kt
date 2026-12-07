package taboolib.common.io

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

private val THREAD_COUNTER = AtomicInteger(0)

private val executor: ExecutorService = Executors.newFixedThreadPool(
    Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
) { runnable ->
    Thread(runnable, "TabooLib-FileDeleteAsync-${THREAD_COUNTER.incrementAndGet()}").apply {
        isDaemon = true
    }
}

private fun deleteTree(target: File) {
    val root = target.toPath()
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
        return
    }
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            deleteQuietly(file)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            deleteQuietly(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            deleteQuietly(dir)
            return FileVisitResult.CONTINUE
        }
    })
}

private fun deleteQuietly(path: Path) {
    try {
        Files.deleteIfExists(path)
    } catch (_: IOException) {
        path.toFile().delete()
    }
}

/**
 * Delete the directory and all its contents asynchronously.<br/>
 * if you need to wait for the deletion to complete, pass in a set here and use Set#forEach(Future<*>::get)
 * @param await whether to wait for the deletion to complete
 * @param futures the future set to store future in
 *
 * @author Kylepoops
 */
fun File.deepDeleteAsync(await: Boolean = false, futures: MutableSet<Future<*>>? = null) {
    val target = this
    val future = executor.submit {
        deleteTree(target)
    }
    futures?.add(future)
    if (await) {
        future.get()
    }
}
