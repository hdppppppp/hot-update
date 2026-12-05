package com.taotao.music.hotfix

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.security.MessageDigest
import java.util.zip.Adler32
import com.taotao.music.update.PatchActivationMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HotfixDownloadValidationTest {
    private val baselineFingerprint = "a".repeat(64)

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
            writePatch(file, "restart", "classes.dex" to validDex())

            validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            assertThrows(IOException::class.java) { validatePatchEngine(file, PatchActivationMode.IMMEDIATE) }

            writePatch(file, null, "classes.dex" to byteArrayOf(1))
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }
            validatePatchEngine(file, PatchActivationMode.IMMEDIATE)
        } finally {
            file.delete()
        }
    }

    @Test
    fun restartPackageMustContainDexAndRejectsEmptyOrMalformedDex() {
        val file = File.createTempFile("restart-patch", ".apk")
        try {
            writePatch(file, "restart")
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }

            writePatch(file, "restart", "classes.dex" to byteArrayOf())
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }

            val malformed = validDex().also { it[0] = 'x'.code.toByte() }
            writePatch(file, "restart", "classes.dex" to malformed)
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun markedPatchVerifiesDexSignatureChecksumAndContinuousMultidexEntries() {
        val file = File.createTempFile("restart-patch", ".apk")
        try {
            writePatch(file, "restart", "classes.dex" to validDex(), "classes2.dex" to validDex())
            validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }

            val corruptSignature = validDex().also { dex ->
                dex[12] = (dex[12].toInt() xor 0x1).toByte()
                val checksum = Adler32().apply { update(dex, 12, dex.size - 12) }.value
                putDexUInt(dex, 8, checksum)
            }
            writePatch(file, "restart", "classes.dex" to corruptSignature)
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }

            val corruptChecksum = validDex().also { it[8] = (it[8].toInt() xor 0x1).toByte() }
            writePatch(file, "restart", "classes.dex" to corruptChecksum)
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }

            writePatch(file, "restart", "classes.dex" to validDex(), "classes3.dex" to validDex())
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }

            writePatch(file, "restart", "classes.dex" to validDex(),
                "classes999999999999999999.dex" to validDex())
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun restartPatchRequiresAndMatchesExactBaseDexFingerprint() {
        val file = File.createTempFile("restart-patch", ".apk")
        try {
            writePatch(file, "restart", "classes.dex" to validDex())
            validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART)
            }
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { "b".repeat(64) }
            }

            writePatch(file, "restart", "classes.dex" to validDex(), baselineFingerprint = null)
            assertThrows(IOException::class.java) {
                validatePatchEngine(file, PatchActivationMode.RESTART) { baselineFingerprint }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun dexFingerprintIsSplitOrderIndependentAndDetectsDifferentBaseCode() {
        val root = kotlin.io.path.createTempDirectory("dex-fingerprint").toFile()
        val base = File(root, "base.apk")
        val split = File(root, "split.apk")
        try {
            writeApk(base, "classes.dex" to validDex())
            writeApk(split, "classes.dex" to validDex("Lcom/example/Helper;"))
            val original = dexFingerprintOfApks(listOf(base, split))
            assertEquals(original, dexFingerprintOfApks(listOf(split, base)))
            assertEquals(original, dexFingerprintOfApks(listOf(base, split, base)))

            writeApk(split, "classes.dex" to validDex("Lcom/example/ChangedHelper;"))
            assertNotEquals(original, dexFingerprintOfApks(listOf(base, split)))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writePatch(
        file: File,
        engine: String?,
        vararg dexFiles: Pair<String, ByteArray>,
        baselineFingerprint: String? = if (engine == "restart") "a".repeat(64) else null,
    ) {
        ZipOutputStream(file.outputStream()).use { zip ->
            dexFiles.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
            if (engine != null) {
                zip.putNextEntry(ZipEntry("META-INF/hotupdate-engine"))
                zip.write("$engine\n".toByteArray())
                zip.closeEntry()
            }
            if (baselineFingerprint != null) {
                zip.putNextEntry(ZipEntry("META-INF/hotupdate-base-dex-sha256"))
                zip.write("$baselineFingerprint\n".toByteArray())
                zip.closeEntry()
            }
        }
    }

    /** Minimal one-class DEX fixture with internally consistent sections, signature and checksum. */
    private fun writeApk(file: File, vararg dexFiles: Pair<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            dexFiles.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun validDex(classDescriptor: String = "Lcom/example/Foo;"): ByteArray {
        val headerSize = 0x70
        val stringIdsOffset = headerSize
        val typeIdsOffset = stringIdsOffset + 2 * 4
        val classDefsOffset = typeIdsOffset + 2 * 4
        val dataOffset = classDefsOffset + 32
        val strings = listOf(classDescriptor, "Ljava/lang/Object;")
        val encodedStrings = strings.map { value ->
            byteArrayOf(value.length.toByte()) + value.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        }
        val stringOffsets = IntArray(strings.size)
        var cursor = dataOffset
        encodedStrings.forEachIndexed { index, data ->
            stringOffsets[index] = cursor
            cursor += data.size
        }
        val mapOffset = (cursor + 3) and -4
        val mapItems = listOf(
            Triple(0x0000, 1, 0), // header_item
            Triple(0x0001, strings.size, stringIdsOffset),
            Triple(0x0002, strings.size, typeIdsOffset),
            Triple(0x0006, 1, classDefsOffset),
            Triple(0x1000, 1, mapOffset), // map_list
            Triple(0x2002, strings.size, dataOffset), // string_data_item
        )
        val dex = ByteArray(mapOffset + 4 + mapItems.size * 12)
        byteArrayOf(
            'd'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte(),
            '0'.code.toByte(), '3'.code.toByte(), '5'.code.toByte(), 0,
        ).copyInto(dex)
        putDexUInt(dex, 32, dex.size.toLong())
        putDexUInt(dex, 36, headerSize.toLong())
        putDexUInt(dex, 40, 0x12345678)
        putDexUInt(dex, 52, mapOffset.toLong())
        putDexUInt(dex, 56, strings.size.toLong())
        putDexUInt(dex, 60, stringIdsOffset.toLong())
        putDexUInt(dex, 64, strings.size.toLong())
        putDexUInt(dex, 68, typeIdsOffset.toLong())
        putDexUInt(dex, 96, 1) // non-empty class_defs section
        putDexUInt(dex, 100, classDefsOffset.toLong())
        putDexUInt(dex, 104, (dex.size - dataOffset).toLong())
        putDexUInt(dex, 108, dataOffset.toLong())
        stringOffsets.forEachIndexed { index, offset -> putDexUInt(dex, stringIdsOffset + index * 4, offset.toLong()) }
        putDexUInt(dex, typeIdsOffset, 0) // Lcom/example/Foo;
        putDexUInt(dex, typeIdsOffset + 4, 1) // Ljava/lang/Object;
        putDexUInt(dex, classDefsOffset, 0) // class_idx
        putDexUInt(dex, classDefsOffset + 4, 1) // public
        putDexUInt(dex, classDefsOffset + 8, 1) // superclass_idx
        putDexUInt(dex, classDefsOffset + 16, 0xffff_ffffL) // source_file_idx = NO_INDEX
        cursor = dataOffset
        encodedStrings.forEach { data ->
            data.copyInto(dex, cursor)
            cursor += data.size
        }
        putDexUInt(dex, mapOffset, mapItems.size.toLong())
        mapItems.forEachIndexed { index, (type, count, offset) ->
            val itemOffset = mapOffset + 4 + index * 12
            putDexUShort(dex, itemOffset, type)
            putDexUInt(dex, itemOffset + 4, count.toLong())
            putDexUInt(dex, itemOffset + 8, offset.toLong())
        }
        MessageDigest.getInstance("SHA-1").digest(dex.copyOfRange(32, dex.size)).copyInto(dex, 12)
        putDexUInt(dex, 8, Adler32().apply { update(dex, 12, dex.size - 12) }.value)
        return dex
    }

    private fun putDexUShort(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    private fun putDexUInt(bytes: ByteArray, offset: Int, value: Long) {
        repeat(4) { index -> bytes[offset + index] = (value ushr (index * 8)).toByte() }
    }
}
