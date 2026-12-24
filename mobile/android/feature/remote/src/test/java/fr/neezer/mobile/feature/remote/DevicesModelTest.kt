package fr.neezer.mobile.feature.remote

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** « Appareils » and « Diffuser », on a fake service and a virtual clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class DevicesModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val toasts = mutableListOf<String>()

    private fun TestScope.model(service: FakeRemoteService) =
        DevicesModel(service, backgroundScope, dispatcher, backgroundScope) { toasts += it }

    @Test
    fun the_list_is_read_while_the_sheet_is_open_and_only_then() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.devices = service.devices.copy(rows = listOf(FakeRemoteService.device("PC", playing = true)))
        val model = model(service)
        advanceTimeBy(60_000)
        assertEquals(0, service.calls.size)
        model.open()
        runCurrent()
        assertEquals(listOf("PC"), model.state.value.rows.map { it.name })
        advanceTimeBy(DevicesModel.LIST_MS + 1)
        assertEquals(2, service.calls.count { it == "devices" })
        model.close()
        advanceTimeBy(60_000)
        assertEquals("closed, it asks nothing", 2, service.calls.count { it == "devices" })
    }

    @Test
    fun one_tap_takes_control_with_one_call_and_a_refusal_says_why() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val pc = FakeRemoteService.device("PC")
        val model = model(service)
        var driving = 0
        model.drive(pc) { driving += 1 }
        model.drive(pc) { driving += 1 } // a second tap while it goes
        runCurrent()
        assertEquals(listOf("drive:device-PC:false"), service.calls)
        assertEquals(1, driving)
        assertNull(model.state.value.going)

        service.failDevices = IllegalStateException("hors ligne")
        model.drive(pc) { driving += 1 }
        runCurrent()
        assertEquals(1, driving)
        assertTrue(toasts.toString(), toasts.single().startsWith("PC ne répond pas"))
        assertNull(model.state.value.going)
    }

    @Test
    fun a_list_that_cannot_be_read_says_why_and_one_shown_stays() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.failDevices = IllegalStateException("hors ligne")
        val model = model(service)
        model.open()
        runCurrent()
        assertNotNull(model.state.value.failure)
        service.failDevices = null
        advanceTimeBy(DevicesModel.LIST_MS + 1)
        assertNull(model.state.value.failure)
        service.failDevices = IllegalStateException("hors ligne")
        advanceTimeBy(DevicesModel.LIST_MS + 1)
        assertNull("the list on screen stays", model.state.value.failure)
        model.close()
    }

    @Test
    fun an_unused_screen_serves_again_instead_of_piling_up() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val model = model(service)
        model.open()
        model.cast()
        runCurrent()
        assertEquals("screen-1", model.state.value.screen?.id)
        model.back()
        model.cast()
        runCurrent()
        assertEquals("screen-1", model.state.value.screen?.id)
        assertEquals(1, service.calls.count { it.startsWith("screenCreate") })
        model.close()
    }

    @Test
    fun the_code_of_a_television_takes_the_place_of_the_unopened_link() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val model = model(service)
        model.cast()
        runCurrent()
        model.pair("ab c") // not a whole code
        runCurrent()
        assertEquals(1, service.calls.count { it.startsWith("screenCreate") })
        model.pair("abc-23d")
        runCurrent()
        assertTrue(service.calls.contains("screenCreate:ABC23D"))
        assertEquals("screen-2", model.state.value.screen?.id)
        assertEquals(listOf("screen-2"), service.screens.map { it.id })
        assertFalse(model.state.value.pairing)
        model.close()
    }

    @Test
    fun the_code_of_a_link_opens_its_television_and_makes_no_other_link() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val model = model(service)
        model.castCode("ABC234")
        assertTrue("the page is there at once", model.state.value.casting)
        runCurrent()
        assertEquals(listOf("screenCreate:ABC234"), service.calls.filter { it.startsWith("screenCreate") })
        assertEquals("screen-1", model.state.value.screen?.id)
        advanceTimeBy(DevicesModel.SCREEN_MS + 1)
        assertTrue("it is followed", service.calls.count { it == "screens" } >= 2)
        assertEquals("screen-1", model.state.value.screen?.id)
        model.close()
    }

    @Test
    fun a_link_too_old_says_so_and_leaves_the_page_usable() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.failCode = uniffi.nz_ffi.NzException.Server(404u, "")
        val model = model(service)
        model.castCode("ABC234")
        runCurrent()
        assertEquals("Code inconnu ou expiré", toasts.single())
        assertEquals("the next link, as from « Appareils »", "screen-1", model.state.value.screen?.id)
        model.close()
    }

    @Test
    fun a_setting_shows_at_once_and_comes_back_when_refused() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val model = model(service)
        model.cast()
        runCurrent()
        model.set(view = "next")
        assertEquals("at once", "next", model.state.value.screen?.view)
        runCurrent()
        assertEquals(1, service.calls.count { it.startsWith("screenSet") })
        service.failDevices = IllegalStateException("hors ligne")
        model.set(quality = "OPUS_128")
        assertEquals("OPUS_128", model.state.value.screen?.quality)
        runCurrent()
        assertEquals("FLAC", model.state.value.screen?.quality)
        assertEquals("next", model.state.value.screen?.view)
        model.close()
    }

    @Test
    fun a_screen_stopped_goes_back_to_the_devices() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val model = model(service)
        model.cast()
        runCurrent()
        model.cut()
        runCurrent()
        assertTrue(service.screens.isEmpty())
        assertFalse(model.state.value.casting)
        assertEquals("Diffusion arrêtée sur Écran 1", toasts.single())
        model.close()
    }

    @Test
    fun a_row_says_what_its_player_does() {
        fun line(row: uniffi.nz_ffi.RemoteDevice) = lineOf(row)
        assertEquals("Alpha · Artiste", line(FakeRemoteService.device("PC", title = "Alpha", artists = "Artiste")))
        assertEquals("À l'arrêt", line(FakeRemoteService.device("PC")))
        assertEquals("Piloté par Pixel", line(FakeRemoteService.device("PC", title = "Alpha", driver = "Pixel")))
        assertEquals("Prêt", line(FakeRemoteService.device("Télé", kind = "cast")))
        assertEquals("En attente de l'écran", line(FakeRemoteService.device("Télé", kind = "cast").copy(online = false)))
        assertEquals("neezer.test/tv", televisionAddress(FakeRemoteService.screen()))
    }
}
