package com.taotao.hotfix

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class HotfixKeepRulesTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `custom packages keep all members descriptor types and runtime without global flags`() {
        val rules = renderHotfixKeepRules(listOf("com/example/data/", "com/example/player/", "com/example/data/"), true)
        assertTrue(rules.contains("-keep,includedescriptorclasses class com.example.data.** { *; }"))
        assertTrue(rules.contains("-keep,includedescriptorclasses class com.example.player.** { *; }"))
        assertTrue(rules.contains("-keep,includedescriptorclasses class com.taotao.music.hotfix.** { *; }"))
        assertEquals(1, rules.lineSequence().count { it.contains("class com.example.data.**") })
        assertFalse(rules.contains("-dontobfuscate"))
        assertFalse(rules.contains("-dontoptimize"))
    }

    @Test
    fun `prefix without final slash keeps the instrumentation startsWith boundary`() {
        assertTrue(renderHotfixKeepRules(listOf("com/example/data"), true)
            .contains("class com.example.data** { *; }"))
    }

    @Test
    fun `disabled hotfix emits no keep rules even when configuration would otherwise be invalid`() {
        assertEquals("", renderHotfixKeepRules(listOf(""), false))
    }

    @Test
    fun `invalid prefixes cannot inject or broaden proguard rules`() {
        for (prefix in listOf("", "com.example.data", "com/example/**", "com/example/\n-dontobfuscate", "/com/example/")) {
            assertThrows(IllegalArgumentException::class.java) { renderHotfixKeepRules(listOf(prefix), true) }
        }
    }

    @Test
    fun `generation task writes current rules and clears stale output when disabled`() {
        val project = ProjectBuilder.builder().withProjectDir(directory).build()
        val task = project.tasks.create("generateRules", GenerateHotfixKeepRules::class.java)
        task.includedPackages.set(listOf("com/example/data/"))
        task.hotfixEnabled.set(true)
        val output = File(directory, "generated/rules.pro")
        task.outputFile.set(output)
        task.generate()
        assertTrue(output.readText().contains("class com.example.data.**"))
        task.hotfixEnabled.set(false)
        task.generate()
        assertEquals("", output.readText())
    }
}
