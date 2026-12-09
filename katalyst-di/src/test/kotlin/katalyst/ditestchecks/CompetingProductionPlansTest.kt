package katalyst.ditestchecks

import io.github.darkryh.katalyst.di.aot.LoadedPlan
import io.github.darkryh.katalyst.discovery.model.ClasspathSeal
import io.github.darkryh.katalyst.discovery.model.DiscoveryRules
import io.github.darkryh.katalyst.discovery.model.PlanData
import io.github.darkryh.katalyst.discovery.model.PlanFormat
import java.io.DataOutputStream
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.Collections
import java.util.Enumeration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** A launch has one production plan; plans of tests ahead of it are legitimate, a second production plan is not. */
class CompetingProductionPlansTest {
    private val root: File = Files.createTempDirectory("katalyst-plans").toFile().also(File::deleteOnExit)

    private fun plan(name: String, testPlan: Boolean, garbage: Boolean = false): URL {
        val file = File(root, "$name/${PlanFormat.RESOURCE}").also { it.parentFile.mkdirs() }
        if (garbage) {
            file.writeBytes(byteArrayOf(1, 2, 3))
        } else {
            val data = PlanData(
                roots = if (testPlan) emptyList() else listOf("app"), javaVersion = 21, classpath = ClasspathSeal("a", emptyList()),
                categories = DiscoveryRules.categories.associate { it.id to emptyList() },
                components = emptyList(), order = emptyList(), tables = emptyList(), configs = emptyList(), routes = emptyList(),
                mainClass = if (testPlan) null else "app.Main", testPlan = testPlan,
            )
            DataOutputStream(file.outputStream()).use { PlanFormat.write(it, data) }
        }
        return file.toURI().toURL()
    }

    private fun loader(vararg plans: URL) = object : ClassLoader(null) {
        override fun getResources(name: String): Enumeration<URL> = Collections.enumeration(plans.toList())
    }

    private fun check(vararg plans: URL) = LoadedPlan.rejectCompetingProductionPlans(loader(*plans), plans.first())

    @Test
    fun `a single plan resource is accepted`() = check(plan("only", testPlan = false))

    @Test
    fun `a test plan ahead of the production plan is accepted`() =
        check(plan("tests", testPlan = true), plan("app", testPlan = false))

    @Test
    fun `an unreadable additional plan does not count as production`() =
        check(plan("app", testPlan = false), plan("junk", testPlan = false, garbage = true))

    @Test
    fun `two production plans fail naming both origins`() {
        val first = plan("first", testPlan = false)
        val second = plan("second", testPlan = false)
        val message = assertFailsWith<IllegalStateException> { check(first, second) }.message.orEmpty()
        assertContains(message, "more than one production plan")
        assertContains(message, File(root, "first").path)
        assertContains(message, File(root, "second").path)
    }

    @Test
    fun `a test plan does not hide two production plans behind it`() {
        val message = assertFailsWith<IllegalStateException> {
            check(plan("tests", testPlan = true), plan("one", testPlan = false), plan("two", testPlan = false))
        }.message.orEmpty()
        assertContains(message, File(root, "one").path)
        assertContains(message, File(root, "two").path)
    }
}
