package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.RuleRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("VisionClick", appName)
    }

    @Test
    fun `rule repository seeds defaults and supports crud`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = RuleRepository.getInstance(context)
        repo.resetToDefaultPresets()

        val initial = repo.getRules()
        assertEquals(2, initial.size)
        assertEquals("Поражение", initial[0].triggerText)
        assertEquals("Повтор", initial[0].actionText)
        assertEquals("Победа", initial[1].triggerText)
        assertEquals("Продолжить", initial[1].actionText)

        val added = repo.addRule("Реклама", "Закрыть", "X", 1500L)
        assertEquals(3, repo.getRules().size)
        assertTrue(added.isEnabled)

        repo.toggleRule(added.id, false)
        assertFalse(repo.getRules().first { it.id == added.id }.isEnabled)

        repo.deleteRule(added.id)
        assertEquals(2, repo.getRules().size)
    }

    @Test
    fun `rule repository persists template rules with threshold and originRect and deletes cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = RuleRepository.getInstance(context)
        repo.resetToDefaultPresets()

        val templatesDir = java.io.File(context.filesDir, "templates").apply { mkdirs() }
        val dummyTemplate = java.io.File(templatesDir, "tpl_test.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val expectedOrigin = android.graphics.RectF(0.25f, 0.70f, 0.65f, 0.82f)

        val templateRule =
            repo.addTemplateRule(
                name = "Кнопка Повтор",
                templatePath = dummyTemplate.absolutePath,
                cooldownMs = 2500L,
                originRect = expectedOrigin,
            )

        val stored = repo.getRules().first { it.id == templateRule.id }
        assertTrue(stored.isTemplateRule)
        assertEquals(dummyTemplate.absolutePath, stored.templatePath)
        assertEquals(0.74f, stored.matchThreshold, 0.001f)
        assertTrue(stored.originRect != null)
        assertEquals(0.25f, stored.originRect!!.left, 0.001f)
        assertEquals(0.70f, stored.originRect!!.top, 0.001f)
        assertEquals(0.65f, stored.originRect!!.right, 0.001f)
        assertEquals(0.82f, stored.originRect!!.bottom, 0.001f)

        repo.updateRuleThreshold(templateRule.id, 0.99f)
        assertEquals(0.95f, repo.getRules().first { it.id == templateRule.id }.matchThreshold, 0.001f)

        repo.updateRuleThreshold(templateRule.id, 0.30f)
        assertEquals(0.50f, repo.getRules().first { it.id == templateRule.id }.matchThreshold, 0.001f)

        repo.deleteRule(templateRule.id)
        assertFalse(dummyTemplate.exists())
        assertEquals(2, repo.getRules().size)
    }

    @Test
    fun `tessDataManager checks filesDir tessdata rus traineddata validity`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelFile = com.example.vision.TessDataManager.getRussianModelFile(context)
        if (modelFile.exists()) modelFile.delete()

        assertEquals(
            java.io.File(context.filesDir, "tessdata/rus.traineddata").absolutePath,
            modelFile.absolutePath,
        )
        assertFalse(com.example.vision.TessDataManager.isRussianModelReady(context))

        modelFile.parentFile?.mkdirs()
        modelFile.writeBytes(ByteArray(600 * 1024))
        assertTrue(com.example.vision.TessDataManager.isRussianModelReady(context))

        modelFile.delete()
    }
}
