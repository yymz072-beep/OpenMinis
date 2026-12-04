package com.openminis.app.sandbox

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * [T-cchaha-kernel] Ships the cc-haha agent kernel (Bun runtime + the kernel's
 * TypeScript sources and node_modules) inside the APK and unpacks it on first
 * run to `/var/minis/shared/cchaha/dist`.
 *
 * Why that location:
 *  - `/var/minis/shared` is a bind mount of `filesDir/minis-global/shared`, i.e.
 *    OUTSIDE the Alpine rootfs. "Reset rootfs" deletes `alpine-rootfs/` only,
 *    so the kernel survives it — no re-download after a reset.
 *  - Minis' shell runs under PRoot, whose loader maps guest binaries itself.
 *    That is what lets `dist/bun` be exec'd at all: Android 10+ enforces W^X
 *    for `app_data_file`, so a plain `Runtime.exec` on a file in `filesDir`
 *    would be refused, but PRoot's loader does not go through `execve` for the
 *    guest image.
 *
 * Unpacking is keyed on (APK versionCode, [KERNEL_REV]). Bump [KERNEL_REV]
 * whenever `assets/cchaha/cchaha-kernel.tar.gz` is regenerated from a newer
 * kernel, otherwise an in-place app upgrade keeps the old copy.
 *
 * The archive is a single `tar.gz` holding `bun` and `kernel/`; AAPT leaves
 * `.gz` uncompressed (see `androidResources { noCompress }`), so the APK
 * carries the same 87 MB the tarball weighs.
 */
object KernelBootstrap {

    private const val TAG = "KernelBootstrap"

    /** Asset path inside the APK. AAPT2 gunzips `.tar.gz` at build time, so the
     *  packaged entry is usually `cchaha-kernel.tar`; [openAsset] tries both. */
    private const val ASSET_GZ = "cchaha/cchaha-kernel.tar.gz"
    private const val ASSET_TAR = "cchaha/cchaha-kernel.tar"

    /** Bump when the bundled kernel/bun changes. */
    private const val KERNEL_REV = 2

    private const val MARKER = ".installed"
    private const val BUN = "bun"
    private const val KERNEL_DIR = "kernel"

    private val lock = Mutex()

    @Volatile
    var lastError: String? = null
        private set

    /** `filesDir/minis-global/shared/cchaha/dist` — host side of `/var/minis/shared/cchaha/dist`. */
    fun distDir(context: Context): File =
        File(File(context.filesDir, "minis-global/shared/cchaha"), "dist")

    fun bunFile(context: Context): File = File(distDir(context), BUN)

    fun kernelDir(context: Context): File = File(distDir(context), KERNEL_DIR)

    /** True when a usable unpacked kernel is on disk for this APK build. */
    fun isInstalled(context: Context): Boolean {
        val dir = distDir(context)
        val marker = File(dir, MARKER)
        if (!marker.isFile) return false
        if (marker.readText().trim() != expectedTag(context)) return false
        if (!bunFile(context).isFile) return false
        return File(kernelDir(context), "src/entrypoints/cli.tsx").isFile
    }

