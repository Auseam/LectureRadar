package io.github.auseam.lectureradar.calendar

import java.time.Instant
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarEngineTest {
    private val base = OffsetDateTime.parse("2026-12-14T10:00:00+08:00").toInstant().toEpochMilli()
    private val hour = 3_600_000L
    private val target = CalendarIdentity(7, "fixture-local", "LOCAL", "fixture-calendar", "fixture-local")
    private val provider = FakeProvider(target)
    private val journal = FakeJournal()
    private val engine = CalendarEngine(provider, journal) { "fixture-nonce" }
    private val lecture = LectureForCalendar("lecture-fixture", 1, true, LectureState.Announced,
        "Synthetic lecture", base, base + hour, "Fixture room", "Announcement link", false)

    @Test fun firstWriteUsesLocalZoneInstantAndPersistsOneOwner() {
        assertEquals(CalendarResult.Added, engine.add(lecture, target, null))
        assertEquals(CalendarResult.AlreadyAdded, engine.add(lecture, target, null))
        val row = provider.only()
        assertEquals(1, provider.inserts)
        assertNull(provider.reminders[row.id])
        assertEquals(target.calendarId, row.calendarId)
        assertEquals("Asia/Shanghai", row.fields.zone)
        assertEquals(Instant.parse("2026-12-14T02:00:00Z").toEpochMilli(), row.fields.start)
        assertEquals(row.id, journal.read(lecture.lectureId)?.eventId)
    }

    @Test fun personalReminderOnlyAppliesToFirstOwnedInsertAndIsNeverRecreated() {
        assertEquals(CalendarResult.Added, engine.add(lecture, target, null, personalReminderMinutes = 17))
        val event = provider.only()
        assertEquals(listOf(17), provider.reminders[event.id])
        assertEquals(CalendarResult.AlreadyAdded, engine.add(lecture, target, null, personalReminderMinutes = 30))
        assertEquals(1, provider.inserts)
        assertEquals(listOf(17), provider.reminders[event.id])
        provider.reminders.remove(event.id)
        assertEquals(CalendarResult.Updated, engine.sync(moved(), target))
        assertEquals(CalendarResult.MarkedCancelled, engine.sync(moved().copy(revision = 3, status = LectureState.Cancelled), target))
        assertEquals(CalendarResult.AlreadyAdded, engine.add(lecture, target, null, personalReminderMinutes = 45))
        assertNull(provider.reminders[event.id])
    }

    @Test fun refusedReminderBatchNeverReportsAddedOrRetriesAnotherInsert() {
        provider.rejectReminderBatch = true
        assertEquals(CalendarResult.OwnershipUncertain, engine.add(lecture, target, null, personalReminderMinutes = 15))
        assertEquals(CalendarResult.OwnershipUncertain, engine.add(lecture, target, null, personalReminderMinutes = 15))
        assertEquals(1, provider.inserts)
        assertEquals(0, provider.events.size)
        assertNull(journal.read(lecture.lectureId)?.eventId)
    }

    @Test fun knownReminderRestrictionLeavesNoClaimAndAllowsRetry() {
        provider.permitsReminder = false
        assertEquals(CalendarResult.Unsupported, engine.add(lecture, target, null, personalReminderMinutes = 15))
        assertEquals(0, provider.inserts)
        assertNull(journal.read(lecture.lectureId))
        provider.permitsReminder = true
        assertEquals(CalendarResult.Added, engine.add(lecture, target, null, personalReminderMinutes = 15))
        assertEquals(listOf(15), provider.reminders[provider.only().id])
    }

    @Test fun reminderCapabilityOnlyRejectsAnExplicitLimit() {
        assertFalse(supportsReminderMethod("0, 2", 3, 1))
        assertFalse(supportsReminderMethod("0,1,2", 0, 1))
        assertTrue(supportsReminderMethod("0, 1", 3, 1))
        assertTrue(supportsReminderMethod(null, null, 1))
        assertTrue(supportsReminderMethod("unrecognized", 3, 1))
        provider.permitsReminder = false
        assertEquals(CalendarResult.Added, engine.add(lecture, target, null))
        assertNull(provider.reminders[provider.only().id])
    }

    @Test fun unknownStartAndUnchosenDurationNeverWrite() {
        assertEquals(CalendarResult.StartUnknown, engine.add(lecture.copy(startMillis = null), target, null))
        val openEnded = lecture.copy(endMillis = null)
        assertEquals(CalendarResult.NeedsDuration, engine.add(openEnded, target, null))
        assertEquals(CalendarResult.NeedsDuration, engine.add(openEnded, target, -5))
        assertEquals(0, provider.inserts)
        assertEquals(CalendarResult.Added, engine.add(openEnded, target, 25))
        assertEquals(base + 1_500_000, provider.only().fields.end)
        assertNull(openEnded.endMillis)
        assertEquals(CalendarResult.AlreadyAdded, engine.add(openEnded, target, null))
    }

    @Test fun interruptionAfterProviderInsertRecoversByExactOwnerOnce() {
        journal.failSave = true
        assertThrows(IllegalStateException::class.java) { engine.add(lecture, target, null) }
        assertNull(journal.read(lecture.lectureId)?.eventId)
        journal.failSave = false
        val next = CalendarEngine(provider, journal) { "different-process-nonce" }
        assertEquals(CalendarResult.Recovered, next.add(lecture, target, null))
        assertEquals(CalendarResult.AlreadyAdded, next.add(lecture, target, null))
        assertEquals(1, provider.inserts)
    }

    @Test fun providerThatDropsMarkerNeverTriggersRetryInsert() {
        provider.discardMarker = true
        assertEquals(CalendarResult.OwnershipUncertain, engine.add(lecture, target, null))
        assertEquals(CalendarResult.OwnershipUncertain, engine.add(lecture, target, null))
        assertEquals(1, provider.inserts)
    }

    @Test fun oneSyncRecoversInterruptedInsertAndAppliesItsNewRevision() {
        journal.failSave = true
        assertThrows(IllegalStateException::class.java) { engine.add(lecture, target, null) }
        journal.failSave = false
        assertEquals(CalendarResult.Updated, CalendarEngine(provider, journal).sync(moved(), target))
        assertEquals(1, provider.inserts)
        assertEquals(base + 2 * hour, provider.only().fields.start)
        assertEquals(2L, journal.read(lecture.lectureId)?.revision)
    }

    @Test fun wrongTimeReturnedByProviderNeverReportsAddedOrRetries() {
        provider.roundStartBy = 60_000
        assertEquals(CalendarResult.OwnershipUncertain, engine.add(lecture, target, null))
        assertEquals(CalendarResult.OwnershipUncertain, engine.sync(moved(), target))
        assertEquals(CalendarResult.OwnershipUncertain, engine.add(lecture, target, null))
        assertEquals(1, provider.inserts)
        assertEquals(0, provider.updates)
    }

    @Test fun ownerRemappingNeverTouchesOriginalIdReusedBySomeoneElse() {
        assertEquals(CalendarResult.Added, engine.add(lecture, target, null))
        val original = provider.only()
        provider.events[original.id] = original.copy(marker = "other-app", fields = original.fields.copy(title = "Someone else's event"))
        provider.events[45] = original.copy(id = 45)
        assertEquals(CalendarResult.Updated, engine.sync(moved(), target))
        assertEquals(45L, journal.read(lecture.lectureId)?.eventId)
        assertEquals("Someone else's event", provider.events[original.id]?.fields?.title)
        assertEquals(base + 2 * hour, provider.events[45]?.fields?.start)
    }

    @Test fun duplicateExactMarkersHoldAllUpdates() {
        engine.add(lecture, target, null)
        provider.events[55] = provider.only().copy(id = 55)
        assertEquals(CalendarResult.OwnershipUncertain, engine.sync(moved(), target))
        assertEquals(0, provider.updates)
    }

    @Test fun locallyRemovedEventIsNotRecreated() {
        engine.add(lecture, target, null)
        provider.events.remove(provider.only().id)
        assertEquals(CalendarResult.PreviouslyRemoved, engine.sync(moved(), target))
        assertEquals(CalendarResult.PreviouslyRemoved, engine.add(lecture, target, null))
        assertEquals(1, provider.inserts)
    }

    @Test fun restoredOrReinstalledAppDoesNotAdoptOrDuplicatePriorOwner() {
        engine.add(lecture, target, null)
        val unbound = CalendarEngine(provider, FakeJournal()) { "another-install" }
        assertEquals(CalendarResult.ExistingUnbound, unbound.add(lecture, target, null))
        assertEquals(1, provider.inserts)
    }

    @Test fun timeChangePreservesIndependentNotesTitleAndReminderRules() {
        engine.add(lecture, target, null)
        val row = provider.only()
        provider.events[row.id] = row.copy(fields = row.fields.copy(title = "My title", description = "My notes"))
        provider.reminders[row.id] = listOf(15, 30)
        assertEquals(CalendarResult.Updated, engine.sync(moved(), target))
        val after = provider.only()
        assertEquals("My notes", after.fields.description)
        assertEquals("My title", after.fields.title)
        assertEquals(listOf(15, 30), provider.reminders[after.id])
        assertEquals(base + 2 * hour, after.fields.start)
        assertEquals(CalendarResult.NoChange, engine.sync(moved(), target))
    }

    @Test fun independentlyEditedEndPreventsOverlappingTimeChange() {
        engine.add(lecture, target, null)
        val row = provider.only()
        provider.events[row.id] = row.copy(fields = row.fields.copy(end = base + 300_000))
        val changed = moved().copy(startMillis = base + 900_000, endMillis = base + hour)
        assertEquals(CalendarResult.UserEdited, engine.sync(changed, target))
        assertEquals(0, provider.updates)
    }

    @Test fun alreadyAppliedUpdateAfterInterruptionNeverRewrites() {
        engine.add(lecture, target, null)
        journal.failSave = true
        assertThrows(IllegalStateException::class.java) { engine.sync(moved(), target) }
        assertEquals(1, provider.updates)
        journal.failSave = false
        assertEquals(CalendarResult.Updated, engine.sync(moved(), target))
        assertEquals(1, provider.updates)
        assertEquals(2L, journal.read(lecture.lectureId)?.revision)
    }

    @Test fun withdrawalAndTargetChangeNeverModifyCalendar() {
        engine.add(lecture, target, null)
        provider.allowed = false
        assertEquals(CalendarResult.PermissionUnavailable, engine.sync(moved(), target))
        provider.allowed = true
        val changedAccount = target.copy(accountName = "different-account")
        assertEquals(CalendarResult.TargetChanged, engine.sync(moved(), changedAccount))
        provider.calendars = listOf(WritableCalendar(changedAccount, "Different account"))
        assertEquals(CalendarResult.TargetUnavailable, engine.sync(moved(), target))
        assertEquals(0, provider.updates)
    }

    @Test fun unverifiedCancellationCannotMarkThenVerifiedOnePreservesTitleNotesAndReminders() {
        engine.add(lecture, target, null)
        val row = provider.only()
        provider.events[row.id] = row.copy(fields = row.fields.copy(title = "Edited title", description = "Kept notes"))
        provider.reminders[row.id] = listOf(10)
        val changed = moved().copy(status = LectureState.Cancelled, startMillis = null, endMillis = null)
        assertEquals(CalendarResult.Unverified, engine.sync(changed.copy(revisionEvidenceVerified = false), target))
        assertEquals(CalendarResult.MarkedCancelled, engine.sync(changed, target))
        assertEquals("【已取消】Edited title", provider.only().fields.title)
        assertEquals("Kept notes", provider.only().fields.description)
        assertEquals(listOf(10), provider.reminders[row.id])
        assertEquals(CalendarResult.NoChange, engine.sync(changed, target))
        assertEquals(CalendarResult.Unverified, engine.sync(moved().copy(revision = 3), target))
    }

    @Test fun noSilentEndGuessAfterExplicitReschedule() {
        engine.add(lecture, target, null)
        assertEquals(CalendarResult.NeedsDuration, engine.sync(moved().copy(endMillis = null), target))
        assertEquals(base, provider.only().fields.start)
    }

    private fun moved() = lecture.copy(revision = 2, status = LectureState.Rescheduled,
        startMillis = base + 2 * hour, endMillis = base + 3 * hour, revisionEvidenceVerified = true)

    private class FakeJournal : CalendarJournal {
        private val records = mutableMapOf<String, Binding>()
        var failSave = false
        override fun read(lectureId: String) = records[lectureId]
        override fun claim(binding: Binding) = records.putIfAbsent(binding.lectureId, binding) == null
        override fun save(binding: Binding) {
            check(!failSave)
            records[binding.lectureId] = binding
        }
    }

    private class FakeProvider(target: CalendarIdentity) : CalendarGateway {
        var allowed = true
        var calendars = listOf(WritableCalendar(target, "Intentionally synthetic local calendar"))
        var discardMarker = false
        var rejectReminderBatch = false
        var permitsReminder = true
        var roundStartBy = 0L
        var inserts = 0
        var updates = 0
        val events = mutableMapOf<Long, OwnedEvent>()
        val reminders = mutableMapOf<Long, List<Int>>()

        fun only() = events.values.single()
        override fun permitted() = allowed
        override fun writableCalendars() = calendars
        override fun owned(markerPrefix: String) = events.values.filter { it.marker.startsWith(markerPrefix) }
        override fun eventExists(id: Long) = events.containsKey(id)
        override fun supportsPersonalReminder(target: CalendarIdentity) = permitsReminder
        override fun insert(target: CalendarIdentity, marker: String, values: EventFields, reminderMinutes: Int?): Long? {
            inserts++
            if (reminderMinutes != null && rejectReminderBatch) return null
            val id = inserts.toLong()
            events[id] = OwnedEvent(id, target.calendarId, if (discardMarker) "" else marker,
                values.copy(start = values.start?.plus(roundStartBy)))
            if (reminderMinutes != null) reminders[id] = listOf(reminderMinutes)
            return id
        }
        override fun update(event: OwnedEvent, fields: Map<Field, Any?>): Boolean {
            if (events[event.id] != event) return false
            fun next(field: Field): Any? = if (fields.containsKey(field)) fields[field] else event.fields.value(field)
            events[event.id] = event.copy(fields = EventFields(
                next(Field.Title) as String?, next(Field.Place) as String?, next(Field.Description) as String?,
                next(Field.Start) as Long?, next(Field.End) as Long?, next(Field.Zone) as String?,
            ))
            updates++
            return true
        }
    }
}
