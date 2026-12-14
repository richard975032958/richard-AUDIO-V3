package com.offline.player

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.room.*
import kotlinx.coroutines.flow.Flow

data class Song(val id: Long, val title: String, val artist: String, val album: String, val folder: String, val added: Long)

fun songUri(id: Long) = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

fun scan(c: Context): List<Song> {
    val cols = arrayOf("_id", "title", "artist", "album", "relative_path", "date_added")
    val out = mutableListOf<Song>()
    c.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols, "duration > 5000", null, null)?.use {
        while (it.moveToNext()) out += Song(it.getLong(0), it.getString(1) ?: "Unknown", it.getString(2) ?: "Unknown",
            it.getString(3) ?: "Unknown", it.getString(4) ?: "/", it.getLong(5))
    }
    return out
}

// list is "fav", "recent" or "pl:<playlist name>"
@Entity(primaryKeys = ["list", "songId"])
data class Mark(val list: String, val songId: Long, val time: Long = System.currentTimeMillis())

@Entity
data class Edit(@PrimaryKey val songId: Long, val title: String, val artist: String, val album: String)

@Dao
interface Store {
    @Query("SELECT * FROM Mark ORDER BY time") fun marks(): Flow<List<Mark>>
    @Query("SELECT * FROM Edit") fun edits(): Flow<List<Edit>>
    @Upsert suspend fun add(m: Mark)
    @Delete suspend fun remove(m: Mark)
    @Upsert suspend fun save(e: Edit)
}

@Database(entities = [Mark::class, Edit::class], version = 1, exportSchema = false)
abstract class Db : RoomDatabase() {
    abstract fun store(): Store
    companion object {
        private var db: Db? = null
        fun get(c: Context) = (db ?: Room.databaseBuilder(c.applicationContext, Db::class.java, "player.db").build().also { db = it }).store()
    }
}