    private fun expectedTag(context: Context): String {
        val code = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                val legacy = info.versionCode.toLong()
                legacy
            }
        } catch (_: PackageManager.NameNotFoundException) {
            0L
        }
        return "$code:$KERNEL_REV"
    }

    /**
     * Unpack the bundled kernel when the on-disk copy is missing or stale.
     * Safe to call repeatedly and from several places: the work is serialised
     * and a no-op once [isInstalled] is true.
     *
     * @return true when a usable kernel is present afterwards.
     */
    suspend fun ensureInstalled(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (isInstalled(context)) return@withContext true
        lock.withLock {
            if (isInstalled(context)) return@withContext true
            try {
                unpack(context)
                lastError = null
            } catch (t: Throwable) {
                Log.e(TAG, "Kernel unpack failed", t)
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
        isInstalled(context)
    }

    private fun unpack(context: Context) {
        val appContext = context.applicationContext
        val target = distDir(appContext)
        val staging = File(target.parentFile, "dist.staging")

        Log.i(TAG, "Unpacking cc-haha kernel from assets into ${target.absolutePath}")
        val started = System.currentTimeMillis()

        // Always start from a clean staging dir: a half-written tree from an
        // earlier interrupted run must never be mistaken for a good one.
        staging.deleteRecursively()
        if (!staging.mkdirs() && !staging.isDirectory) {
            error("cannot create ${staging.absolutePath}")
        }

        // AAPT2 rewrites `*.tar.gz` to `*.tar` and gunzips it at build time, so
        // the packaged asset is usually a plain tar. Sniff the gzip magic
        // instead of trusting the name: whichever form ships, this works.
        val assetStream = openAsset(appContext)
        java.io.BufferedInputStream(assetStream, 64 * 1024).use { raw ->
            raw.mark(4)
            val b0 = raw.read()
            val b1 = raw.read()
            raw.reset()
            val gzipped = b0 == 0x1f && b1 == 0x8b
            Log.i(TAG, "kernel asset gzip=${gzipped}")
            if (gzipped) {
                GZIPInputStream(raw, 64 * 1024).use { gz -> extractTar(gz, staging) }
            } else {
                extractTar(raw, staging)
            }
        }

        // The archive records mode 0755 for `bun`, but filesystems mounted
        // noexec or copied through some transports drop it; re-assert.
        val stagedBun = File(staging, BUN)
        if (!stagedBun.isFile) error("archive did not contain `$BUN`")
        if (!stagedBun.setExecutable(true, false) && !stagedBun.canExecute()) {
            error("cannot mark bun executable")
        }
        if (!File(staging, "$KERNEL_DIR/src/entrypoints/cli.tsx").isFile) {
            error("archive did not contain the kernel entrypoint")
        }

        File(staging, MARKER).writeText(expectedTag(appContext))

        // Swap in. Delete the old tree first so rename() never fails on a
        // non-empty target, then move staging into place.
        target.deleteRecursively()
        target.parentFile?.mkdirs()
        if (!staging.renameTo(target)) {
            // Different volume or a transient failure: fall back to a copy.
            staging.copyRecursively(target, overwrite = true)
            staging.deleteRecursively()
        }

        Log.i(
            TAG,
            "Kernel unpacked in ${System.currentTimeMillis() - started} ms: " +
                "${File(target, BUN).length()} B bun, kernel at ${File(target, KERNEL_DIR).absolutePath}"
        )
    }

    /** Open whichever archive form AAPT2 left in the APK. */
    private fun openAsset(context: Context): InputStream {
        val missing = ArrayList<String>()
        for (name in listOf(ASSET_GZ, ASSET_TAR)) {
            try {
                return context.assets.open(name)
            } catch (_: java.io.FileNotFoundException) {
                missing.add(name)
            }
        }
        error("kernel asset not found in APK (tried ${missing.joinToString()})")
    }

    // ── POSIX tar extraction ─────────────────────────────────────────────
    // Same format handling as RootfsManager.extractTar, kept separate so a
    // change here can never affect the Alpine rootfs install path.

    private fun extractTar(input: InputStream, targetDir: File) {
        val header = ByteArray(512)
        while (true) {
            if (readFully(input, header) < 512) break
            if (header.all { it == 0.toByte() }) break

            val name = field(header, 0, 100)
            val mode = field(header, 100, 8).trim().toIntOrNull(8) ?: 0
            val size = field(header, 124, 12).trim().toLongOrNull(8) ?: 0L
            val typeFlag = header[156].toInt().toChar()
            val linkName = field(header, 157, 100)
            val prefix = field(header, 345, 155)
            val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
            if (fullName.isEmpty()) break

            val outFile = File(targetDir, fullName)

            when (typeFlag) {
                '5', 'D' -> outFile.mkdirs()

                '2' -> {
                    outFile.parentFile?.mkdirs()
                    try {
                        java.nio.file.Files.createSymbolicLink(
                            outFile.toPath(),
                            java.nio.file.Paths.get(linkName),
                        )
                    } catch (_: Exception) {
                        // Symlinks are optional for the kernel (node_modules/.bin);
                        // losing one only costs a convenience shim.
                    }
                }

                '0', '\u0000' -> {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out ->
                        var remaining = size
                        val buf = ByteArray(64 * 1024)
                        while (remaining > 0) {
                            val want = minOf(buf.size.toLong(), remaining).toInt()
                            val n = input.read(buf, 0, want)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    if (mode and 0b001_001_001 != 0) outFile.setExecutable(true, false)
                    val remainder = (size % 512).toInt()
                    if (remainder != 0) skipFully(input, (512 - remainder).toLong())
                    continue
                }

                '1' -> {
                    outFile.parentFile?.mkdirs()
                    val linkTarget = File(targetDir, linkName)
                    if (linkTarget.isFile) linkTarget.copyTo(outFile, overwrite = true)
                }
            }

            if (typeFlag != '0' && typeFlag != '\u0000' && size > 0) {
                skipFully(input, (size + 511) / 512 * 512)
            }
        }
    }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        val end = minOf(offset + length, header.size)
        var actualEnd = offset
        for (i in offset until end) {
            if (header[i] == 0.toByte()) break
            actualEnd = i + 1
        }
        return String(header, offset, actualEnd - offset, Charsets.UTF_8)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) return offset
            offset += n
        }
        return offset
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) break
            remaining -= n
        }
    }
}
