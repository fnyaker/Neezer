package fr.neezer.mobile.feature.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.GrantData

/**
 * The audit's Réglages findings (mobilers07-01, mobilekt08-01..07), on the JVM.
 * These run in CI only: the audit container has no Android SDK.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsAuditTest {
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun closeScreens() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    private fun TestScope.model(service: FakeSettingsService, toasts: MutableList<String> = mutableListOf()): SettingsModel {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        scopes += scope
        return SettingsModel(
            service = service,
            scope = scope,
            io = dispatcher,
            toast = { toasts.add(it) },
            playback = null,
            discovery = null,
            releasesAdmin = null,
            sharedLinks = null,
        )
    }

    private val access = SettingsFixtures.access()

    /** The five maps `access.grants_of` can answer (mobilekt08-01). */
    @Test
    fun the_grants_read_as_the_server_wrote_them() {
        // `{"*": ["u:u2"]}`: the account lent to Léo, every feature follows it.
        val lent = listOf(GrantData("*", listOf("u:u2")))
        assertEquals("Léo", subjectsLabel(subjectsOf(lent, "*"), access))
        assertEquals("Comme le compte", subjectsLabel(subjectsOf(lent, "search"), access))
        // `{"search": ["g:g1"]}`: one feature to the group « Maison ».
        val group = listOf(GrantData("search", listOf("g:g1")))
        assertEquals("Maison", subjectsLabel(subjectsOf(group, "search"), access))
        // `{"*": ["all"], "stream": []}`: everyone, but « Écoute » to the holder only.
        val mixed = listOf(GrantData("*", listOf("all")), GrantData("stream", emptyList()))
        assertEquals("Tout le monde", subjectsLabel(subjectsOf(mixed, "*"), access))
        assertEquals("Personne", subjectsLabel(subjectsOf(mixed, "stream"), access))
        assertEquals("Seulement le titulaire", subjectsLabel(subjectsOf(mixed, "stream"), access, holder = true))
        // An id the lists do not know stays visible, prefix and all.
        assertEquals("u:zz, Léo", subjectsLabel(listOf("u:zz", "u:u2"), access))
    }

    /** What the sheet saves is what `access.parse_subject` accepts (mobilekt08-02). */
    @Test
    fun the_sheet_sends_all_and_prefixed_ids() {
        assertEquals(listOf("all"), grantSubjects(everyone = true, chosen = listOf("u:u2")))
        assertEquals(
            listOf("u:u2", "g:g1"),
            grantSubjects(everyone = false, chosen = listOf(userSubject("u2"), groupSubject("g1"))),
        )
        assertEquals(emptyList<String>(), grantSubjects(everyone = false, chosen = emptyList()))
    }

    /** « Sans compte » answers land on the provider, not on an account (mobilekt08-03). */
    @Test
    fun an_anonymous_grant_answer_updates_the_provider() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")
        model.setGrants("deezer", "", "*", listOf("all"))
        assertEquals(listOf(Triple("", "*", listOf("all"))), service.grantWrites)
        val provider = model.state.access.data!!.providers.first { it.id == "deezer" }
        assertEquals(listOf(GrantData("*", listOf("all"))), provider.anonymousGrants)
    }

    @Test
    fun a_refused_source_switch_puts_the_servers_state_back() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open("sources")
        val before = model.state.sources.data
        service.failures["setSourceEnabled"] = IllegalStateException("hors ligne")

        model.setSourceEnabled("youtube", false)

        assertEquals(before, model.state.sources.data)
        assertEquals(listOf("hors ligne"), toasts)
    }

    @Test
    fun a_refused_default_platform_puts_the_servers_state_back() = runTest {
        val service = FakeSettingsService()
        service.accounts = SettingsFixtures.accounts(
            listOf(
                SettingsFixtures.account("acc-1", isDefault = true),
                SettingsFixtures.account("acc-2", provider = "youtube", name = "YouTube", isDefault = false),
            ),
        )
        val model = model(service)
        model.open("sources")
        val before = model.state.accounts.data
        service.failures["setDefaultAccount"] = IllegalStateException("hors ligne")

        model.chooseDefault("acc-2")

        assertEquals(before, model.state.accounts.data)
    }

    /** A reorder never lifts a « Coupée » source into the fallbacks (mobilekt08-06). */
    @Test
    fun the_order_preview_leaves_the_off_sources_off() {
        val data = SettingsFixtures.sources()
        val order = listOf("youtube", "deezer", "qobuz")
        val shown = SettingsModel.Section(data).previews(order).data!!
        assertEquals("off", shown.sources.first { it.id == "qobuz" }.place)
        assertEquals("main", shown.sources.first { it.id == "youtube" }.place)
        assertEquals("fallback", shown.sources.first { it.id == "deezer" }.place)
    }

    /** `last.at` is a naive local time, as the server writes it (mobilekt08-07). */
    @Test
    fun ago_reads_the_servers_naive_time() {
        val zone = java.time.ZoneId.of("Europe/Paris")
        val now = java.time.LocalDateTime.parse("2026-12-08T10:00:00").atZone(zone).toInstant().toEpochMilli()
        assertEquals("il y a 16 h", ago("2026-12-07T18:00:00", now, zone))
        assertNotEquals("", ago("2026-11-17T10:00:00", now, zone))
        assertEquals("il y a 2 h", ago("2026-12-08T08:00:00+01:00", now, zone))
        assertEquals("", ago("pas une date", now, zone))
    }
}
