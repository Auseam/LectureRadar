package io.github.auseam.lectureradar.calendar

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.OperationApplicationException
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.RemoteException
import android.provider.BaseColumns
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class CalendarHandoff(
    val lectureId: String,
    val nonce: String,
    val intent: Intent,
    val reminderRequiresManualSetting: Boolean = false,
)

/** Call from an I/O thread. The application owns the permission prompt and target selection. */
class CalendarIntegration(context: Context, private val source: String) {
    private val app = context.applicationContext
    private val journal = LocalCalendarJournal(app,source)
    private val provider = ProviderGateway(app)
    private val engine = CalendarEngine(provider, journal,source)
    private companion object { val mutations=Any() }

    fun writableCalendars(): List<WritableCalendar> {
        if (!provider.permitted()) return emptyList()
        return try {
            provider.writableCalendars()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        } catch (_: UnsupportedOperationException) {
            emptyList()
        }
    }

    fun selectCalendar(target: CalendarIdentity): Boolean {
        if (!writableCalendars().any { it.identity == target }) return false
        journal.setSelection(target)
        return true
    }

    fun selectedCalendar(): CalendarIdentity? = journal.selection()

    fun trackedTarget(lectureId: String): CalendarIdentity? = journal.read(lectureId)?.target
    fun trackedIds(): List<String> = journal.trackedIds()
    fun lastOutcome(lectureId:String):CalendarResult? = journal.outcome(lectureId)
    fun confirmed(lectureId:String):Boolean = journal.read(lectureId)?.eventId!=null &&
        lastOutcome(lectureId) !in setOf(CalendarResult.OwnershipUncertain,CalendarResult.PreviouslyRemoved,
            CalendarResult.TargetUnavailable,CalendarResult.PermissionUnavailable,CalendarResult.UserEdited)
    fun pendingHandoff(lectureId:String):Boolean = journal.handoff(lectureId)!=null

    fun add(
        lecture: LectureForCalendar,
        target: CalendarIdentity,
        personalDurationMinutes: Int? = null,
        personalReminderMinutes: Int? = null,
    ): CalendarResult =
        synchronized(mutations){
            if(pendingHandoff(lecture.lectureId)) CalendarResult.ExternalHandoff
            else record(lecture,engine.add(lecture, target, personalDurationMinutes, personalReminderMinutes))
        }

    fun sync(lecture: LectureForCalendar, target: CalendarIdentity): CalendarResult = synchronized(mutations){
        record(lecture,engine.sync(lecture,target))
    }

    fun syncOriginal(lecture: LectureForCalendar): CalendarResult =
        trackedTarget(lecture.lectureId)?.let { sync(lecture,it) } ?: CalendarResult.NoChange

    private fun record(lecture:LectureForCalendar,outcome:CalendarResult):CalendarResult{
        if(journal.read(lecture.lectureId)!=null)journal.setOutcome(lecture.lectureId,outcome)
        return outcome
    }

    /** User-confirmed compatibility fallback. No event ID or success is inferred from the intent. */
    fun insertIntent(lecture: LectureForCalendar, personalDurationMinutes: Int? = null): Intent? {
        if (!validSource(lecture) || lecture.status !in setOf(LectureState.Announced, LectureState.Rescheduled)) return null
        // If an owned insert was attempted, its result might exist even if its marker became unavailable.
        if (journal.read(lecture.lectureId) != null || pendingHandoff(lecture.lectureId)) return null
        val fields = fieldsOf(lecture, personalDurationMinutes) ?: return null
        return Intent(Intent.ACTION_INSERT).setData(Events.CONTENT_URI)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, requireNotNull(fields.start))
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, requireNotNull(fields.end))
            .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false)
            .putExtra(Events.TITLE, fields.title)
            .putExtra(Events.EVENT_LOCATION, fields.location)
            .putExtra(Events.DESCRIPTION, fields.description)
            .putExtra(Events.EVENT_TIMEZONE, EVENT_TIME_ZONE)
    }

    fun prepareHandoff(
        lecture: LectureForCalendar,
        minutes: Int?,
        personalReminderMinutes: Int? = null,
    ): CalendarHandoff? = synchronized(mutations) {
        val intent = insertIntent(lecture, minutes) ?: return@synchronized null
        val nonce = UUID.randomUUID().toString()
        if (!journal.claimHandoff(lecture.lectureId, nonce)) return@synchronized null
        CalendarHandoff(lecture.lectureId, nonce, intent, personalReminderMinutes != null)
    }
    fun releaseUndispatched(handoff:CalendarHandoff){journal.releaseHandoff(handoff.lectureId,handoff.nonce)}
    fun acknowledgeAbsent(lectureId:String){synchronized(mutations){
        journal.handoff(lectureId)?.let{journal.releaseHandoff(lectureId,it)}
    }}
}

