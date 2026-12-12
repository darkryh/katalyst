package io.github.darkryh.katalyst.scheduler.lifecycle

import io.github.darkryh.katalyst.di.aot.AotMethodSites

/** Generated scheduler dispatch ABI, including the range recorded in the section. */
internal interface SchedulerMethodSites : AotMethodSites {
    val siteCount: Int
}
