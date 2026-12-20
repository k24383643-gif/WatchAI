package com.watchai.wear.storage

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Sync a sibling temporary file, then atomically replace the committed file.
 * Unlike File.renameTo, Files.move explicitly requests replacement on every host.
 * Android 13+ and the JVM both expose this API; an unsupported atomic move fails the
 * transaction rather than publishing an acknowledgement for uncommitted data.
 */
internal class AtomicDiskFile(val baseFile: File) {
    private val pendingFile = File(baseFile.path + ".new")

    fun openRead(): FileInputStream = FileInputStream(baseFile)

    fun startWrite(): FileOutputStream {
        baseFile.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) { "Не удалось создать каталог карточек" }
        }
        return FileOutputStream(pendingFile, false)
    }

    fun finishWrite(stream: FileOutputStream) {
        stream.fd.sync()
        stream.close()
        Files.move(pendingFile.toPath(), baseFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun failWrite(stream: FileOutputStream) {
        try { stream.close() } catch (_: Exception) { }
        pendingFile.delete()
    }
}
