package com.boox.day.data.db

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import com.boox.day.diagnostics.Log
import com.boox.day.TAG
import com.boox.day.data.PagePersistenceGate
import com.boox.day.data.UnsavedStrokes
import com.boox.day.data.model.PageBackgrounds
import java.util.Collections
import java.util.Date
import java.util.UUID

/**
 * DayPage maps a calendar date to one or more Pages.
 * This is the core data model for BooxDay - each day can have multiple pages of notes.
 * All stroke/image data is stored in the associated Page entities.
 */
@Entity
data class DayPage(
    @PrimaryKey val date: String,  // Format: "yyyy-MM-dd" (e.g., "2025-11-24")
    val pageIds: List<String> = listOf(),  // List of page IDs for this date
    val openPageId: String? = null,  // Currently open page for this date
    val createdAt: Date = Date(),
    val updatedAt: Date = Date()
)

/**
 * Data class for page info within a day
 */
data class DayPageInfo(
    val date: String,
    val pageIds: List<String>,
    val openPageId: String?,
    val currentIndex: Int,
    val totalPages: Int
)

/** Relative to the page actually on screen. Only Next from the last page can append. */
internal fun DayPage.navigationIndex(fromId: String, step: Int, selectedId: String?): Int? {
    val from = pageIds.indexOf(fromId)
    if (from < 0) return null
    val target = when {
        selectedId != null -> pageIds.indexOf(selectedId)
        step == -1 || step == 1 -> from + step
        else -> return null
    }
    return target.takeIf { it in 0..pageIds.size && it != from }
}

@Dao
interface DayPageDao {
    @Query("SELECT * FROM daypage WHERE date = :date")
    fun getByDate(date: String): DayPage?

    @Query("SELECT * FROM daypage WHERE date = :date")
    fun getByDateLive(date: String): LiveData<DayPage?>

    @Query("SELECT * FROM daypage ORDER BY date DESC")
    fun getAll(): LiveData<List<DayPage>>

    // Get all day pages synchronously (for backup export)
    @Query("SELECT * FROM daypage ORDER BY date DESC")
    fun getAllDayPages(): List<DayPage>

    @Query("SELECT * FROM daypage WHERE date LIKE :yearMonth || '%'")
    fun getAllForMonth(yearMonth: String): List<DayPage>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(dayPage: DayPage)

    @Update
    fun update(dayPage: DayPage)

    @Query("UPDATE daypage SET openPageId = :pageId, updatedAt = :updatedAt WHERE date = :date")
    fun setOpenPageId(date: String, pageId: String, updatedAt: Date = Date())

    @Query("UPDATE daypage SET pageIds = :pageIds, updatedAt = :updatedAt WHERE date = :date")
    fun setPageIds(date: String, pageIds: List<String>, updatedAt: Date = Date())

    @Query("DELETE FROM daypage WHERE date = :date")
    fun delete(date: String)

    // Find date by searching pageIds (uses LIKE since pageIds is stored as JSON list)
    @Query("SELECT date FROM daypage WHERE pageIds LIKE '%' || :pageId || '%' LIMIT 1")
    fun getDateByPageId(pageId: String): String?
}

class DayPageRepository(context: Context) {
    private val appContext = context.applicationContext
    private val db = AppDatabase.getDatabase(context)
    private val dayPageDao = db.dayPageDao()
    private val pageDao = db.pageDao()
    private val strokeDao = db.strokeDao()
    private val imageDao = db.ImageDao()
    private val textAnnotationDao = db.textAnnotationDao()

    companion object {
        private const val LOCAL_TAG = "DayPageRepo"
    }

