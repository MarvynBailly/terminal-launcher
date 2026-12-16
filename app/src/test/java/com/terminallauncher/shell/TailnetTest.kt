package com.terminallauncher.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class DialRecorder : Remote {
    val opened = ArrayList<Target>()
    lateinit var events: LinkEvents
    override fun publicKey(): String? = null
    override fun open(target: Target, columns: Int, rows: Int, knownKey: String?, events: LinkEvents, full: Boolean, command: String?): Link {
        opened += target
        this.events = events
        return object : Link {
            override fun trust(yes: Boolean) = Unit
            override fun answer(text: String?) = Unit
            override fun send(text: String) = Unit
            override fun press(key: RemoteKey) = Unit
            override fun close() = Unit
        }
    }
}

class TailnetTest {
    private val phone = FakePhone()
    private val store = FakeStore()
    private val remote = DialRecorder()
    private var time = 1_795_000_000_000L

    private fun shell() = Shell(phone, store, FakeVault(), remote) { time }.also { it.start() }
    private fun Shell.rows(): List<String> = lines.map { line ->
        if (line is TextLine) line.spans.joinToString("") { it.text } else "<$line>"
    }
    private fun Shell.text() = rows().joinToString("\n")

    private val down = Tailnet(installed = true, up = false)
    private val up = Tailnet(installed = true, up = true, address = "100.101.102.103")

    @Test fun withoutTheAppThereIsNothingToTurnOn() {
        val s = shell()
        s.submit("tailscale up")
        assertEquals("tailscale: the Tailscale app is not on this phone", s.rows().last())
        assertTrue(phone.tailscaleAsked.isEmpty())
        assertFalse("and the login summary says nothing of it", s.text().contains("tailnet"))
    }

    @Test fun theStatusSaysWhetherItIsUpAndOffersTheOtherWay() {
        phone.tailnet = down
        val s = shell()
        s.submit("tailscale")
        val line = s.lines.filterIsInstance<TextLine>().first { it.spans.first().text == "tailnet down" }
        assertEquals("tailscale up", line.spans.last().run)

        phone.tailnet = up
        s.submit("tailnet")
        assertTrue(s.text().contains("tailnet up · this phone is 100.101.102.103"))
        assertTrue(s.lines.filterIsInstance<TextLine>().any { it.spans.first().run == "tailscale down" })
    }

    @Test fun upAsksTailscaleAndWaitsToSeeIt() {
        phone.tailnet = down
        val s = shell()
        s.submit("tailscale up")
        assertEquals(listOf(true), phone.tailscaleAsked)
        assertNull("the prompt waits", s.prompt)
        assertEquals(listOf("cancel"), s.candidates("")!!.items.map { it.text })

        time += 1000
        s.tick()
        assertNull(s.prompt)

        phone.tailnet = up
        time += 1000
        s.tick()
        assertEquals(PromptKind.SHELL, s.prompt!!.kind)
        assertEquals("tailnet up · this phone is 100.101.102.103", s.rows().last())
        assertFalse("the note about waiting is gone", s.text().contains("connecting to the tailnet"))
    }

    @Test fun whenTailscaleDoesNotAnswerItsAppIsOffered() {
        phone.tailnet = down
        val s = shell()
        s.submit("tailscale up")
        time += 9000
        s.tick()
        assertEquals(PromptKind.SHELL, s.prompt!!.kind)
        assertTrue(s.text().contains("tailscale did not connect by itself."))
        assertEquals("tailscale open", (s.lines.last() as TextLine).spans.last().run)

        s.submit("tailscale open")
        assertEquals(1, phone.tailscaleOpened)
    }

    @Test fun aWaitCanBeCancelled() {
        phone.tailnet = down
        val s = shell()
        s.submit("tailscale up")
        s.press("cancel")
        assertEquals("tailscale: cancelled", s.rows().last())
        phone.tailnet = up
        s.tick()
        assertEquals("tailscale: cancelled", s.rows().last())
    }

    @Test fun downDisconnects() {
        phone.tailnet = up
        val s = shell()
        s.submit("tailscale down")
        assertEquals(listOf(false), phone.tailscaleAsked)
        phone.tailnet = down
        s.tick()
        assertTrue(s.rows().last().startsWith("tailnet down"))

        s.submit("tailscale down")
        assertEquals("already down, so nothing is asked", listOf(false), phone.tailscaleAsked)
    }

    @Test fun sshBringsTheTailnetUpFirst() {
        phone.tailnet = down
        val s = shell()
        s.submit("ssh alex@desktop")
        assertEquals(listOf(true), phone.tailscaleAsked)
        assertTrue("it has not dialled yet", remote.opened.isEmpty())
        assertTrue(s.text().contains("the tailnet is down: starting tailscale…"))

        phone.tailnet = up
        s.tick()
        assertEquals(listOf(Target("alex", "desktop", 22)), remote.opened)
        assertTrue(s.text().contains("connecting to desktop…"))
        assertNull("the login has the prompt now", s.prompt)
    }

    @Test fun sshToTheWiderInternetLeavesTailscaleAlone() {
        phone.tailnet = down
        val s = shell()
        s.submit("ssh alex@example.com")
        assertTrue(phone.tailscaleAsked.isEmpty())
        assertEquals(1, remote.opened.size)
        remote.events.closed("stop")

        s.submit("ssh alex@100.72.1.9")
        assertEquals("an address Tailscale handed out", listOf(true), phone.tailscaleAsked)
        s.press("cancel")
        s.submit("ssh alex@box.tail1234.ts.net")
        assertEquals(listOf(true, true), phone.tailscaleAsked)
        s.press("cancel")
        s.submit("ssh alex@100.20.1.9")
        assertEquals("100.20 is not in its range", 2, phone.tailscaleAsked.size)
    }

    @Test fun sshAloneAndTheLoginSummarySayHowTheTailnetIs() {
        phone.tailnet = down
        store.put("seen", "1")
        val s = shell()
        val summary = s.lines.filterIsInstance<TextLine>().first { line -> line.spans.any { it.text == "tailnet off" } }
        assertEquals("tailscale", summary.spans.first { it.text == "tailnet off" }.run)
        s.submit("ssh")
        assertTrue(s.text().contains("tailnet down · tailscale up"))
    }

    @Test fun theChipsCompleteIt() {
        val s = shell()
        assertEquals(listOf("up", "down", "open"), s.candidates("tailscale ")!!.items.map { it.text })
        assertTrue(s.candidates("tail")!!.items.any { it.text == "tailscale" })
    }
}
