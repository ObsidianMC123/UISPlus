package vn.uisplus.notes

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.serialization.json.Json

/**
 * v1.10.1: "Chup bang" bang app Camera GOC cua may (MIUI: che do Dem, 48MP, hen gio, Pro...).
 *
 * Luong: bam nut -> ghi "phien chup" (note + moc gio) vao SharedPreferences -> mo app Camera day du
 * (INTENT_ACTION_STILL_IMAGE_CAMERA, khong phai che do chup-1-tam cua TakePicture) -> anh chup bao
 * nhieu tam cung duoc -> quay lai UISPlus: ON_RESUME quet MediaStore tim anh trong DCIM chup tu moc
 * gio do, CHEP vao kho ghi bai (anh goc van nam trong Thu vien). Phien song toi khi dong editor nen
 * chup -> quay lai -> chup tiep deu duoc, anh da lay roi khong lay lai (nho id MediaStore).
 * Phien luu ca JSON cua note -> app bi he thong kill luc dang o Camera van mo lai dung ghi bai.
 */
object CameraGrab {
    private const val PREF = "notes_cam"
    private const val MAX_AGE_MS = 6 * 3600_000L
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    data class Session(val note: Note, val since: Long, val taken: Set<Long>)

    /** Quyen doc anh can xin: Android 13+ READ_MEDIA_IMAGES, cu hon READ_EXTERNAL_STORAGE. */
    val permission: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    /** Chi tinh quyen DAY DU - Android 14 "chi chon vai anh" khong thay duoc anh moi chup. */
    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun session(ctx: Context): Session? {
        val p = prefs(ctx)
        val since = p.getLong("since", 0L)
        val raw = p.getString("note", null) ?: return null
        if (since <= 0 || System.currentTimeMillis() - since > MAX_AGE_MS) { clear(ctx); return null }
        val note = runCatching { json.decodeFromString(Note.serializer(), raw) }.getOrNull() ?: run { clear(ctx); return null }
        val taken = p.getStringSet("taken", emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet()
        return Session(note, since, taken)
    }

    fun clear(ctx: Context) { prefs(ctx).edit().clear().apply() }

    /** Cap nhat ban sao note trong phien (de khoi phuc sau khi bi kill co du anh/chu moi nhat). */
    fun updateNote(ctx: Context, n: Note) {
        val p = prefs(ctx)
        if (p.getString("note", null) == null) return
        p.edit().putString("note", json.encodeToString(Note.serializer(), n)).apply()
    }

    private fun markTaken(ctx: Context, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val p = prefs(ctx)
        val cur = p.getStringSet("taken", emptySet()).orEmpty().toMutableSet()
        cur += ids.map { it.toString() }
        p.edit().putStringSet("taken", cur).commit()
    }

    /**
     * Mo app Camera goc. Neu da co phien cho dung note nay thi giu moc gio cu (chup them dot nua).
     * Tra ve false neu may khong co app camera xu ly duoc.
     */
    fun launch(ctx: Context, n: Note): Boolean {
        val old = session(ctx)
        val keep = old != null && old.note.id == n.id
        val e = prefs(ctx).edit().putString("note", json.encodeToString(Note.serializer(), n))
        if (!keep) e.putLong("since", System.currentTimeMillis()).remove("taken")
        e.commit()
        val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        return try {
            ctx.startActivity(i)
            true
        } catch (_: ActivityNotFoundException) {
            if (!keep) clear(ctx)
            false
        } catch (_: SecurityException) {
            if (!keep) clear(ctx)
            false
        }
    }

    data class Shot(val id: Long, val uri: Uri, val addedSec: Long)

    /** Anh trong DCIM (tru Screenshots) them vao tu luc `sinceMs`, cu truoc moi sau. */
    fun query(ctx: Context, sinceMs: Long): List<Shot> {
        val col = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val sinceSec = sinceMs / 1000 - 2
        val pathCol = if (Build.VERSION.SDK_INT >= 29) MediaStore.Images.Media.RELATIVE_PATH else @Suppress("DEPRECATION") MediaStore.Images.Media.DATA
        val pathLike = if (Build.VERSION.SDK_INT >= 29) "DCIM/%" else "%/DCIM/%"
        val sel = "${MediaStore.Images.Media.DATE_ADDED} >= ? AND $pathCol LIKE ? AND $pathCol NOT LIKE ?"
        val args = arrayOf(sinceSec.toString(), pathLike, "%creenshot%")
        val out = ArrayList<Shot>()
        ctx.contentResolver.query(
            col,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED),
            sel, args, "${MediaStore.Images.Media.DATE_ADDED} ASC, ${MediaStore.Images.Media._ID} ASC",
        )?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val iAdd = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                out += Shot(id, ContentUris.withAppendedId(col, id), c.getLong(iAdd))
            }
        }
        return out
    }

    /**
     * Lay anh moi cua phien vao kho ghi bai (chay o IO). Tra ve ten file anh da chep.
     * Anh da lay o lan truoc (id MediaStore) bi bo qua.
     */
    @Synchronized
    fun collect(ctx: Context, noteId: String): List<String> {
        val s = session(ctx) ?: return emptyList()
        if (s.note.id != noteId || !hasPermission(ctx)) return emptyList()
        val fresh = runCatching { query(ctx, s.since) }.getOrDefault(emptyList()).filter { it.id !in s.taken }
        if (fresh.isEmpty()) return emptyList()
        val names = ArrayList<String>()
        val done = ArrayList<Long>()
        for (shot in fresh) {
            val name = NoteStore.importUri(ctx, shot.uri) ?: continue
            if (NoteStore.photoFile(ctx, name).length() <= 0) { NoteStore.deletePhoto(ctx, name); continue }
            names += name
            done += shot.id
        }
        markTaken(ctx, done)
        return names
    }
}
