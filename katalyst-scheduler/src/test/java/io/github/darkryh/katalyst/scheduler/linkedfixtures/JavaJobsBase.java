package io.github.darkryh.katalyst.scheduler.linkedfixtures;

import io.github.darkryh.katalyst.core.component.Service;
import io.github.darkryh.katalyst.scheduler.extension.SchedulerAccessorsKt;
import io.github.darkryh.katalyst.scheduler.job.SchedulerJobHandle;
import kotlin.Unit;

public abstract class JavaJobsBase implements Service {
    public final SchedulerJobHandle javaJob() {
        recordJavaJob();
        return SchedulerAccessorsKt.requireScheduler(this).jobs(builder -> Unit.INSTANCE);
    }

    protected abstract void recordJavaJob();
}
