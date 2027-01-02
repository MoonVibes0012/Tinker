package com.tinker.app.data.inject

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Rev G.1 — tes JVM [HookRuleStore]: berkas `modmenu_hookrules_<pkg>.json` per target. */
@OptIn(ExperimentalCoroutinesApi::class)
class HookRuleStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store() = HookRuleStore(tmp.root, UnconfinedTestDispatcher())

    @Test fun file_name_matches_contract() {
        val s = store()
        assertEquals("modmenu_hookrules_com.tinker.app.json", s.fileFor("com.tinker.app").name)
        assertEquals("modmenu_hookrules_com.other.app.json", s.fileFor("com.other.app").name)
        // path traversal / karakter aneh disanitasi.
        assertFalse(s.fileFor("../../etc/passwd").name.contains("/"))
        assertEquals("modmenu_hookrules_unknown.json", s.fileFor("  ").name)
    }

    @Test fun save_then_load_roundtrips_rules() = runTest {
        val s = store()
        val rules = SelfDemoPreset.rules()
        s.save("com.tinker.app", rules)
        val file = s.fileFor("com.tinker.app")
        assertTrue(file.isFile)
        assertEquals(rules, s.load("com.tinker.app"))
        val text = file.readText()
        assertTrue(text.contains("\"rules\""))
        assertTrue(text.contains("resolveFastLogMonoDp"))
    }

    @Test fun rules_are_isolated_per_target() = runTest {
        val s = store()
        s.save("com.tinker.app", SelfDemoPreset.rules())
        s.save("com.other.app", listOf(SelfDemoPreset.rules()[0].copy(id = "rule_1", member = "other")))
        assertEquals(2, s.load("com.tinker.app").size)
        assertEquals("other", s.load("com.other.app").single().member)
        assertEquals(emptyList<HookRule>(), s.load("com.tidak.ada"))
    }

    @Test fun save_empty_clears_rules_and_corrupt_file_reads_empty() = runTest {
        val s = store()
        s.save("com.tinker.app", SelfDemoPreset.rules())
        s.save("com.tinker.app", emptyList())
        assertEquals(emptyList<HookRule>(), s.load("com.tinker.app"))
        s.fileFor("com.tinker.app").writeText("{rusak banget")
        assertEquals(emptyList<HookRule>(), s.load("com.tinker.app"))
    }

    @Test fun save_truncates_to_max_rules() = runTest {
        val s = store()
        val many = (1..(HookRules.MAX_RULES + 5)).map {
            HookRule("rule_$it", HookRuleKind.METHOD_RETURN, "com.foo.Bar", "m$it", HookValue.IntValue(it), "x")
        }
        val saved = s.save("com.tinker.app", many)
        assertEquals(HookRules.MAX_RULES, saved.size)
        assertEquals(HookRules.MAX_RULES, s.load("com.tinker.app").size)
    }
}
