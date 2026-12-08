package com.boox.day.data.db

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import com.boox.day.data.model.BackgroundType
import java.util.Date
import java.util.UUID

@Entity(
    foreignKeys = [ForeignKey(
        entity = Folder::class,
        parentColumns = arrayOf("id"),
        childColumns = arrayOf("parentFolderId"),
        onDelete = ForeignKey.CASCADE
    ), ForeignKey(
        entity = Notebook::class,
        parentColumns = arrayOf("id"),
        childColumns = arrayOf("notebookId"),
        onDelete = ForeignKey.CASCADE
    )]
)
data class Page(
    @PrimaryKey val id: String = UUID.randomUUID().toString(), val scroll: Int = 0,
    @ColumnInfo(index = true) val notebookId: String? = null,
    @ColumnInfo(defaultValue = "blank") val background: String = "blank", // path or native subtype
    @ColumnInfo(defaultValue = "native") val backgroundType: String = "native", // image, imageRepeating, coverImage, native
    @ColumnInfo(index = true) val parentFolderId: String? = null,
    @ColumnInfo(index = true) val linkedEventId: String? = null, // Google Calendar event ID for event-linked memos
    @ColumnInfo(defaultValue = "NULL") val authorCanvasWidth: Int? = null,
    @ColumnInfo(defaultValue = "NULL") val authorCanvasHeight: Int? = null,
    @ColumnInfo(defaultValue = "NULL") val authorDpi: Int? = null,
    val createdAt: Date = Date(), val updatedAt: Date = Date()
)

/**
 * The ppi this page was written at, or null when nobody recorded one. Read this, never
 * [Page.authorDpi] itself: older builds saved the app's layout density there (385 on a 300 ppi panel).
 */
val Page.writtenPpi: Int? get() = com.boox.day.compat.DevicePanel.writtenPpi(authorDpi)

data class PageWithStrokes(
    @Embedded val page: Page, @Relation(
        parentColumn = "id", entityColumn = "pageId", entity = Stroke::class
    ) val strokes: List<Stroke>
)

data class PageWithImages(
    @Embedded val page: Page, @Relation(
        parentColumn = "id", entityColumn = "pageId", entity = Image::class
    ) val images: List<Image>
)


// DAO
@Dao
interface PageDao {
    @Query("SELECT * FROM page WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<Page>

    @Query("SELECT * FROM page WHERE id = (:pageId)")
    fun getById(pageId: String): Page?

    @Transaction
    @Query("SELECT * FROM page WHERE id =:pageId")
    fun getPageWithStrokesById(pageId: String): PageWithStrokes

    @Transaction
    @Query("SELECT * FROM page WHERE id =:pageId")
    suspend fun getPageWithStrokesByIdSuspend(pageId: String): PageWithStrokes

    @Transaction
    @Query("SELECT * FROM page WHERE id =:pageId")
    fun getPageWithImagesById(pageId: String): PageWithImages

    @Query("UPDATE page SET scroll=:scroll WHERE id =:pageId")
    fun updateScroll(pageId: String, scroll: Int)

    @Query("SELECT * FROM page WHERE notebookId is null AND parentFolderId is :folderId")
    fun getSinglePagesInFolder(folderId: String? = null): LiveData<List<Page>>

    @Insert
    fun create(page: Page): Long

    @Update
    fun update(page: Page)

    @Query("DELETE FROM page WHERE id = :pageId")
    fun delete(pageId: String)

    // Get all pages (for backup export)
    @Query("SELECT * FROM page")
    fun getAllPages(): List<Page>

    // Event-linked memo queries
    @Query("SELECT * FROM page WHERE linkedEventId = :eventId LIMIT 1")
    suspend fun getByLinkedEventId(eventId: String): Page?

    /** Every page of a meeting's notes (meeting mode, Oct 2026: notes can run over several pages) */
    @Query("SELECT * FROM page WHERE linkedEventId = :eventId")
    suspend fun getAllByLinkedEventId(eventId: String): List<Page>

    @Query("SELECT linkedEventId FROM page WHERE linkedEventId IS NOT NULL")
    suspend fun getAllLinkedEventIds(): List<String>

    /** An event took a new id (a tablet event pushed to a service): its notes follow it. */
    @Query("UPDATE page SET linkedEventId = :newId WHERE linkedEventId = :oldId")
    suspend fun relinkEvent(oldId: String, newId: String)

    @Query("UPDATE page SET linkedEventId = :eventId WHERE id = :pageId")
    suspend fun setLinkedEventId(pageId: String, eventId: String)

    @Query("UPDATE page SET linkedEventId = NULL WHERE id = :pageId")
    suspend fun clearLinkedEventId(pageId: String)

    @Query("UPDATE page SET updatedAt = :updatedAt WHERE id = :pageId")
    fun updateUpdatedAt(pageId: String, updatedAt: Date = Date())

    @Query("UPDATE page SET authorCanvasWidth = :width, authorCanvasHeight = :height, authorDpi = :dpi WHERE id = :pageId")
    fun updateAuthorDimensions(pageId: String, width: Int, height: Int, dpi: Int)
}

class PageRepository(context: Context) {
    var db = AppDatabase.getDatabase(context).pageDao()

    fun create(page: Page): Long {
        return db.create(page)
    }

    fun updateScroll(id: String, scroll: Int) {
        return db.updateScroll(id, scroll)
    }

    fun getById(pageId: String): Page? {
        return db.getById(pageId)
    }

    fun getByIds(ids: List<String>): List<Page> {
        return db.getByIds(ids)
    }

    fun getWithStrokeById(pageId: String): PageWithStrokes {
        return db.getPageWithStrokesById(pageId)
    }

    suspend fun getWithStrokeByIdSuspend(pageId: String): PageWithStrokes {
        return db.getPageWithStrokesByIdSuspend(pageId)
    }

    fun getWithImageById(pageId: String): PageWithImages {
        return db.getPageWithImagesById(pageId)
    }

    fun getSinglePagesInFolder(folderId: String? = null): LiveData<List<Page>> {
        return db.getSinglePagesInFolder(folderId)
    }

    fun update(page: Page) {
        return db.update(page)
    }

    fun delete(pageId: String) {
        return db.delete(pageId)
    }

    // Event-linked memo methods
    suspend fun getByLinkedEventId(eventId: String): Page? {
        return db.getByLinkedEventId(eventId)
    }

    suspend fun getAllByLinkedEventId(eventId: String): List<Page> {
        return db.getAllByLinkedEventId(eventId)
    }

    suspend fun getAllLinkedEventIds(): Set<String> {
        return db.getAllLinkedEventIds().toSet()
    }

    suspend fun setLinkedEventId(pageId: String, eventId: String) {
        db.setLinkedEventId(pageId, eventId)
    }

    suspend fun clearLinkedEventId(pageId: String) {
        db.clearLinkedEventId(pageId)
    }

    fun updateUpdatedAt(pageId: String) {
        db.updateUpdatedAt(pageId, java.util.Date())
    }
}

fun Page.getBackgroundType(): BackgroundType {
    return BackgroundType.fromKey(backgroundType)
}