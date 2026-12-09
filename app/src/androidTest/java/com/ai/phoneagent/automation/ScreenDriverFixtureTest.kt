package com.ai.phoneagent.automation

import android.app.ActivityOptions
import android.content.Intent
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.phoneagent.AutomationLiveNotification
import com.ai.phoneagent.AutomationOverlay
import com.ai.phoneagent.PhoneAgentAccessibilityService
import com.ai.phoneagent.ShizukuBridge
import com.ai.phoneagent.VirtualDisplayController
import com.ai.phoneagent.UiAutomationAgent
import com.ai.phoneagent.core.automation.AutomationModel
import com.ai.phoneagent.core.automation.AndroidScreenDriver
import com.ai.phoneagent.core.automation.DispatchResult
import com.ai.phoneagent.core.automation.ScreenMode
import com.ai.phoneagent.core.cache.ScreenshotManager
import com.ai.phoneagent.core.cache.ScreenshotOverlayGuard
import com.ai.phoneagent.core.config.AgentConfiguration
import com.ai.phoneagent.core.executor.ActionExecutor
import com.ai.phoneagent.core.parser.ActionParser
import com.ai.phoneagent.core.tools.AppPackageManager
import com.ai.phoneagent.core.tools.extended.ExtendedAppMapping
import com.ai.phoneagent.ui.UIAutomationProgressOverlay
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenDriverFixtureTest {
    @Test fun oneInputUpdatesFixtureAndAnOldObservationCannotDispatchAgain(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val clicks = AtomicInteger()
        val shizukuMain = InstrumentationRegistry.getArguments().getString("shizukuMain") == "true"
        if (shizukuMain) {
            assertTrue("Shizuku binder or permission unavailable", withTimeoutOrNull(8_000) {
                while (!ShizukuBridge.pingBinder() || !ShizukuBridge.hasPermission()) delay(100)
                true
            } == true)
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                repeat(6) { index ->
                    content.addView(Button(activity).apply {
                        isAllCaps = false
                        text = "Fixture target $index"
                        setOnClickListener {
                            clicks.incrementAndGet()
                            text = if (text.toString().contains("completed")) "Fixture target $index" else "Fixture completed $index"
                        }
                    }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                activity.setContentView(content)
            }
            val service = requireNotNull(withTimeoutOrNull(8_000) {
                var connected = PhoneAgentAccessibilityService.instance
                while (connected == null) {
                    delay(50)
                    connected = PhoneAgentAccessibilityService.instance
                }
                connected
            }) { "Aries accessibility service did not connect" }
            val config = AgentConfiguration.DEFAULT.copy(useShizukuInteraction = shizukuMain)
            val screenMode = if (shizukuMain) ScreenMode.SHIZUKU else ScreenMode.ACCESSIBILITY
            val overlay = AutomationOverlay(AutomationLiveNotification(context))
            val executor = ActionExecutor(context, config, overlay, AppPackageManager(ExtendedAppMapping()))
            val driver = AndroidScreenDriver(
                context, service, screenMode, config,
                ScreenshotManager(config, ScreenshotOverlayGuard(overlay, UIAutomationProgressOverlay(context))),
                executor,
                "fixture", SystemClock.elapsedRealtime(), { android.util.Log.i("AriesScreenFixture", it) },
            )
            assertTrue(driver.prepare())
            try {
                val initial = requireNotNull(withTimeoutOrNull(8_000) {
                    var observation = driver.observe()
                    while (observation.snapshot?.elements?.none { it.label.contains("Fixture target 1", ignoreCase = true) } != false) {
                        delay(100)
                        observation = driver.observe()
                    }
                    observation
                }) { "Fixture controls were not visible in the screen driver" }
                val element = requireNotNull(initial.snapshot).elements.first { it.label.contains("Fixture target 1", ignoreCase = true) }
                val action = ActionParser().parse("do(action=\"Tap\", id=\"${element.id}\", desc=\"Fixture\")")
                assertEquals(DispatchResult.DISPATCHED, driver.execute(action, initial) { true })
                assertEquals(1, clicks.get())
                assertEquals(DispatchResult.STALE, driver.execute(action, initial) { true })
                assertEquals(1, clicks.get())
                val final = driver.observe()
                assertTrue(requireNotNull(final.snapshot).elements.any { it.label.contains("Fixture completed 1", ignoreCase = true) })

                val legacyTimes = mutableListOf<Long>()
                val driverTimes = mutableListOf<Long>()
                assertEquals(DispatchResult.DISPATCHED, driver.execute(action, final) { true })
                for (index in 1..5) {
                    val before = driver.observe()
                    val id = requireNotNull(before.snapshot).elements.first { it.label.contains("Fixture target $index", ignoreCase = true) }.id
                    val fixedReply = ActionParser().parse("do(action=\"Tap\", id=\"$id\", desc=\"Fixture\")")
                    val startedAt = SystemClock.elapsedRealtime()
                    // Reproduce the former loop around the legacy dispatcher for this fixture.
                    assertTrue(executor.execute(fixedReply, service, before.snapshot, "", before.width, before.height, {}))
                    delay(config.stepDelayMs + config.tapActionDelayMs)
                    service.dumpUiTreeWithRetry(maxNodes = config.uiTreeMaxNodes)
                    val afterLegacy = driver.observe()
                    legacyTimes += SystemClock.elapsedRealtime() - startedAt
                    assertTrue(requireNotNull(afterLegacy.snapshot).elements.any { it.label.contains("Fixture completed $index", ignoreCase = true) })

                    val driverStart = SystemClock.elapsedRealtime()
                    assertEquals(DispatchResult.DISPATCHED, driver.execute(fixedReply, afterLegacy) { true })
                    assertTrue(requireNotNull(driver.observe().snapshot).elements.any { it.label.contains("Fixture target $index", ignoreCase = true) })
                    driverTimes += SystemClock.elapsedRealtime() - driverStart
                }
                assertEquals(12, clicks.get())
                android.util.Log.i("AriesScreenFixture", "legacyMs=$legacyTimes driverMs=$driverTimes")

                // Use the production loop and a fixed model reply. Verify the fixture independently of finish().
                val activeScreen = driver.observe().snapshot ?: error("Fixture snapshot missing")
                val targetId = activeScreen.elements.first { it.fullText.contains("Fixture target 1", ignoreCase = true) }.id
                val modelCalls = AtomicInteger()
                val appServices = org.koin.core.context.GlobalContext.get()
                val agent = UiAutomationAgent(
                    appContext = context,
                    config = config,
                    automationOverlay = overlay,
                    appPackageManager = appServices.get(),
                    screenshotOverlayGuard = appServices.get(),
                    promptTemplates = appServices.get(),
                    localMnnInferenceEngine = appServices.get(),
                    modelScopeModelDownloader = appServices.get(),
                    virtualScreenPreviewOverlay = appServices.get(),
                    modelOverride = AutomationModel {
                        if (modelCalls.incrementAndGet() == 1) "do(action=\"Tap\", id=\"$targetId\", desc=\"Fixture\")"
                        else "finish(message=\"Fixture done\")"
                    },
                )
                val result = agent.run(
                    "", "", "fixture-model", task = "Click the fixture button", runId = "agent-fixture",
                    startedAt = SystemClock.elapsedRealtime(), useLocalModel = false, service = service,
                    onLog = { android.util.Log.i("AriesScreenFixture", it) },
                )
                assertTrue(result.modelReportedCompletion)
                assertEquals(2, modelCalls.get())
                assertEquals(13, clicks.get())

                lateinit var field: EditText
                scenario.onActivity { activity ->
                    field = EditText(activity).apply {
                        hint = "Fixture input"
                        showSoftInputOnFocus = false
                    }
                    activity.setContentView(field)
                    field.requestFocus()
                }
                val editObservation = requireNotNull(withTimeoutOrNull(5_000) {
                    var observed = driver.observe()
                    while (observed.target?.inputFocused != true) {
                        delay(100)
                        observed = driver.observe()
                    }
                    observed
                }) { "Fixture input did not acquire focus" }
                val type = ActionParser().parse("do(action=\"Type\", text=\"Aries 测试\", desc=\"填写夹具\")")
                assertEquals(DispatchResult.DISPATCHED, driver.execute(type, editObservation) { true })
                scenario.onActivity { assertEquals("Aries 测试", field.text.toString()) }
            } finally {
                driver.close()
            }
        }
    }

    @Test fun virtualInputStaysOnItsDisplay(): Unit = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("virtual") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val receivedBinder = withTimeoutOrNull(8_000) {
            while (!ShizukuBridge.pingBinder()) delay(100)
            true
        }
        assertTrue("Shizuku binder unavailable", receivedBinder == true)
        if (!ShizukuBridge.hasPermission()) ShizukuBridge.requestPermission(314)
        val authorized = withTimeoutOrNull(30_000) {
            while (!ShizukuBridge.hasPermission()) delay(100)
            true
        }
        assertTrue("Shizuku permission not granted", authorized == true)
        val service = requireNotNull(withTimeoutOrNull(5_000) {
            var connected = PhoneAgentAccessibilityService.instance
            while (connected == null) {
                delay(50)
                connected = PhoneAgentAccessibilityService.instance
            }
            connected
        })
        val config = AgentConfiguration.DEFAULT.copy(useBackgroundVirtualDisplay = true, useShizukuInteraction = true)
        val overlay = AutomationOverlay(AutomationLiveNotification(context))
        val driver = AndroidScreenDriver(context, service, ScreenMode.VIRTUAL, config,
            ScreenshotManager(config, ScreenshotOverlayGuard(overlay, UIAutomationProgressOverlay(context))),
            ActionExecutor(context, config, overlay, AppPackageManager(ExtendedAppMapping())),
            "virtual-fixture", SystemClock.elapsedRealtime(), { android.util.Log.i("AriesScreenFixture", it) })
        assertTrue("Could not start virtual display", driver.prepare())
        try {
            val displayId = requireNotNull(VirtualDisplayController.getDisplayId())
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
            val clicks = AtomicInteger()
            val point = IntArray(2)
            val intent = Intent(context, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<ComponentActivity>(intent, options).use { scenario ->
                lateinit var button: Button
                scenario.onActivity { activity ->
                    button = Button(activity).apply {
                        text = "Virtual fixture"
                        setOnClickListener { clicks.incrementAndGet() }
                    }
                    activity.setContentView(button)
                }
                val observation = requireNotNull(withTimeoutOrNull(8_000) {
                    var observed = driver.observe()
                    while (observed.target?.packageName != context.packageName || observed.image == null) {
                        delay(100)
                        observed = driver.observe()
                    }
                    observed
                }) { "The virtual display did not expose a scoped window and image" }
                scenario.onActivity {
                    button.getLocationOnScreen(point)
                    point[0] += button.width / 2
                    point[1] += button.height / 2
                }
                val x = (point[0] * 1000 / observation.width).coerceIn(0, 999)
                val y = (point[1] * 1000 / observation.height).coerceIn(0, 999)
                val action = ActionParser().parse("do(action=\"Tap\", element=[$x,$y], desc=\"Fixture\")")
                val mainWindowBeforeInput = service.targetRoot(0)?.windowId
                assertEquals(DispatchResult.DISPATCHED, driver.execute(action, observation) { true })
                assertEquals(1, clicks.get())
                assertEquals(mainWindowBeforeInput, service.targetRoot(0)?.windowId)
            }
        } finally {
            driver.close()
        }
    }

}