    // PERFORMANCE: LRU cache for page IDs by date (saves DB queries on day switching)
    // Thread-safe: Wrapped with synchronizedMap for concurrent access from main/background threads
    private val pageIdCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean {
                return size > 60  // Cache ~2 months of page IDs
            }
        }
    )

    /**
     * Invalidate page ID cache for a specific date or all dates.
     * Call this when pages are created/deleted.
     */
    fun invalidatePageCache(date: String? = null) {
        if (date != null) {
            pageIdCache.remove(date)
        } else {
            pageIdCache.clear()
        }
    }

    /**
     * Non-suspending cache lookup for fast day switching.
     */
    fun getCachedPageIdForDate(date: String): String? {
        return pageIdCache[date]
    }

    /**
     * Pre-warm the page ID cache for all dates in a month.
     * Called when month changes to speed up day switching.
     * @param yearMonth Format: "yyyy-MM" (e.g., "2025-12")
     */
    fun preWarmCacheForMonth(yearMonth: String) {
        val start = System.currentTimeMillis()
        val dayPages = dayPageDao.getAllForMonth(yearMonth)
        dayPages.forEach { dayPage ->
            if (dayPage.pageIds.isNotEmpty()) {
                val pageId = dayPage.openPageId ?: dayPage.pageIds.first()
                pageIdCache[dayPage.date] = pageId
            }
        }
        Log.i(LOCAL_TAG, "PERF: preWarmCacheForMonth $yearMonth - cached ${dayPages.size} dates (${System.currentTimeMillis() - start}ms)")
    }

    /**
     * Get or create the first page for the given date.
     * If no page exists for this date, creates a new one.
     * Returns the page ID of the currently open page.
     */
    fun getOrCreatePageForDate(date: String): String {
        val start = System.currentTimeMillis()

        // PERFORMANCE: Check cache first
        pageIdCache[date]?.let { cachedPageId ->
            Log.i(LOCAL_TAG, "PERF: getOrCreatePageForDate CACHE HIT for $date (0ms)")
            return cachedPageId
        }

        val background = PageBackgrounds.forNewPage(appContext)
        val pageId = db.runInTransaction<String> {
            val existing = dayPageDao.getByDate(date)
            if (existing != null && existing.pageIds.isNotEmpty()) {
                return@runInTransaction existing.openPageId ?: existing.pageIds.first()
            }
            val newPage = Page(
                id = UUID.randomUUID().toString(),
                background = background,
                backgroundType = "native"
            )
            pageDao.create(newPage)
            dayPageDao.insert(
                DayPage(
                    date = date,
                    pageIds = listOf(newPage.id),
                    openPageId = newPage.id
                )
            )
            newPage.id
        }

        // Publish cache only after transaction commit
        pageIdCache[date] = pageId
        Log.i(LOCAL_TAG, "PERF: getOrCreatePageForDate CACHE MISS for $date (${System.currentTimeMillis() - start}ms)")
        return pageId
    }

    /**
     * Get page info for a date (for toolbar display)
     */
    fun getPageInfoForDate(date: String): DayPageInfo? {
        val dayPage = dayPageDao.getByDate(date) ?: return null
        if (dayPage.pageIds.isEmpty()) return null

        val openPageId = dayPage.openPageId ?: dayPage.pageIds.first()
        val currentIndex = dayPage.pageIds.indexOf(openPageId).coerceAtLeast(0)

        return DayPageInfo(
            date = date,
            pageIds = dayPage.pageIds,
            openPageId = openPageId,
            currentIndex = currentIndex,
            totalPages = dayPage.pageIds.size
        )
    }

    /**
     * Get page count for a date
     */
    fun getPageCount(date: String): Int {
        return dayPageDao.getByDate(date)?.pageIds?.size ?: 0
    }


    /**
     * Get current page index (0-based)
     */
    fun getOpenPageIndex(date: String): Int {
        val dayPage = dayPageDao.getByDate(date) ?: return 0
        val openPageId = dayPage.openPageId ?: return 0
        return dayPage.pageIds.indexOf(openPageId).coerceAtLeast(0)
    }

    /**
     * Create a new page for a date and add it at the end.
     * Returns the new page ID.
     *
     * @throws IllegalStateException if date doesn't exist in database
     */
    fun createNewPageForDate(date: String): String {
        val background = PageBackgrounds.forNewPage(appContext)
        val (newPageId, totalPages) = db.runInTransaction<Pair<String, Int>> {
            val dayPage = dayPageDao.getByDate(date)
                ?: throw IllegalStateException("Cannot add page to non-existent date: $date")

            val newPage = Page(
                id = UUID.randomUUID().toString(),
                background = background,
                backgroundType = "native"
            )
            pageDao.create(newPage)

            val updatedPageIds = dayPage.pageIds + newPage.id
            dayPageDao.setPageIds(date, updatedPageIds)
            dayPageDao.setOpenPageId(date, newPage.id)
            newPage.id to updatedPageIds.size
        }

        pageIdCache[date] = newPageId
        Log.i(TAG, "DayPageRepository: Created new page $newPageId for date $date (now $totalPages pages)")
        return newPageId
    }

    /**
     * Set the currently open page for a date
     */
    fun setOpenPageId(date: String, pageId: String) {
        dayPageDao.setOpenPageId(date, pageId)
        // Update cache with new open page
        pageIdCache[date] = pageId
    }

    /** Resolve and commit an arrow or thumbnail tap against the same page list. Called on the page writer. */
    internal fun navigate(
        date: String, fromId: String, step: Int, selectedId: String?, stillRequested: () -> Boolean
    ): DayPageInfo? {
        val info = db.runInTransaction<DayPageInfo?> {
            // The screen may have changed while Room waited for another writer.
            if (!stillRequested()) return@runInTransaction null
            val day = dayPageDao.getByDate(date) ?: return@runInTransaction null
            val index = day.navigationIndex(fromId, step, selectedId) ?: return@runInTransaction null
            val ids = if (index == day.pageIds.size) {
                val previous = pageDao.getById(fromId) ?: return@runInTransaction null
                // A continuation belongs to the same meeting from its very first committed version.
                val next = Page(background = PageBackgrounds.forNewPage(appContext), linkedEventId = previous.linkedEventId)
                pageDao.create(next)
                (day.pageIds + next.id).also { dayPageDao.setPageIds(date, it) }
            } else {
                day.pageIds
            }
            dayPageDao.setOpenPageId(date, ids[index])
            // Throw to roll back the entire change, including a newly appended page.
            if (!stillRequested()) throw kotlin.coroutines.cancellation.CancellationException("Page navigation superseded")
            DayPageInfo(date, ids, ids[index], index, ids.size)
        }
        info?.openPageId?.let { pageIdCache[date] = it }
        return info
    }

    /**
     * Get page at specific index
     */
    fun getPageAtIndex(date: String, index: Int): String? {
        val dayPage = dayPageDao.getByDate(date) ?: return null
        return dayPage.pageIds.getOrNull(index)
    }

    /**
     * Get the next page ID for a date. Returns null if on the last page.
     */
    fun getNextPageId(date: String): String? {
        val dayPage = dayPageDao.getByDate(date) ?: return null
        val currentIndex = dayPage.pageIds.indexOf(dayPage.openPageId)
        if (currentIndex < 0 || currentIndex >= dayPage.pageIds.size - 1) return null
        return dayPage.pageIds[currentIndex + 1]
    }

    /**
     * Get the previous page ID for a date. Returns null if on the first page.
     */
    fun getPreviousPageId(date: String): String? {
        val dayPage = dayPageDao.getByDate(date) ?: return null
        val currentIndex = dayPage.pageIds.indexOf(dayPage.openPageId)
        if (currentIndex <= 0) return null
        return dayPage.pageIds[currentIndex - 1]
    }

    /**
     * Remove a page from a date.
     * Also deletes the Page entity and its strokes/images.
     * Returns the page ID to navigate to after deletion, or null if no pages left.
     */
    fun removePage(date: String, pageId: String): String? {
        return PagePersistenceGate.withDelete(pageId) {
            val newOpenPageId = db.runInTransaction<String?> {
                val dayPage = dayPageDao.getByDate(date) ?: return@runInTransaction null
                val currentIndex = dayPage.pageIds.indexOf(pageId)
                if (currentIndex < 0) return@runInTransaction null

                // Delete strokes, images, and text annotations for this page
                UnsavedStrokes.retire(db, pageId)
                strokeDao.deleteAllForPage(pageId)
                imageDao.deleteAllForPage(pageId)
                textAnnotationDao.deleteAllForPage(pageId)

                // Delete the page entity
                pageDao.delete(pageId)

                // Remove from pageIds list
                val updatedPageIds = dayPage.pageIds.filterNot { it == pageId }
                if (updatedPageIds.isEmpty()) {
                    dayPageDao.delete(date)
                    return@runInTransaction null
                }

                val nextOpen = if (currentIndex > 0) updatedPageIds[currentIndex - 1] else updatedPageIds.first()
                dayPageDao.setPageIds(date, updatedPageIds)
                dayPageDao.setOpenPageId(date, nextOpen)
                nextOpen
            }

            UnsavedStrokes.dropPage(pageId)
            // Update cache strictly after transaction commit (including clearing when last page was removed)
            if (newOpenPageId == null) {
                pageIdCache.remove(date)
                Log.i(TAG, "DayPageRepository: Removed last page $pageId from date $date, deleted DayPage")
            } else {
                pageIdCache[date] = newOpenPageId
                Log.i(TAG, "DayPageRepository: Removed page $pageId from date $date, open=$newOpenPageId")
            }
            newOpenPageId
        }
    }

    /**
     * Reorder pages for a date.
     * @param date The date to reorder pages for
     * @param newPageIds The new ordered list of page IDs (must contain same IDs as current)
     */
    fun reorderPages(date: String, newPageIds: List<String>) {
        val dayPage = dayPageDao.getByDate(date) ?: return

        // Validate: new list must contain exactly the same page IDs
        if (dayPage.pageIds.toSet() != newPageIds.toSet()) {
            Log.e(LOCAL_TAG, "reorderPages: page IDs mismatch - aborting")
            return
        }

        dayPageDao.setPageIds(date, newPageIds)
        invalidatePageCache(date)
        Log.i(LOCAL_TAG, "Reordered pages for $date: $newPageIds")
    }

    /**
     * Clear all content from a page (strokes and images) without deleting the page
     */
    fun clearPageContent(pageId: String) {
        // A delayed retry must not restore ink after Clear All, including off-screen pages.
        PagePersistenceGate.withWrite(pageId) {
            db.runInTransaction {
                UnsavedStrokes.retire(db, pageId)
                strokeDao.deleteAllForPage(pageId)
                imageDao.deleteAllForPage(pageId)
                textAnnotationDao.deleteAllForPage(pageId)
            }
            UnsavedStrokes.dropPage(pageId)
        }
        Log.i(TAG, "DayPageRepository: Cleared content from page $pageId (strokes, images, text annotations)")
    }

    /**
     * Check if a page has any content (strokes, images, or text annotations)
     * PERFORMANCE: Uses single combined query instead of 3 sequential queries.
     */
    fun pageHasContent(pageId: String): Boolean {
        return strokeDao.pageHasAnyContent(pageId)
    }

    /**
     * Check if any page for a date has content
     */
    fun dateHasContent(date: String): Boolean {
        val dayPage = dayPageDao.getByDate(date) ?: return false
        return dayPage.pageIds.any { pageHasContent(it) }
    }

    fun getByDate(date: String): DayPage? {
        return dayPageDao.getByDate(date)
    }

    fun getByDateLive(date: String): LiveData<DayPage?> {
        return dayPageDao.getByDateLive(date)
    }

    /**
     * Get all dates with notes for a month.
     * Checks all pages for each date to see if any have content.
     * OPTIMIZED: Uses batch queries to avoid N+1 problem.
     */
    fun getDatesWithNotesForMonthSync(yearMonth: String): List<String> {
        val start = System.currentTimeMillis()
        val dayPages = dayPageDao.getAllForMonth(yearMonth)
        
        // 1. Collect all page IDs for the month
        val allPageIds = dayPages.flatMap { it.pageIds }.distinct()
        
        if (allPageIds.isEmpty()) return emptyList()

        // 2. Batch check for content (3 queries instead of N*3)
        // Split into chunks of 900 to avoid SQLite variable limit (999)
        val activePageIds = mutableSetOf<String>()
        val chunks = allPageIds.chunked(900)
        
        for (chunk in chunks) {
            val pagesWithStrokes = strokeDao.getPagesWithStrokes(chunk)
            val pagesWithImages = imageDao.getPagesWithImages(chunk)
            val pagesWithText = textAnnotationDao.getPagesWithTextAnnotations(chunk)
            
            activePageIds.addAll(pagesWithStrokes)
            activePageIds.addAll(pagesWithImages)
            activePageIds.addAll(pagesWithText)
        }
        
        // 3. Map back to dates
        val result = dayPages.filter { dayPage ->
            dayPage.pageIds.any { pageId -> activePageIds.contains(pageId) }
        }.map { it.date }
        
        Log.d(LOCAL_TAG, "PERF: getDatesWithNotesForMonthSync optimized - ${dayPages.size} days, ${allPageIds.size} pages -> ${result.size} active (${System.currentTimeMillis() - start}ms)")
        return result
    }

    fun delete(date: String) {
        val pageIds = dayPageDao.getByDate(date)?.pageIds.orEmpty()
        fun deleteAllLocked(index: Int) {
            if (index >= pageIds.size) {
                db.runInTransaction {
                    val freshIds = dayPageDao.getByDate(date)?.pageIds.orEmpty()
                    freshIds.forEach { pageId ->
                        UnsavedStrokes.retire(db, pageId)
                        strokeDao.deleteAllForPage(pageId)
                        imageDao.deleteAllForPage(pageId)
                        textAnnotationDao.deleteAllForPage(pageId)
                        pageDao.delete(pageId)
                    }
                    dayPageDao.delete(date)
                }
                return
            }
            PagePersistenceGate.withDelete(pageIds[index]) {
                deleteAllLocked(index + 1)
            }
        }
        deleteAllLocked(0)
        pageIds.forEach(UnsavedStrokes::dropPage)
        pageIdCache.remove(date)
    }

    /**
     * Find the date that contains a specific page ID.
     * Returns null if the page is not part of any DayPage.
     */
    fun getDateByPageId(pageId: String): String? {
        return dayPageDao.getDateByPageId(pageId)
    }

    /**
     * Get the page index within a day (0-based).
     * Returns null if page is not found in any day.
     */
    fun getPageIndexForDay(pageId: String): Int? {
        val date = getDateByPageId(pageId) ?: return null
        val dayPage = dayPageDao.getByDate(date) ?: return null
        val index = dayPage.pageIds.indexOf(pageId)
        return if (index >= 0) index else null
    }
}
