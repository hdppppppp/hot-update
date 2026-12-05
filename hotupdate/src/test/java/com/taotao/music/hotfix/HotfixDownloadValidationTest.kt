package com.taotao.music.hotfix

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.taotao.music.update.PatchActivationMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HotfixDownloadValidationTest {
    @Test
    fun boundedCopyAcceptsExactDeclaredSize() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val output = ByteArrayOutputStream()

        val copied = copyPatchPayload(ByteArrayInputStream(payload), output, expectedSize = 4, maxSize = 8)

        assertEquals(4L, copied)
        assertArrayEquals(payload, output.toByteArray())
    }

    @Test
    fun boundedCopyRejectsUnknownLengthStreamOverLimit() {
        val output = ByteArrayOutputStream()

        assertThrows(IOException::class.java) {
            copyPatchPayload(ByteArrayInputStream(ByteArray(9)), output, expectedSize = 0, maxSize = 8)
        }
    }

    @Test
    fun boundedCopyRejectsDeclaredLengthMismatch() {
        assertThrows(IOException::class.java) {
            copyPatchPayload(ByteArrayInputStream(ByteArray(3)), ByteArrayOutputStream(), expectedSize = 4, maxSize = 8)
        }
    }

    @Test
    fun boundedCopyRejectsOversizedDeclaredLengthBeforeReading() {
        assertThrows(IOException::class.java) {
            copyPatchPayload(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), expectedSize = 9, maxSize = 8)
        }
    }

    @Test
    fun redirectCanStayOnHttpsButCannotDowngrade() {
        val current = URL("https://updates.example.com/patch")

        assertEquals(URL("https://cdn.example.com/file"), resolvePatchRedirect(current, "https://cdn.example.com/file", 0))
        assertThrows(IOException::class.java) { resolvePatchRedirect(current, "http://cdn.example.com/file", 0) }
    }

    @Test
    fun redirectChainIsBoundedAndRequiresLocation() {
        val current = URL("https://updates.example.com/patch")

        assertThrows(IOException::class.java) { resolvePatchRedirect(current, "/next", 5) }
        assertThrows(IOException::class.java) { resolvePatchRedirect(current, null, 0) }
    }

    @Test
    fun restartModeRequiresMatchingPackageMarker() {
        val file = File.createTempFile("restart-patch", ".apk")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex")); zip.write(byteArrayOf(1)); zip.closeEntry()
                zip.putNextEntry(ZipEntry("META-INF/hotupdate-engine")); zip.write("restart\n".toByteArray()); zip.closeEntry()
            }

            validatePatchEngine(file, PatchActivationMode.RESTART)
            assertThrows(IOException::class.java) { validatePatchEngine(file, PatchActivationMode.IMMEDIATE) }

            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex")); zip.write(byteArrayOf(1)); zip.closeEntry()
            }
            assertThrows(IOException::class.java) { validatePatchEngine(file, PatchActivationMode.RESTART) }
            validatePatchEngine(file, PatchActivationMode.IMMEDIATE)
        } finally {
            file.delete()
        }
    }
}
