package com.boox.day.devicesync

import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.ConnectedAccountEntity
import com.boox.day.data.model.ProviderId
import kotlinx.coroutines.runBlocking

/**
 * Portable `Page.linkedEventId` encoder & resolver (§4.6).
 *
 * CalDAV event IDs embed a random per-device `ConnectedAccountEntity.id`
 * (`"caldav:<accountId>:<hrefHash>[:<occurrence>]"`). Exporting a typed [PortableLinkedEventRef]
 * lets peer tablets rebind meeting memos seamlessly to their own `ConnectedAccountEntity.id`,
 * or preserve the unresolved ref in `sync_entity_meta.extraMetaJson` until that account is added.
 */
object PortableEventRef {

    const val KIND_LOCAL = "LOCAL"
    const val KIND_GOOGLE = "GOOGLE"
    const val KIND_OUTLOOK = "OUTLOOK"
    const val KIND_CALDAV = "CALDAV"
    const val KIND_RAW = "RAW"

    /** Converts a local [linkedEventId] into a portable cross-device reference. */
    fun export(
        linkedEventId: String?,
        localEventIds: Set<String>,
        calendarEventsById: Map<String, Pair<String, String>>, // eventId -> (providerId, accountEmail)
        accountsById: Map<String, ConnectedAccountEntity>
    ): PortableLinkedEventRef? {
        val raw = linkedEventId?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        // 1. CalDAV structured ID: "caldav:<accountId>:<hrefHash>[:<occurrence>]"
        if (raw.startsWith("caldav:")) {
            val parts = raw.split(':', limit = 4)
            if (parts.size >= 3) {
                val accountId = parts[1]
                val hrefHash = parts[2]
                val occurrence = parts.getOrNull(3)?.takeIf { it.isNotEmpty() }
                val account = accountsById[accountId]
                if (account != null) {
                    return PortableLinkedEventRef(
                        kind = KIND_CALDAV,
                        serverUrl = account.serverUrl,
                        accountEmail = account.email,
                        hrefHash = hrefHash,
                        occurrence = occurrence
                    )
                }
            }
            return PortableLinkedEventRef(kind = KIND_RAW, rawEventId = raw)
        }

        // 2. Truly local-only event
        if (raw in localEventIds) {
            return PortableLinkedEventRef(kind = KIND_LOCAL, localEventId = raw)
        }

        // 3. Cached Google / Outlook event
        val cached = calendarEventsById[raw]
        if (cached != null) {
            val (providerId, accountEmail) = cached
            return when (providerId) {
                ProviderId.GOOGLE.key -> PortableLinkedEventRef(
                    kind = KIND_GOOGLE,
                    providerEventId = raw,
                    accountEmail = accountEmail.takeIf { it.isNotBlank() }
                )
                ProviderId.OUTLOOK.key -> PortableLinkedEventRef(
                    kind = KIND_OUTLOOK,
                    providerEventId = raw,
                    accountEmail = accountEmail.takeIf { it.isNotBlank() }
                )
                else -> PortableLinkedEventRef(kind = KIND_RAW, rawEventId = raw)
            }
        }

        return PortableLinkedEventRef(kind = KIND_RAW, rawEventId = raw)
    }

    /**
     * Resolves a portable [ref] to this device's local `Page.linkedEventId`.
     * Returns `null` for an unresolved CalDAV account (caller stores [ref] in `sync_entity_meta.extraMetaJson`
     * so [rebindUnresolvedCalDavRefs] can attach it once the user connects that CalDAV account).
     */
    fun resolve(
        ref: PortableLinkedEventRef?,
        accounts: List<ConnectedAccountEntity>
    ): String? {
        if (ref == null) return null
        return when (ref.kind) {
            KIND_LOCAL -> ref.localEventId
            KIND_GOOGLE -> ref.providerEventId
            KIND_OUTLOOK -> ref.providerEventId
            KIND_CALDAV -> {
                val serverUrl = ref.serverUrl.orEmpty()
                val email = ref.accountEmail.orEmpty()
                val hrefHash = ref.hrefHash?.takeIf { it.isNotBlank() } ?: return null
                val localAccount = accounts.firstOrNull {
                    it.isActive &&
                        it.providerId == ProviderId.CALDAV.key &&
                        it.serverUrl.equals(serverUrl, ignoreCase = true) &&
                        it.email.equals(email, ignoreCase = true)
                } ?: return null
                "caldav:${localAccount.id}:$hrefHash" + (ref.occurrence?.let { ":$it" } ?: "")
            }
            KIND_RAW -> ref.rawEventId
            else -> ref.rawEventId ?: ref.providerEventId ?: ref.localEventId
        }
    }

