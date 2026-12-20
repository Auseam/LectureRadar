package io.github.auseam.lectureradar.calendar

import java.security.MessageDigest
import java.util.UUID

enum class LectureState { Announced, Rescheduled, Cancelled, Other }

data class LectureForCalendar(
    val lectureId: String,
    val revision: Long,
    val verified: Boolean,
    val status: LectureState,
    val title: String,
    val startMillis: Long?,
    val endMillis: Long?,
    val location: String?,
    val description: String?,
    val revisionEvidenceVerified: Boolean,
)

data class CalendarIdentity(
    val calendarId: Long,
    val accountName: String?,
    val accountType: String?,
    val internalName: String?,
    val owner: String?,
)

data class WritableCalendar(val identity: CalendarIdentity, val displayName: String) {
    val calendarId: Long get() = identity.calendarId
}

enum class CalendarResult {
    Added, Recovered, AlreadyAdded, Updated, MarkedCancelled, NoChange,
    NeedsDuration, StartUnknown, Unverified, PermissionUnavailable, TargetUnavailable,
    TargetChanged, UserEdited, OwnershipUncertain, PreviouslyRemoved, ExistingUnbound, ExternalHandoff, Unsupported,
}

internal const val EVENT_TIME_ZONE = "Asia/Shanghai"
private const val CANCELLED_PREFIX = "【已取消】"

internal enum class Field { Title, Place, Description, Start, End, Zone }

internal data class EventFields(
    val title: String?,
    val location: String?,
    val description: String?,
    val start: Long?,
    val end: Long?,
    val zone: String?,
) {
    fun value(field: Field): Any? = when (field) {
        Field.Title -> title
        Field.Place -> location
        Field.Description -> description
        Field.Start -> start
        Field.End -> end
        Field.Zone -> zone
    }
}

internal data class OwnedEvent(
    val id: Long,
    val calendarId: Long,
    val marker: String,
    val fields: EventFields,
)

internal data class Binding(
    val lectureId: String,
    val target: CalendarIdentity,
    val marker: String,
    val eventId: Long?,
    val revision: Long,
    val lastWritten: EventFields,
    val personalMinutes: Int?,
    val cancelled: Boolean = false,
)

internal interface CalendarGateway {
    fun permitted(): Boolean
    fun writableCalendars(): List<WritableCalendar>
    fun owned(markerPrefix: String): List<OwnedEvent>
    fun eventExists(id: Long): Boolean
    fun supportsPersonalReminder(target: CalendarIdentity): Boolean = true
    fun insert(target: CalendarIdentity, marker: String, values: EventFields, reminderMinutes: Int?): Long?
    fun update(event: OwnedEvent, fields: Map<Field, Any?>): Boolean
}

internal interface CalendarJournal {
    fun read(lectureId: String): Binding?
    fun claim(binding: Binding): Boolean
    fun save(binding: Binding)
}

internal fun durationEnd(start: Long, minutes: Int?): Long? {
    if (minutes == null || minutes !in 1..1440) return null
    return try {
        Math.addExact(start, minutes.toLong() * 60_000)
    } catch (_: ArithmeticException) {
        null
    }
}

internal fun validSource(lecture: LectureForCalendar) =
    lecture.verified && lecture.lectureId.isNotBlank() && lecture.revision > 0 && lecture.title.isNotBlank()

internal fun supportsReminderMethod(allowed: String?, maximum: Int?, method: Int): Boolean {
    if (maximum == 0) return false
    if (allowed.isNullOrBlank()) return true
    val codes = allowed.split(',').map { it.trim().toIntOrNull() }
    return codes.any { it == null } || method in codes
}

internal fun fieldsOf(lecture: LectureForCalendar, personalMinutes: Int?): EventFields? {
    val start = lecture.startMillis ?: return null
    val end = lecture.endMillis ?: durationEnd(start, personalMinutes) ?: return null
    if (end <= start) return null
    return EventFields(
        lecture.title, lecture.location?.takeIf(String::isNotBlank),
        lecture.description?.takeIf(String::isNotBlank), start, end, EVENT_TIME_ZONE,
    )
}

