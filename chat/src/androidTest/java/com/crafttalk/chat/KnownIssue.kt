package com.crafttalk.chat

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue

/** Run the failing contracts with -Pandroid.testInstrumentationRunnerArguments.includeKnownIssues=true. */
internal fun requireKnownIssueRun(reason: String) {
    assumeTrue(reason, InstrumentationRegistry.getArguments().getString("includeKnownIssues") == "true")
}
