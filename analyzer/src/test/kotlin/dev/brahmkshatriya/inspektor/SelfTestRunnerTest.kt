package dev.brahmkshatriya.inspektor

import kotlin.test.Test
import kotlin.test.assertTrue

class SelfTestRunnerTest {
    @Test
    fun allBaselineAnalyzerRulesTriggerOnFixtures() {
        assertTrue(runAnalyzerSelfTest(), "Analyzer self-test failed to trigger all required baseline rules")
    }
}