private class ProviderGateway(private val context: Context) : CalendarGateway {
    private val resolver: ContentResolver get() = context.contentResolver
    private val appId: String get() = context.packageName

    override fun permitted(): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    override fun writableCalendars(): List<WritableCalendar> {
        val columns = arrayOf(
            BaseColumns._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME,
            Calendars.ACCOUNT_TYPE, Calendars.NAME, Calendars.OWNER_ACCOUNT,
        )
        return cursor(Calendars.CONTENT_URI, columns, "${Calendars.CALENDAR_ACCESS_LEVEL}>=?",
            arrayOf(Calendars.CAL_ACCESS_EDITOR.toString())).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(WritableCalendar(CalendarIdentity(
                        rows.getLong(0), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5),
                    ), rows.getString(1) ?: rows.getString(4) ?: rows.getLong(0).toString()))
                }
            }
        }
    }

    override fun owned(markerPrefix: String): List<OwnedEvent> {
        val columns = arrayOf(
            BaseColumns._ID, Events.CALENDAR_ID, Events.CUSTOM_APP_URI, Events.TITLE,
            Events.EVENT_LOCATION, Events.DESCRIPTION, Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE,
        )
        val where = "${Events.CUSTOM_APP_PACKAGE}=? AND ${Events.CUSTOM_APP_URI} LIKE ? AND ${Events.DELETED}=0"
        return cursor(Events.CONTENT_URI, columns, where, arrayOf(appId, "$markerPrefix%")).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val marker = rows.getString(2)
                    if (marker != null && marker.startsWith(markerPrefix)) {
                        add(OwnedEvent(rows.getLong(0), rows.getLong(1), marker, EventFields(
                            rows.getString(3), rows.getString(4), rows.getString(5),
                            if (rows.isNull(6)) null else rows.getLong(6),
                            if (rows.isNull(7)) null else rows.getLong(7), rows.getString(8),
                        )))
                    }
                }
            }
        }
    }

    override fun eventExists(id: Long): Boolean =
        cursor(Events.CONTENT_URI, arrayOf(BaseColumns._ID),
            "${BaseColumns._ID}=? AND ${Events.DELETED}=0", arrayOf(id.toString())).use { it.moveToFirst() }

    override fun supportsPersonalReminder(target: CalendarIdentity): Boolean = try {
        resolver.query(Calendars.CONTENT_URI, arrayOf(Calendars.ALLOWED_REMINDERS, Calendars.MAX_REMINDERS),
            "${BaseColumns._ID}=?", arrayOf(target.calendarId.toString()), null)?.use { row ->
            !row.moveToFirst() || supportsReminderMethod(
                row.getString(0), if (row.isNull(1)) null else row.getString(1)?.toIntOrNull(), Reminders.METHOD_ALERT,
            )
        } ?: true
    } catch (_: IllegalArgumentException) {
        true // An OEM provider may not expose the capability columns. The checked batch still decides.
    } catch (_: UnsupportedOperationException) {
        true
    }

    override fun insert(target: CalendarIdentity, marker: String, values: EventFields, reminderMinutes: Int?): Long? {
        if (!writableCalendars().any { it.identity == target }) return null
        val data = ContentValues().apply {
            put(Events.CALENDAR_ID, target.calendarId)
            put(Events.CUSTOM_APP_PACKAGE, appId)
            put(Events.CUSTOM_APP_URI, marker)
            put(Events.ALL_DAY, 0)
            for (field in Field.entries) putField(field, values.value(field))
        }
        return if (reminderMinutes == null) resolver.insert(Events.CONTENT_URI, data)?.let(ContentUris::parseId)
        else insertWithReminder(target, marker, data, reminderMinutes)
    }

    private fun insertWithReminder(target: CalendarIdentity, marker: String, values: ContentValues, minutes: Int): Long? {
        val eventResult = 1
        val operations = arrayListOf(
            assertCalendar(target),
            ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(values).build(),
            ContentProviderOperation.newAssertQuery(Events.CONTENT_URI)
                .withSelection("${BaseColumns._ID}=? AND ${Events.CALENDAR_ID}=? AND ${Events.CUSTOM_APP_PACKAGE}=? " +
                    "AND ${Events.CUSTOM_APP_URI}=? AND ${Events.DELETED}=0",
                    arrayOf("", target.calendarId.toString(), appId, marker))
                .withSelectionBackReference(0, eventResult).withExpectedCount(1).build(),
            ContentProviderOperation.newInsert(Reminders.CONTENT_URI)
                .withValueBackReference(Reminders.EVENT_ID, eventResult)
                .withValue(Reminders.MINUTES, minutes).withValue(Reminders.METHOD, Reminders.METHOD_ALERT).build(),
            ContentProviderOperation.newAssertQuery(Reminders.CONTENT_URI)
                .withSelection("${Reminders.EVENT_ID}=?", arrayOf(""))
                .withSelectionBackReference(0, eventResult)
                .withValue(Reminders.MINUTES, minutes).withValue(Reminders.METHOD, Reminders.METHOD_ALERT)
                .withExpectedCount(1).build(),
        )
        return try {
            resolver.applyBatch(CalendarContract.AUTHORITY, operations)
                .getOrNull(eventResult)?.uri?.let(ContentUris::parseId)
        } catch (_: OperationApplicationException) {
            null
        } catch (_: RemoteException) {
            null
        }
    }

    private fun assertCalendar(target: CalendarIdentity): ContentProviderOperation {
        val selection = mutableListOf("${BaseColumns._ID}=?", "${Calendars.CALENDAR_ACCESS_LEVEL}>=?")
        val args = mutableListOf(target.calendarId.toString(), Calendars.CAL_ACCESS_EDITOR.toString())
        for ((column, value) in listOf(
            Calendars.ACCOUNT_NAME to target.accountName, Calendars.ACCOUNT_TYPE to target.accountType,
            Calendars.NAME to target.internalName, Calendars.OWNER_ACCOUNT to target.owner,
        )) {
            if (value == null) selection += "$column IS NULL"
            else {
                selection += "$column=?"
                args += value
            }
        }
        return ContentProviderOperation.newAssertQuery(Calendars.CONTENT_URI)
            .withSelection(selection.joinToString(" AND "), args.toTypedArray()).withExpectedCount(1).build()
    }

    override fun update(event: OwnedEvent, fields: Map<Field, Any?>): Boolean {
        val target = ContentValues().apply {
            for ((field, value) in fields) putField(field, value)
        }
        val criteria = mutableListOf(
            "${BaseColumns._ID}=?", "${Events.CALENDAR_ID}=?", "${Events.CUSTOM_APP_PACKAGE}=?",
            "${Events.CUSTOM_APP_URI}=?", "${Events.DELETED}=0",
        )
        val args = mutableListOf(event.id.toString(), event.calendarId.toString(), appId, event.marker)
        val guards = fields.keys.toMutableSet()
        if (guards.any { it == Field.Start || it == Field.End || it == Field.Zone }) {
            guards.addAll(listOf(Field.Start, Field.End, Field.Zone))
        }
        for (field in guards) {
            val previous = event.fields.value(field)
            if (previous == null) {
                criteria += "${column(field)} IS NULL"
            } else {
                criteria += "${column(field)}=?"
                args += previous.toString()
            }
        }
        // CalendarProvider permits conditional writes against the Events collection URI.
        // Selection on the single-event URI is rejected on AOSP.
        return resolver.update(Events.CONTENT_URI, target, criteria.joinToString(" AND "), args.toTypedArray()) == 1
    }

    private fun cursor(uri: Uri, columns: Array<String>, selection: String, values: Array<String>): Cursor =
        resolver.query(uri, columns, selection, values, null)
            ?: throw UnsupportedOperationException("Calendar provider returned no cursor")

    private fun column(field: Field): String = when (field) {
        Field.Title -> Events.TITLE
        Field.Place -> Events.EVENT_LOCATION
        Field.Description -> Events.DESCRIPTION
        Field.Start -> Events.DTSTART
        Field.End -> Events.DTEND
        Field.Zone -> Events.EVENT_TIMEZONE
    }

    private fun ContentValues.putField(field: Field, value: Any?) {
        when (value) {
            null -> putNull(column(field))
            is Long -> put(column(field), value)
            is String -> put(column(field), value)
            else -> error("Unexpected calendar value type")
        }
    }
}