    /**
     * Rebinds any pages whose CalDAV [PortableLinkedEventRef] was saved in `sync_entity_meta.extraMetaJson`
     * before the CalDAV account was connected on this tablet.
     */
    fun rebindUnresolvedCalDavRefs(db: AppDatabase): Int {
        val accounts = runBlocking { db.connectedAccountDao().getActiveAccounts() }
        if (accounts.none { it.providerId == ProviderId.CALDAV.key }) return 0
        val syncDao = db.deviceSyncDao()
        val pageDao = db.pageDao()
        val metas = syncDao.getMetaWithExtra(com.boox.day.data.db.DeviceSyncEntityType.PAGE)
        var rebound = 0
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        for (meta in metas) {
            val extra = meta.extraMetaJson ?: continue
            val ref = runCatching { json.decodeFromString(PortableLinkedEventRef.serializer(), extra) }.getOrNull()
                ?: continue
            if (ref.kind != KIND_CALDAV) continue
            val resolved = resolve(ref, accounts) ?: continue
            val page = pageDao.getById(meta.entityId) ?: continue
            if (page.linkedEventId != resolved) {
                pageDao.setLinkedEventIdBlocking(page.id, resolved)
            }
            syncDao.upsertMeta(meta.copy(extraMetaJson = null))
            rebound++
        }
        return rebound
    }
}

/** One transaction's portable links. A page without a link needs no calendar query. */
internal class BatchEventLinks(private val db: AppDatabase, private val localIds: Set<String>? = null) {
    private val accounts by lazy { runBlocking { db.connectedAccountDao().getActiveAccounts() } }
    private val accountsById by lazy { accounts.associateBy { it.id } }
    private val refs = mutableMapOf<String, PortableLinkedEventRef>()

    fun resolve(ref: PortableLinkedEventRef?): String? = PortableEventRef.resolve(
        ref, if (ref?.kind == PortableEventRef.KIND_CALDAV) accounts else emptyList()
    )

    fun invalidate(id: String) {
        refs.remove(id)
    }

    fun export(linkedEventId: String?): PortableLinkedEventRef? {
        val id = linkedEventId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return refs.getOrPut(id) {
            val calDav = id.startsWith("caldav:")
            val sql = db.openHelper.writableDatabase
            val local = !calDav && (localIds?.contains(id) ?: sql.query(
                """SELECT 1 FROM local_events WHERE id = ? AND providerId = 'LOCAL' AND syncEnabled = 0
                   AND providerEventId IS NULL AND googleEventId IS NULL""", arrayOf(id)
            ).use { it.moveToFirst() })
            val cached = if (!calDav && !local) sql.query(
                "SELECT providerId, accountEmail FROM calendar_events WHERE id = ?", arrayOf(id)
            ).use { if (it.moveToFirst()) mapOf(id to (it.getString(0) to it.getString(1))) else emptyMap() }
            else emptyMap()
            PortableEventRef.export(
                id, if (local) setOf(id) else emptySet(), cached, if (calDav) accountsById else emptyMap()
            ) ?: return null
        }
    }
}

private fun com.boox.day.data.db.PageDao.setLinkedEventIdBlocking(pageId: String, eventId: String) {
    val existing = getById(pageId) ?: return
    update(existing.copy(linkedEventId = eventId))
}
