package org.evensteven.voicemail.testkit

import org.junit.Assert.fail
import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** An expected failure: the test states the right behaviour, which the code does not have yet. */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class KnownBug(val reason: String)

/**
 * A [KnownBug] test passes while its assertion fails, and fails once the behaviour is right, so the
 * mark is removed with the fix. Only assertion errors count: a crash in the test is still a failure.
 */
class KnownBugRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement {
        val bug = description.getAnnotation(KnownBug::class.java) ?: return base
        return object : Statement() {
            override fun evaluate() {
                try {
                    base.evaluate()
                } catch (e: AssumptionViolatedException) {
                    throw e
                } catch (e: AssertionError) {
                    println("KNOWN BUG still present (${description.methodName}): ${bug.reason} [${e.message?.take(160)}]")
                    return
                }
                fail("this known bug seems fixed, remove @KnownBug: ${bug.reason}")
            }
        }
    }
}