private class LocalCalendarJournal(context: Context,source:String) : CalendarJournal {
    private val scope=MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        .joinToString(""){"%02x".format(it.toInt() and 255)}
    private val path = File(context.noBackupFilesDir, "lecture-radar-calendar-$scope.sqlite")

    fun trackedIds():List<String> = database {db->
        db.rawQuery("SELECT lecture_id FROM event_binding ORDER BY lecture_id",null).use{rows->
            buildList {while(rows.moveToNext())add(rows.getString(0))}
        }
    }
    fun outcome(id:String):CalendarResult? = database {db->
        db.rawQuery("SELECT outcome FROM calendar_outcome WHERE lecture_id=?",arrayOf(id)).use {
            if(it.moveToFirst()) CalendarResult.entries.find {v->v.name==it.getString(0)} else null
        }
    }
    fun setOutcome(id:String,result:CalendarResult) = database {db->
        val values=ContentValues().apply{put("lecture_id",id);put("outcome",result.name)}
        check(db.insertWithOnConflict("calendar_outcome",null,values,SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
    }
    fun handoff(id:String):String? = database {db->
        db.rawQuery("SELECT nonce FROM external_handoff WHERE lecture_id=?",arrayOf(id)).use{if(it.moveToFirst())it.getString(0) else null}
    }
    fun claimHandoff(id:String,nonce:String):Boolean=database {db->
        val values=ContentValues().apply{put("lecture_id",id);put("nonce",nonce)}
        db.insertWithOnConflict("external_handoff",null,values,SQLiteDatabase.CONFLICT_IGNORE)!=-1L
    }
    fun releaseHandoff(id:String,nonce:String)=database {db->db.delete("external_handoff","lecture_id=? AND nonce=?",arrayOf(id,nonce))}

    override fun read(lectureId: String): Binding? =
        database { db ->
            db.rawQuery("SELECT payload FROM event_binding WHERE lecture_id=?", arrayOf(lectureId)).use {
                if (it.moveToFirst()) decode(lectureId, JSONObject(it.getString(0))) else null
            }
        }

    override fun claim(binding: Binding): Boolean =
        database { db ->
            db.insertWithOnConflict("event_binding", null, values(binding), SQLiteDatabase.CONFLICT_IGNORE) != -1L
        }

    override fun save(binding: Binding) {
        database { db ->
            check(db.insertWithOnConflict("event_binding", null, values(binding), SQLiteDatabase.CONFLICT_REPLACE) != -1L)
        }
    }

    fun selection(): CalendarIdentity? =
        database { db ->
            db.rawQuery("SELECT payload FROM chosen_calendar WHERE singleton=1", null).use {
                if (it.moveToFirst()) decodeTarget(JSONObject(it.getString(0))) else null
            }
        }

    fun setSelection(identity: CalendarIdentity) {
        database { db ->
            val data = ContentValues().apply {
                put("singleton", 1)
                put("payload", encodeTarget(identity).toString())
            }
            check(db.insertWithOnConflict("chosen_calendar", null, data, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
        }
    }

    private inline fun <T> database(block: (SQLiteDatabase) -> T): T =
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS event_binding(lecture_id TEXT PRIMARY KEY NOT NULL,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS chosen_calendar(singleton INTEGER PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS calendar_outcome(lecture_id TEXT PRIMARY KEY NOT NULL,outcome TEXT NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS external_handoff(lecture_id TEXT PRIMARY KEY NOT NULL,nonce TEXT NOT NULL)")
            block(db)
        }

    private fun values(binding: Binding) = ContentValues().apply {
        put("lecture_id", binding.lectureId)
        put("payload", JSONObject().apply {
            put("target", encodeTarget(binding.target))
            put("marker", binding.marker)
            put("eventId", binding.eventId ?: JSONObject.NULL)
            put("revision", binding.revision)
            put("cancelled", binding.cancelled)
            put("personalMinutes", binding.personalMinutes ?: JSONObject.NULL)
            put("fields", encodeFields(binding.lastWritten))
        }.toString())
    }

    private fun decode(lectureId: String, value: JSONObject): Binding = Binding(
        lectureId, decodeTarget(value.getJSONObject("target")), value.getString("marker"),
        value.longOrNull("eventId"), value.getLong("revision"),
        decodeFields(value.getJSONObject("fields")), value.longOrNull("personalMinutes")?.toInt(),
        value.getBoolean("cancelled"),
    )

    private fun encodeTarget(target: CalendarIdentity): JSONObject = JSONObject().apply {
        put("id", target.calendarId)
        put("accountName", target.accountName ?: JSONObject.NULL)
        put("accountType", target.accountType ?: JSONObject.NULL)
        put("internalName", target.internalName ?: JSONObject.NULL)
        put("owner", target.owner ?: JSONObject.NULL)
    }

    private fun decodeTarget(value: JSONObject): CalendarIdentity = CalendarIdentity(
        value.getLong("id"), value.stringOrNull("accountName"), value.stringOrNull("accountType"),
        value.stringOrNull("internalName"), value.stringOrNull("owner"),
    )

    private fun encodeFields(fields: EventFields): JSONObject = JSONObject().apply {
        for (field in Field.entries) put(field.name, fields.value(field) ?: JSONObject.NULL)
    }

    private fun decodeFields(value: JSONObject): EventFields = EventFields(
        value.stringOrNull(Field.Title.name), value.stringOrNull(Field.Place.name),
        value.stringOrNull(Field.Description.name), value.longOrNull(Field.Start.name),
        value.longOrNull(Field.End.name), value.stringOrNull(Field.Zone.name),
    )

    private fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else getString(key)
    private fun JSONObject.longOrNull(key: String): Long? = if (isNull(key)) null else getLong(key)
}