internal class CalendarEngine(
    private val provider: CalendarGateway,
    private val journal: CalendarJournal,
    private val source: String = "",
    private val nonce: () -> String = { UUID.randomUUID().toString() },
) {
    companion object {
        // Activity and WorkManager use the default process. Serializing here also protects
        // two independently constructed integration objects within that process.
        private val operations = Any()
    }

    fun add(
        lecture: LectureForCalendar,
        target: CalendarIdentity,
        personalMinutes: Int?,
        personalReminderMinutes: Int? = null,
    ): CalendarResult =
        guarded {
            if (!validSource(lecture) || lecture.status !in setOf(LectureState.Announced, LectureState.Rescheduled)) {
                return@guarded CalendarResult.Unverified
            }
            if (!targetPresent(target)) return@guarded CalendarResult.TargetUnavailable
            val prefix = markerPrefix(lecture.lectureId)
            val saved = journal.read(lecture.lectureId)
            if (saved != null) return@guarded handleExisting(saved, target, provider.owned(prefix))
            if (lecture.startMillis == null) return@guarded CalendarResult.StartUnknown
            val snapshot = fieldsOf(lecture, personalMinutes) ?: return@guarded CalendarResult.NeedsDuration
            if (personalReminderMinutes != null && personalReminderMinutes < 0) return@guarded CalendarResult.Unsupported
            // An event from a prior install is deliberately never silently adopted.
            if (provider.owned(prefix).isNotEmpty() || (source.isNotEmpty() && provider.owned(markerPrefix(lecture.lectureId, "")).isNotEmpty())) return@guarded CalendarResult.ExistingUnbound
            // A stated capability limit is known before insertion. Leave the user free to retry.
            if (personalReminderMinutes != null && !provider.supportsPersonalReminder(target)) {
                return@guarded CalendarResult.Unsupported
            }
            val marker = prefix + nonce()
            val claimed = Binding(lecture.lectureId, target, marker, null, lecture.revision, snapshot, personalMinutes)
            // The claim precedes the provider call. If both the ID and marker are lost,
            // a retry never performs an ambiguous second insert.
            if (!journal.claim(claimed)) return@guarded CalendarResult.OwnershipUncertain
            val id = provider.insert(target, marker, snapshot, personalReminderMinutes)
            if (id == null) return@guarded CalendarResult.OwnershipUncertain
            val created = identify(claimed, provider.owned(prefix))
            if (created == null || created.id != id || !initialWriteMatches(claimed, created)) {
                return@guarded CalendarResult.OwnershipUncertain
            }
            journal.save(claimed.copy(eventId = id))
            CalendarResult.Added
        }

    fun sync(lecture: LectureForCalendar, target: CalendarIdentity): CalendarResult =
        guarded {
            if (!validSource(lecture)) return@guarded CalendarResult.Unverified
            val saved = journal.read(lecture.lectureId) ?: return@guarded CalendarResult.NoChange
            if (saved.target != target) return@guarded CalendarResult.TargetChanged
            if (!targetPresent(target)) return@guarded CalendarResult.TargetUnavailable
            val matches = provider.owned(markerPrefix(lecture.lectureId))
            val event = identify(saved, matches) ?: return@guarded unresolved(saved, matches)
            if (saved.eventId == null && !initialWriteMatches(saved, event)) return@guarded CalendarResult.OwnershipUncertain
            val rebound = event.id != saved.eventId
            if (rebound) journal.save(saved.copy(eventId = event.id))
            if (lecture.revision <= saved.revision) {
                return@guarded if (rebound) CalendarResult.Recovered else CalendarResult.NoChange
            }
            if (saved.cancelled || !lecture.revisionEvidenceVerified) return@guarded CalendarResult.Unverified

            when (lecture.status) {
                LectureState.Cancelled -> cancel(saved, event, lecture.revision)
                LectureState.Rescheduled -> {
                    if (lecture.startMillis == null) return@guarded CalendarResult.StartUnknown
                    val wanted = fieldsOf(lecture, saved.personalMinutes) ?: return@guarded CalendarResult.NeedsDuration
                    reschedule(saved, event, wanted, lecture.revision)
                }
                else -> CalendarResult.NoChange
            }
        }

    private fun targetPresent(target: CalendarIdentity) = provider.writableCalendars().any { it.identity == target }

    private fun handleExisting(
        saved: Binding,
        target: CalendarIdentity,
        matches: List<OwnedEvent>,
    ): CalendarResult {
        if (saved.target != target) return CalendarResult.TargetChanged
        val event = identify(saved, matches) ?: return unresolved(saved, matches)
        if (saved.eventId == null && !initialWriteMatches(saved, event)) return CalendarResult.OwnershipUncertain
        if (event.id != saved.eventId) {
            journal.save(saved.copy(eventId = event.id))
            return CalendarResult.Recovered
        }
        return CalendarResult.AlreadyAdded
    }

    private fun identify(saved: Binding, matches: List<OwnedEvent>): OwnedEvent? =
        matches.singleOrNull()?.takeIf { it.marker == saved.marker && it.calendarId == saved.target.calendarId }

    private fun initialWriteMatches(binding: Binding, event: OwnedEvent): Boolean =
        listOf(Field.Title, Field.Start, Field.End, Field.Zone).all {
            binding.lastWritten.value(it) == event.fields.value(it)
        }

    private fun unresolved(saved: Binding, matches: List<OwnedEvent>): CalendarResult {
        val id = saved.eventId
        return if (matches.isEmpty() && id != null && !provider.eventExists(id)) {
            CalendarResult.PreviouslyRemoved
        } else {
            CalendarResult.OwnershipUncertain
        }
    }

    private fun reschedule(saved: Binding, event: OwnedEvent, wanted: EventFields, revision: Long): CalendarResult {
        val timings = setOf(Field.Start, Field.End, Field.Zone)
        if (timings.any { saved.lastWritten.value(it) != wanted.value(it) } && timings.any {
                event.fields.value(it) != saved.lastWritten.value(it) && event.fields.value(it) != wanted.value(it)
            }) return CalendarResult.UserEdited
        val changes = linkedMapOf<Field, Any?>()
        for (field in Field.entries) {
            val previous = saved.lastWritten.value(field)
            val next = wanted.value(field)
            if (previous == next) continue
            val actual = event.fields.value(field)
            if (actual != previous && actual != next) return CalendarResult.UserEdited
            if (actual != next) changes[field] = next
        }
        if (changes.isNotEmpty() && !provider.update(event, changes)) return CalendarResult.OwnershipUncertain
        journal.save(saved.copy(eventId = event.id, revision = revision, lastWritten = wanted))
        return CalendarResult.Updated
    }

    private fun cancel(saved: Binding, event: OwnedEvent, revision: Long): CalendarResult {
        // Retain the visible calendar row and preserve the user's entire title and reminder rules.
        // Calendar applications may still display a reminder labelled cancelled.
        val currentTitle = event.fields.title ?: saved.lastWritten.title.orEmpty()
        val marked = if (currentTitle.startsWith(CANCELLED_PREFIX)) currentTitle else CANCELLED_PREFIX + currentTitle
        if (marked != event.fields.title && !provider.update(event, mapOf(Field.Title to marked))) {
            return CalendarResult.OwnershipUncertain
        }
        journal.save(saved.copy(eventId = event.id, revision = revision, cancelled = true,
            lastWritten = saved.lastWritten.copy(title = marked)))
        return CalendarResult.MarkedCancelled
    }

    private fun markerPrefix(key: String, server: String = source): String {
        val identity = if (server.isEmpty()) key else server+"\u0000"+key
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return "lecture-radar://event/" + hash.joinToString("") { "%02x".format(it.toInt() and 255) } + "/"
    }

    private inline fun guarded(operation: () -> CalendarResult): CalendarResult = synchronized(operations) {
        try {
            if (!provider.permitted()) CalendarResult.PermissionUnavailable else operation()
        } catch (_: SecurityException) {
            CalendarResult.PermissionUnavailable
        } catch (_: IllegalArgumentException) {
            CalendarResult.Unsupported
        } catch (_: UnsupportedOperationException) {
            CalendarResult.Unsupported
        }
    }
}
